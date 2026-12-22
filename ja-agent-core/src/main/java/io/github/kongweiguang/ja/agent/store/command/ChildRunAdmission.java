/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store.command;

import io.github.kongweiguang.ja.agent.session.EntryBatch;
import io.github.kongweiguang.ja.agent.session.EntryType;
import io.github.kongweiguang.ja.agent.session.OperationKeys;
import io.github.kongweiguang.ja.agent.session.SessionEntry;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.session.attachment.AttachmentRef;
import io.github.kongweiguang.ja.agent.session.attachment.AttachmentWriter;
import io.github.kongweiguang.ja.agent.session.attachment.StoredAttachment;
import io.github.kongweiguang.ja.agent.store.JournalEventDraft;
import io.github.kongweiguang.ja.agent.store.StoredRun;
import io.github.kongweiguang.ja.agent.store.codec.MessageCodec;

import io.github.kongweiguang.ja.agent.execution.RunCheckpoint;
import io.github.kongweiguang.ja.agent.run.ExecutionFence;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.subrun.InitialContextSeed;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.model.AttachmentContent;
import io.github.kongweiguang.ja.ai.model.DocumentContent;
import io.github.kongweiguang.ja.ai.model.Message;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;

/**
 * Prepared child aggregate whose durable capacity check and publication execute in one transaction.
 *
 * <p>Preparation is side-effect free and computes every entry, attachment, run, checkpoint, and
 * operation binding up front. Stores lock the parent run boundary, count active children from
 * durable state, and either commit the entire aggregate atomically or return empty.
 *
 * @author kongweiguang
 * @param parentRun full tenant-scoped parent run admitting this child
 * @param maxConcurrentChildren maximum active children permitted for {@code parentRun}
 * @param snapshot final child session header after seed and initial task entries
 * @param initialBatch seed entries, source marker, initial task entries, and their attachments
 * @param initialRun initial durable child run record with its first entry and execution fence
 * @param initialCheckpoint initial child {@link RunCheckpoint} committed alongside the run
 * @param operationKey idempotency key bound to the child run
 * @param requestFingerprint fingerprint detecting conflicting reuse of {@code operationKey}
 * @param fence execution fence granted to the newly admitted child run
 * @param events milestone journal drafts committed atomically with admission
 */
