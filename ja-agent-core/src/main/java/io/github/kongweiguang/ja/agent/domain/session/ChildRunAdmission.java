/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.session;

import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.subrun.InitialContextSeed;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.AttachmentContent;
import io.github.kongweiguang.ja.ai.domain.model.DocumentContent;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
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
 * Fully prepared child aggregate whose capacity check and durable publication are one store transaction.
 *
 * <p>Preparation is side-effect free and determines every entry/attachment/run identity up front.
 * Each store then locks its parent boundary, counts active children from durable state, and either
 * publishes this entire aggregate or returns empty. No JVM-local reservation map is involved.
 *
 * @author kongweiguang
 * @param parentKey full parent session identity
 * @param parentRunId parent run admitting the child
 * @param maxConcurrentChildren maximum active children for this parent run
 * @param snapshot final child header after seed and initial task entries
 * @param entries seed entries, source marker, and initial task entries in linear order
 * @param attachments every payload referenced by those entries
 * @param initialRun initial ACCEPTED child run with its first entry and ownership fence
 * @param operationKey idempotency binding committed with the child run
 */
public record ChildRunAdmission(
        SessionKey parentKey,
        String parentRunId,
        int maxConcurrentChildren,
        SessionSnapshot snapshot,
        List<SessionEntry> entries,
        List<StoredAttachment> attachments,
        StoredRun initialRun,
        String operationKey) {
    /** Validates and defensively freezes the prepared aggregate. */
    public ChildRunAdmission {
        Objects.requireNonNull(parentKey, "parentKey");
        Objects.requireNonNull(parentRunId, "parentRunId");
        if (parentRunId.isBlank()) {
            throw new IllegalArgumentException("parentRunId cannot be blank");
        }
        if (maxConcurrentChildren < 1) {
            throw new IllegalArgumentException("maxConcurrentChildren must be positive");
        }
        Objects.requireNonNull(snapshot, "snapshot");
        entries = List.copyOf(Objects.requireNonNull(entries, "entries"));
        attachments = List.copyOf(Objects.requireNonNull(attachments, "attachments"));
        Objects.requireNonNull(initialRun, "initialRun");
        Objects.requireNonNull(operationKey, "operationKey");
        if (!snapshot.key().equals(initialRun.sessionKey())) {
            throw new IllegalArgumentException("Child snapshot and run session identities differ");
        }
        if (!parentKey.sessionId().equals(initialRun.parentSessionId())
                || !parentRunId.equals(initialRun.parentRunId())) {
            throw new IllegalArgumentException("Child run does not reference the admission parent");
        }
    }

    /** Returns the child session identity. */
    public SessionKey childKey() {
        return snapshot.key();
    }

    /** Returns whether a durable run state consumes an admission slot. */
    public static boolean isAdmissionActive(RunState state) {
        return state == RunState.ACCEPTED
                || state == RunState.RUNNING
                || state == RunState.WAITING_APPROVAL
                || state == RunState.CANCEL_REQUESTED;
    }

    /**
     * Prepares the complete child aggregate without performing any store write.
     *
     * <p>The decoder allows the caller to reuse bytes already validated by AttachmentPolicy for the
     * initial task. Seed attachments use the same decoder fallback, and every payload is externalized
     * through MessageCodec's writer rather than retained inline in entry JSON.
     */
    public static ChildRunAdmission prepare(
            SessionKey parentKey,
            String parentRunId,
            int maxConcurrentChildren,
            SessionKey childKey,
            String title,
            Map<String, String> metadata,
            InitialContextSeed seed,
            List<StoredAttachment> explicitAttachments,
            List<Message> initialMessages,
            StoredRun initialRun,
            String operationKey,
            String ownerId,
            Instant leaseExpiresAt,
            Instant now,
            Function<AttachmentContent, DecodedPayload> decoder) {
        Objects.requireNonNull(parentKey, "parentKey");
        Objects.requireNonNull(parentRunId, "parentRunId");
        Objects.requireNonNull(childKey, "childKey");
        Objects.requireNonNull(metadata, "metadata");
        Objects.requireNonNull(seed, "seed");
        Objects.requireNonNull(initialMessages, "initialMessages");
        Objects.requireNonNull(initialRun, "initialRun");
        Objects.requireNonNull(operationKey, "operationKey");
        Objects.requireNonNull(ownerId, "ownerId");
        Objects.requireNonNull(now, "now");
        Objects.requireNonNull(decoder, "decoder");
        if (maxConcurrentChildren < 1) {
            throw JaException.invalidArgument("maxConcurrentChildren must be positive");
        }
        if (initialMessages.isEmpty()) {
            throw JaException.invalidArgument("A child admission requires an initial task message");
        }
        seed.validateTargetSession(childKey);
        if (!parentKey.equals(seed.sourceSessionKey())
                || !parentRunId.equals(seed.parentRunId())) {
            throw JaException.invalidArgument("Child seed does not match the admission parent");
        }
        if (!childKey.equals(initialRun.sessionKey())
                || !parentKey.sessionId().equals(initialRun.parentSessionId())
                || !parentRunId.equals(initialRun.parentRunId())
                || initialRun.depth() != seed.depth()) {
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
            StoredAttachment stored = new StoredAttachment(created, bytes);
            collected.add(stored);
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
                    now));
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
                title,
                metadata,
                now,
                now);
        StoredRun ownedRun = new StoredRun(
                initialRun.sessionKey(),
                initialRun.runId(),
                initialRun.state(),
                initialRun.version(),
                firstEntryId,
                initialRun.finalEntryId(),
                initialRun.turns(),
                initialRun.totalUsage(),
                initialRun.activeDuration(),
                initialRun.outputContractId(),
                initialRun.outputContractFingerprint(),
                initialRun.parentSessionId(),
                initialRun.parentRunId(),
                initialRun.depth(),
                initialRun.errorCode(),
                initialRun.errorMessage(),
                initialRun.createdAt(),
                initialRun.updatedAt(),
                initialRun.completedAt(),
                ownerId,
                1L,
                leaseExpiresAt);
        return new ChildRunAdmission(
                parentKey,
                parentRunId,
                maxConcurrentChildren,
                snapshot,
                entries,
                collected,
                ownedRun,
                validOperationKey);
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