public record ChildRunAdmission(
        RunKey parentRun,
        int maxConcurrentChildren,
        SessionSnapshot snapshot,
        EntryBatch initialBatch,
        StoredRun initialRun,
        RunCheckpoint initialCheckpoint,
        String operationKey,
        String requestFingerprint,
        ExecutionFence fence,
        List<JournalEventDraft> events) {
    /** Validates and defensively freezes the prepared child admission aggregate. */
    public ChildRunAdmission {
        parentRun = Objects.requireNonNull(parentRun, "parentRun");
        if (maxConcurrentChildren < 1) {
            throw new IllegalArgumentException("maxConcurrentChildren must be positive");
        }
        snapshot = Objects.requireNonNull(snapshot, "snapshot");
        initialBatch = Objects.requireNonNull(initialBatch, "initialBatch");
        initialRun = Objects.requireNonNull(initialRun, "initialRun");
        initialCheckpoint = Objects.requireNonNull(initialCheckpoint, "initialCheckpoint");
        operationKey = OperationKeys.requireValidOperationKey(operationKey);
        if (requestFingerprint == null || requestFingerprint.isBlank()) {
            throw new IllegalArgumentException("requestFingerprint cannot be blank");
        }
        fence = Objects.requireNonNull(fence, "fence");
        events = List.copyOf(Objects.requireNonNull(events, "events"));
        if (!snapshot.key().equals(initialRun.sessionKey())) {
            throw new IllegalArgumentException("Child snapshot and run session identities differ");
        }
        if (!initialRun.key().equals(initialCheckpoint.key())) {
            throw new IllegalArgumentException("Child run and checkpoint identities differ");
        }
        if (!parentRun.sessionKey().sessionId().equals(initialRun.parentSessionId())
                || !parentRun.runId().equals(initialRun.parentRunId())) {
            throw new IllegalArgumentException("Child run does not reference the admission parent");
        }
        if (!fence.equals(initialRun.fence())) {
            throw new IllegalArgumentException("Child run fence must match the admission fence");
        }
    }

    /** Returns the child session identity. */
    public SessionKey childKey() {
        return snapshot.key();
    }

    /** Returns the child run identity. */
    public RunKey childRunKey() {
        return initialRun.key();
    }

    /** Returns the parent session identity. */
    public SessionKey parentKey() {
        return parentRun.sessionKey();
    }

    /** Returns the parent run identifier. */
    public String parentRunId() {
        return parentRun.runId();
    }

    /** Returns whether a durable run state consumes a child-admission slot. */
    public static boolean isAdmissionActive(RunState state) {
        return state == RunState.ACCEPTED
                || state == RunState.RUNNING
                || state == RunState.SUSPENDED
                || state == RunState.OUTCOME_UNKNOWN
                || state == RunState.CANCEL_REQUESTED;
    }

    /**
     * Prepares the complete child aggregate without performing any store write.
     *
     * <p>The {@code checkpointFactory} receives the generated child tip entry identity so callers
     * can construct a consistent {@link RunCheckpoint} without duplicating entry-id generation.
     */
    public static ChildRunAdmission prepare(
            RunKey parentRun,
            int maxConcurrentChildren,
            SessionKey childKey,
            String title,
            Map<String, String> metadata,
            InitialContextSeed seed,
            List<StoredAttachment> explicitAttachments,
            List<Message> initialMessages,
            StoredRun initialRun,
            Function<String, RunCheckpoint> checkpointFactory,
            String operationKey,
            String requestFingerprint,
            ExecutionFence fence,
            List<JournalEventDraft> events,
            Instant now,
            Function<AttachmentContent, DecodedPayload> decoder) {
        Objects.requireNonNull(parentRun, "parentRun");
        Objects.requireNonNull(childKey, "childKey");
        Objects.requireNonNull(metadata, "metadata");
        Objects.requireNonNull(seed, "seed");
        Objects.requireNonNull(initialMessages, "initialMessages");
        Objects.requireNonNull(initialRun, "initialRun");
        Objects.requireNonNull(checkpointFactory, "checkpointFactory");
        Objects.requireNonNull(fence, "fence");
        Objects.requireNonNull(events, "events");
        Objects.requireNonNull(now, "now");
        Objects.requireNonNull(decoder, "decoder");
        Instant effectiveNow = now.truncatedTo(ChronoUnit.MILLIS);
        if (maxConcurrentChildren < 1) {
            throw JaException.invalidArgument("maxConcurrentChildren must be positive");
        }
        if (initialMessages.isEmpty()) {
            throw JaException.invalidArgument("A child admission requires an initial task message");
        }
        if (requestFingerprint == null || requestFingerprint.isBlank()) {
            throw JaException.invalidArgument("requestFingerprint cannot be blank");
        }
        seed.validateTargetSession(childKey);
        if (!parentRun.sessionKey().equals(seed.sourceSessionKey())
                || !parentRun.runId().equals(seed.parentRunId())) {
            throw JaException.invalidArgument("Child seed does not match the admission parent");
        }
        if (!childKey.equals(initialRun.sessionKey())
                || !parentRun.sessionKey().sessionId().equals(initialRun.parentSessionId())
                || !parentRun.runId().equals(initialRun.parentRunId())
                || initialRun.subrunDepth() != seed.depth()) {
            throw JaException.invalidArgument("Initial child run does not match the prepared seed");
        }
        String validOperationKey = OperationKeys.requireValidOperationKey(operationKey);
        List<StoredAttachment> explicit = List.copyOf(
                Objects.requireNonNull(explicitAttachments, "explicitAttachments"));
        boolean[] usedExplicit = new boolean[explicit.size()];
        List<StoredAttachment> collected = new ArrayList<>(explicit);
        AttachmentWriter writer = content -> {
            DecodedPayload decoded = Objects.requireNonNull(
                    decoder.apply(content), "decoded attachment");
            byte[] bytes = decoded.content();
            String digest = decoded.sha256Hex();
            String fileName = content instanceof DocumentContent document
                    ? document.fileName()
                    : null;
            for (int index = 0; index < explicit.size(); index++) {
                if (usedExplicit[index]) {
                    continue;
                }
                StoredAttachment candidate = explicit.get(index);
                AttachmentRef reference = candidate.reference();
                if (reference.modality() == content.modality()
                        && reference.mimeType().equalsIgnoreCase(content.mimeType())
                        && Objects.equals(reference.fileName(), fileName)
                        && reference.sizeBytes() == bytes.length
                        && reference.sha256().equalsIgnoreCase(digest)
                        && Arrays.equals(candidate.content(), bytes)) {
                    usedExplicit[index] = true;
                    return reference;
                }
            }
            AttachmentRef created = new AttachmentRef(
                    "att-" + UUID.randomUUID(),
                    content.modality(),
                    content.mimeType(),
                    fileName,
                    bytes.length,
                    digest);
            collected.add(new StoredAttachment(created, bytes));
            return created;
        };

        List<SessionEntry> entries = new ArrayList<>();
        String parentId = null;
        long revision = 0L;
        for (Message message : seed.messages()) {
            revision++;
            String entryId = "seed-" + UUID.randomUUID();
            entries.add(new SessionEntry(
                    entryId,
                    childKey.sessionId(),
                    parentId,
                    revision,
                    EntryType.MESSAGE,
                    MessageCodec.toJson(message, writer),
                    seed.capturedAt()));
            parentId = entryId;
        }
        revision++;
        String sourceId = "seed-" + UUID.randomUUID();
        JsonObject.Builder source = JsonObject.builder()
                .put("kind", "initial_context_seed")
                .put("parentSessionId", seed.sourceSessionKey().sessionId())
                .put("parentRunId", seed.parentRunId())
                .put("sourceSessionVersion", seed.sourceSessionVersion())
                .put("depth", (long) seed.depth())
                .put("capturedAt", seed.capturedAt().toString());
        if (seed.sourceTipEntryId() == null) {
            source.putNull("sourceTipEntryId");
        } else {
            source.put("sourceTipEntryId", seed.sourceTipEntryId());
        }
        entries.add(new SessionEntry(
                sourceId,
                childKey.sessionId(),
                parentId,
                revision,
                EntryType.CUSTOM,
                source.build(),
                seed.capturedAt()));
        parentId = sourceId;

        String firstEntryId = null;
        for (Message message : initialMessages) {
            revision++;
            String entryId = UUID.randomUUID().toString();
            if (firstEntryId == null) {
                firstEntryId = entryId;
            }
            entries.add(new SessionEntry(
                    entryId,
                    childKey.sessionId(),
                    parentId,
                    revision,
                    EntryType.MESSAGE,
                    MessageCodec.toJson(message, writer),
                    effectiveNow));
            parentId = entryId;
        }
        for (int index = 0; index < explicit.size(); index++) {
            if (!usedExplicit[index]) {
                throw JaException.invalidAttachment(
                        "Passed attachment is not referenced by child entries: "
                                + explicit.get(index).reference().attachmentId());
            }
        }
        SessionSnapshot snapshot = new SessionSnapshot(
                childKey,
                revision,
                parentId,
                initialRun.runId(),
                title,
                metadata,
                effectiveNow,
                effectiveNow,
                null);
        StoredRun fencedRun = new StoredRun(
                initialRun.key(),
                initialRun.state(),
                initialRun.phase(),
                initialRun.revision(),
                fence,
                firstEntryId,
                initialRun.finalEntryId(),
                initialRun.profile(),
                initialRun.accounting(),
                initialRun.outputContractId(),
                initialRun.outputContractFingerprint(),
                initialRun.parentSessionId(),
                initialRun.parentRunId(),
                initialRun.subrunDepth(),
                initialRun.errorCode(),
                initialRun.errorMessage(),
                initialRun.terminalResultJson(),
                initialRun.createdAt(),
                initialRun.updatedAt(),
                initialRun.completedAt(),
                initialRun.cancellation());
        RunCheckpoint checkpoint = Objects.requireNonNull(
                checkpointFactory.apply(parentId), "initialCheckpoint");
        return new ChildRunAdmission(
                parentRun,
                maxConcurrentChildren,
                snapshot,
                new EntryBatch(entries, collected),
                fencedRun,
                checkpoint,
                validOperationKey,
                requestFingerprint,
                fence,
                events);
    }

    /** Decodes one attachment when the caller has no already-validated bytes to reuse. */
    public static DecodedPayload decodeBase64(AttachmentContent content) {
        Objects.requireNonNull(content, "content");
        try {
            byte[] bytes = Base64.getDecoder().decode(content.base64Data());
            return new DecodedPayload(bytes, sha256Hex(bytes));
        } catch (IllegalArgumentException error) {
            throw JaException.invalidAttachment("Invalid base64 attachment payload", error);
        }
    }

    /** Computes a lowercase SHA-256 digest for decoder results. */
    private static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is required by the Java platform", error);
        }
    }

    /** Decoded bytes and digest supplied by the caller's single validation pass. */
    public record DecodedPayload(byte[] content, String sha256Hex) {
        /** Defensively copies decoded content and requires a digest. */
        public DecodedPayload {
            content = Objects.requireNonNull(content, "content").clone();
            Objects.requireNonNull(sha256Hex, "sha256Hex");
        }

        /** Returns a defensive copy of the decoded body. */
        @Override
        public byte[] content() {
            return content.clone();
        }
    }
}
