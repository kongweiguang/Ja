/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.infrastructure.store;

import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalDecision;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalRequest;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalResolution;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalSubmission;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalView;
import io.github.kongweiguang.ja.agent.domain.approval.SuspendedToolBatch;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.ApprovalClaim;
import io.github.kongweiguang.ja.agent.domain.session.AttachmentRef;
import io.github.kongweiguang.ja.agent.domain.session.ChildRunAdmission;
import io.github.kongweiguang.ja.agent.domain.session.AttachmentWriter;
import io.github.kongweiguang.ja.agent.domain.session.BatchClosureValidator;
import io.github.kongweiguang.ja.agent.domain.session.DecisionWriteResult;
import io.github.kongweiguang.ja.agent.domain.session.EntryBatch;
import io.github.kongweiguang.ja.agent.domain.session.EntryType;
import io.github.kongweiguang.ja.agent.domain.session.MessageCodec;
import io.github.kongweiguang.ja.agent.domain.session.OperationKeys;
import io.github.kongweiguang.ja.agent.domain.session.PostToolCheckpoint;
import io.github.kongweiguang.ja.agent.domain.session.RunOwnership;
import io.github.kongweiguang.ja.agent.domain.session.SessionBusyException;
import io.github.kongweiguang.ja.agent.domain.session.SessionConflictException;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.domain.session.SessionStore;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchView;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalView;
import io.github.kongweiguang.ja.agent.domain.session.StoredApprovalBatch;
import io.github.kongweiguang.ja.agent.domain.session.StoredAttachment;
import io.github.kongweiguang.ja.agent.domain.session.StoredRun;
import io.github.kongweiguang.ja.agent.domain.subrun.InitialContextSeed;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.DocumentContent;
import io.github.kongweiguang.ja.ai.domain.model.MediaModality;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Shared mutable state machine guarded by one monitor and published only as immutable snapshots.
 *
 * <p>Both memory and JSONL stores execute the same validation, optimistic-lock, open-batch guard,
 * and replay transitions here so their observable contracts cannot drift apart.
 *
 * @author kongweiguang
 */
final class SessionState {
    private SessionSnapshot snapshot;
    private final List<SessionEntry> entries = new ArrayList<>();
    private final Map<String, String> operations = new LinkedHashMap<>();
    private final Map<String, AttachmentRef> attachmentRefs = new LinkedHashMap<>();
    private final Map<String, StoredAttachment> attachmentContents = new LinkedHashMap<>();
    private final Map<String, StoredApprovalBatch> batches = new LinkedHashMap<>();
    private final Map<String, StoredRun> runs = new LinkedHashMap<>();
    /** Effective resolutions frozen at claim time so completion cannot trust caller-provided data. */
    private final Map<String, List<ApprovalResolution>> claimResolutions = new LinkedHashMap<>();
    /** Renewable execution lease deadlines for executing batches, keyed by batch identity. */
    private final Map<String, BatchLease> batchLeases = new LinkedHashMap<>();
    /** Currently active durable run identity used to fence stale run-originated mutations. */
    private String activeRunId;

    /** Creates state for an existing header during log replay. */
    SessionState(SessionSnapshot snapshot) {
        this.snapshot = Objects.requireNonNull(snapshot, "snapshot");
    }

    /** Creates version-zero state with identical creation and update timestamps. */
    static SessionState create(SessionKey key, String title, Map<String, String> metadata) {
        Instant now = Instant.now();
        return new SessionState(new SessionSnapshot(key, 0L, null, title, metadata, now, now));
    }

    /** Rebuilds and validates one fully prepared atomic child admission under the state monitor. */
    static SessionState fromChildAdmission(ChildRunAdmission admission) {
        Objects.requireNonNull(admission, "admission");
        SessionSnapshot target = admission.snapshot();
        SessionState state = new SessionState(new SessionSnapshot(
                target.key(),
                0L,
                null,
                target.title(),
                target.metadata(),
                target.createdAt(),
                target.createdAt()));
        List<SessionEntry> validated = state.validateEntries(0L, null, admission.entries());
        state.validateAttachments(admission.attachments());
        state.applyAttachmentsValidated(admission.attachments());
        SessionSnapshot reproduced = state.commitAppend(validated, target.updatedAt());
        if (!reproduced.equals(target)) {
            throw JaException.protocolError("Prepared child snapshot does not match its entry chain");
        }
        state.operations.put(admission.operationKey(), admission.initialRun().runId());
        state.runs.put(admission.initialRun().runId(), admission.initialRun());
        state.activeRunId = admission.initialRun().runId();
        return state;
    }

    /**
     * Builds a fully initialized child session state from one frozen parent context seed.
     *
     * <p>Every inherited message receives a fresh entry identity and linear revision chain, then the
     * source custom record is appended as the new tip so context projection reads messages naturally.
     */
    static SeededState seeded(
            SessionKey childKey,
            String title,
            Map<String, String> metadata,
            InitialContextSeed seed,
            List<StoredAttachment> attachments) {
        Objects.requireNonNull(childKey, "childKey");
        Objects.requireNonNull(metadata, "metadata");
        Objects.requireNonNull(seed, "seed");
        List<StoredAttachment> explicitAttachments = List.copyOf(
                Objects.requireNonNull(attachments, "attachments"));
        seed.validateTargetSession(childKey);
        Instant now = Instant.now();
        Instant entryTime = seed.capturedAt();
        SessionState state = new SessionState(
                new SessionSnapshot(childKey, 0L, null, title, metadata, now, now));
        boolean[] usedExplicit = new boolean[explicitAttachments.size()];
        List<StoredAttachment> derivedAttachments = new ArrayList<>();
        AttachmentWriter writer = attachment -> {
            byte[] bytes = decodeSeedAttachment(attachment.base64Data());
            String sha256 = sha256Hex(bytes);
            String fileName = attachment instanceof DocumentContent document
                    ? document.fileName()
                    : null;
            for (int index = 0; index < explicitAttachments.size(); index++) {
                if (usedExplicit[index]) {
                    continue;
                }
                StoredAttachment candidate = explicitAttachments.get(index);
                AttachmentRef reference = candidate.reference();
                if (reference.modality() == attachment.modality()
                        && reference.mimeType().equals(attachment.mimeType())
                        && Objects.equals(reference.fileName(), fileName)
                        && reference.sizeBytes() == bytes.length
                        && reference.sha256().equalsIgnoreCase(sha256)
                        && Arrays.equals(candidate.content(), bytes)) {
                    usedExplicit[index] = true;
                    return reference;
                }
            }
            AttachmentRef reference = new AttachmentRef(
                    "att-" + UUID.randomUUID(),
                    attachment.modality(),
                    attachment.mimeType(),
                    fileName,
                    bytes.length,
                    sha256);
            StoredAttachment stored = new StoredAttachment(reference, bytes);
            derivedAttachments.add(stored);
            return reference;
        };
        List<SessionEntry> newEntries = new ArrayList<>();
        String parentId = null;
        long revision = 0L;
        for (Message message : seed.messages()) {
            revision++;
            String entryId = "seed-" + UUID.randomUUID();
            JsonObject payload = MessageCodec.toJson(message, writer);
            newEntries.add(new SessionEntry(
                    entryId,
                    childKey.sessionId(),
                    parentId,
                    revision,
                    EntryType.MESSAGE,
                    payload,
                    entryTime));
            parentId = entryId;
        }
        for (int index = 0; index < explicitAttachments.size(); index++) {
            if (!usedExplicit[index]) {
                throw JaException.invalidAttachment(
                        "Passed attachment is not referenced by seeded entries: "
                                + explicitAttachments.get(index).reference().attachmentId());
            }
        }
        revision++;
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
        newEntries.add(new SessionEntry(
                "seed-" + UUID.randomUUID(),
                childKey.sessionId(),
                parentId,
                revision,
                EntryType.CUSTOM,
                source.build(),
                entryTime));
        List<StoredAttachment> effectiveAttachments = new ArrayList<>(explicitAttachments);
        effectiveAttachments.addAll(derivedAttachments);
        List<StoredAttachment> finalAttachments = List.copyOf(effectiveAttachments);
        List<SessionEntry> validated = state.validateEntries(0L, null, newEntries);
        state.validateAttachments(finalAttachments);
        state.applyAttachmentsValidated(finalAttachments);
        state.commitAppend(validated, now);
        return new SeededState(state, finalAttachments);
    }

    /** Result of frozen seed encoding pairing initialized state with referenced attachments. */
    record SeededState(SessionState state, List<StoredAttachment> attachments) {
        /** Rejects missing state or attachment list. */
        SeededState {
            Objects.requireNonNull(state, "state");
            attachments = List.copyOf(Objects.requireNonNull(attachments, "attachments"));
        }
    }

    /** Decodes one seed attachment payload once before deriving its digest and stored copy. */
    private static byte[] decodeSeedAttachment(String base64Data) {
        try {
            return Base64.getDecoder().decode(Objects.requireNonNull(base64Data, "base64Data"));
        } catch (IllegalArgumentException error) {
            throw JaException.invalidAttachment("Invalid base64 attachment payload", error);
        }
    }

    /** Computes a lowercase hexadecimal SHA-256 digest for one attachment payload. */
    private static String sha256Hex(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is required by the Java platform", error);
        }
    }

    /** Returns the current immutable header. */
    synchronized SessionSnapshot snapshot() {
        return snapshot;
    }

    /** Returns a stable append-order entry snapshot. */
    synchronized List<SessionEntry> entries() {
        return List.copyOf(entries);
    }

    /** Returns a defensively copied stored attachment when both metadata and content are present. */
    synchronized Optional<StoredAttachment> findAttachment(String attachmentId) {
        AttachmentRef reference = attachmentRefs.get(attachmentId);
        if (reference == null) {
            return Optional.empty();
        }
        StoredAttachment stored = attachmentContents.get(attachmentId);
        if (stored == null) {
            return Optional.empty();
        }
        return Optional.of(new StoredAttachment(reference, stored.content()));
    }

    /** Returns attachment metadata for a session-scoped identity. */
    synchronized Optional<AttachmentRef> findAttachmentRef(String attachmentId) {
        return Optional.ofNullable(attachmentRefs.get(attachmentId));
    }

    /** Finds an existing session attachment reference matching decoded content metadata. */
    synchronized Optional<AttachmentRef> findAttachmentRefByContent(
            MediaModality modality,
            String mimeType,
            String fileName,
            long sizeBytes,
            String sha256) {
        for (AttachmentRef reference : attachmentRefs.values()) {
            if (reference.modality() == modality
                    && reference.mimeType().equalsIgnoreCase(mimeType)
                    && Objects.equals(reference.fileName(), fileName)
                    && reference.sizeBytes() == sizeBytes
                    && reference.sha256().equalsIgnoreCase(sha256)) {
                return Optional.of(reference);
            }
        }
        return Optional.empty();
    }

    /** Returns the single non-terminal approval batch if the session owns one. */
    synchronized Optional<StoredApprovalBatch> findOpenBatch() {
        for (StoredApprovalBatch batch : batches.values()) {
            if (isOpen(batch.state())) {
                return Optional.of(batch);
            }
        }
        return Optional.empty();
    }

    /** Returns whether the session currently owns an open approval batch. */
    synchronized boolean hasOpenBatch() {
        return findOpenBatch().isPresent();
    }

    /** Finds one batch in any lifecycle state by its session-scoped identity. */
    synchronized Optional<StoredApprovalBatch> findBatch(String batchId) {
        return Optional.ofNullable(batches.get(batchId));
    }

    /** Finds one durable run record by its session-scoped identity. */
    synchronized Optional<StoredRun> findRun(String runId) {
        return Optional.ofNullable(runs.get(runId));
    }

    /** Returns immutable snapshots of every run owned by this session. */
    synchronized List<StoredRun> runs() {
        return List.copyOf(runs.values());
    }

    /** Appends at the current tip after checking both optimistic-lock values and the busy guard. */
    synchronized SessionSnapshot appendEntries(
            long expectedVersion, String expectedTipEntryId, List<SessionEntry> newEntries) {
        ensureNotBusy();
        return appendEntriesInternal(expectedVersion, expectedTipEntryId, newEntries, Instant.now());
    }

    /**
     * Appends entries on behalf of one run while verifying durable active-run ownership so a stale
     * execution handle from another runtime cannot overwrite or extend the current run history.
     */
    synchronized SessionSnapshot appendEntriesOwned(
            long expectedVersion,
            String expectedTipEntryId,
            List<SessionEntry> newEntries,
            String expectedRunId,
            String ownerId) {
        return appendEntriesOwned(
                expectedVersion,
                expectedTipEntryId,
                newEntries,
                expectedRunId,
                requireOwnedToken(expectedRunId, ownerId));
    }

    /** Appends entries only when the complete owner-and-generation fencing token is current. */
    synchronized SessionSnapshot appendEntriesOwned(
            long expectedVersion,
            String expectedTipEntryId,
            List<SessionEntry> newEntries,
            String expectedRunId,
            RunOwnership ownership) {
        verifyRunOwnership(expectedRunId, ownership);
        ensureNotBusy();
        return appendEntriesInternal(expectedVersion, expectedTipEntryId, newEntries, Instant.now());
    }

    /** Replays an append with its original timestamp so the persisted header remains reproducible. */
    synchronized SessionSnapshot appendEntries(
            long expectedVersion,
            String expectedTipEntryId,
            List<SessionEntry> newEntries,
            Instant updatedAt) {
        ensureNotBusy();
        return appendEntriesInternal(expectedVersion, expectedTipEntryId, newEntries, updatedAt);
    }

    /** Appends entries and records an operation key atomically under the session state lock. */
    synchronized SessionStore.OperationAppendResult appendEntriesWithOperation(
            long expectedVersion,
            String expectedTipEntryId,
            List<SessionEntry> newEntries,
            String operationKey,
            String proposedRunId) {
        Objects.requireNonNull(newEntries, "newEntries");
        String validOperationKey = OperationKeys.requireValidOperationKey(operationKey);
        String validRunId = OperationKeys.requireValidRunId(proposedRunId);
        String existing = operations.get(validOperationKey);
        if (existing != null) {
            return new SessionStore.OperationAppendResult(snapshot, existing, true);
        }
        ensureNotBusy();
        List<SessionEntry> validated =
                validateEntries(expectedVersion, expectedTipEntryId, newEntries);
        SessionSnapshot updated = commitAppend(validated, Instant.now());
        operations.put(validOperationKey, validRunId);
        return new SessionStore.OperationAppendResult(updated, validRunId, false);
    }

    /** Atomically appends entries and attachments and binds one operation key. */
    synchronized SessionStore.OperationAppendResult appendBatchWithOperation(
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch batch,
            String operationKey,
            String proposedRunId) {
        Objects.requireNonNull(batch, "batch");
        String validOperationKey = OperationKeys.requireValidOperationKey(operationKey);
        String validRunId = OperationKeys.requireValidRunId(proposedRunId);
        String existing = operations.get(validOperationKey);
        if (existing != null) {
            return new SessionStore.OperationAppendResult(snapshot, existing, true);
        }
        ensureNotBusy();
        List<SessionEntry> validated =
                validateEntries(expectedVersion, expectedTipEntryId, batch.entries());
        validateAttachments(batch.attachments());
        applyAttachmentsValidated(batch.attachments());
        SessionSnapshot updated = commitAppend(validated, Instant.now());
        operations.put(validOperationKey, validRunId);
        return new SessionStore.OperationAppendResult(updated, validRunId, false);
    }

    /** Atomically appends entries and their attachment payloads without an operation binding. */
    synchronized SessionSnapshot appendBatch(
            long expectedVersion, String expectedTipEntryId, EntryBatch batch) {
        Objects.requireNonNull(batch, "batch");
        ensureNotBusy();
        List<SessionEntry> validated =
                validateEntries(expectedVersion, expectedTipEntryId, batch.entries());
        validateAttachments(batch.attachments());
        applyAttachmentsValidated(batch.attachments());
        return commitAppend(validated, Instant.now());
    }

    /** Appends an attachment-bearing batch while fencing stale run handles by durable ownership. */
    synchronized SessionSnapshot appendBatchOwned(
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch batch,
            String expectedRunId,
            String ownerId) {
        return appendBatchOwned(
                expectedVersion,
                expectedTipEntryId,
                batch,
                expectedRunId,
                requireOwnedToken(expectedRunId, ownerId));
    }

    /** Appends an attachment batch only under the current owner-and-generation fence. */
    synchronized SessionSnapshot appendBatchOwned(
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch batch,
            String expectedRunId,
            RunOwnership ownership) {
        Objects.requireNonNull(batch, "batch");
        verifyRunOwnership(expectedRunId, ownership);
        ensureNotBusy();
        List<SessionEntry> validated =
                validateEntries(expectedVersion, expectedTipEntryId, batch.entries());
        validateAttachments(batch.attachments());
        applyAttachmentsValidated(batch.attachments());
        return commitAppend(validated, Instant.now());
    }

    /** Moves the tip without copying entries and increments the mutation version once. */
    synchronized SessionSnapshot switchTip(long expectedVersion, String targetEntryId) {
        ensureNotBusy();
        verifyVersion(expectedVersion);
        Objects.requireNonNull(targetEntryId, "targetEntryId");
        boolean exists = entries.stream().anyMatch(entry -> entry.id().equals(targetEntryId));
        if (!exists) {
            throw JaException.invalidArgument("Unknown target entry: " + targetEntryId);
        }
        if (targetEntryId.equals(snapshot.tipEntryId())) {
            return snapshot;
        }
        snapshot = new SessionSnapshot(
                snapshot.key(),
                snapshot.version() + 1,
                targetEntryId,
                snapshot.title(),
                snapshot.metadata(),
                snapshot.createdAt(),
                Instant.now());
        return snapshot;
    }

    /** Updates mutable header metadata without touching tree history. */
    synchronized SessionSnapshot updateMetadata(
            long expectedVersion, String title, Map<String, String> metadata) {
        ensureNotBusy();
        verifyVersion(expectedVersion);
        Objects.requireNonNull(metadata, "metadata");
        snapshot = new SessionSnapshot(
                snapshot.key(),
                snapshot.version() + 1,
                snapshot.tipEntryId(),
                title,
                metadata,
                snapshot.createdAt(),
                Instant.now());
        return snapshot;
    }

    /** Restores a logged switch or metadata mutation after validating its version and tip. */
    synchronized void restoreSnapshot(SessionSnapshot restored) {
        Objects.requireNonNull(restored, "restored");
        if (!snapshot.key().equals(restored.key())
                || restored.version() != snapshot.version() + 1
                || !snapshot.createdAt().equals(restored.createdAt())) {
            throw JaException.protocolError("Invalid session snapshot transition during JSONL replay");
        }
        if (restored.tipEntryId() != null
                && entries.stream().noneMatch(entry -> entry.id().equals(restored.tipEntryId()))) {
            throw JaException.protocolError("Snapshot references a missing tip during JSONL replay");
        }
        snapshot = restored;
    }

    /** Atomically appends the assistant entry and freezes the suspended approval batch. */
    synchronized SessionSnapshot suspendBatch(
            long expectedVersion,
            String expectedTipEntryId,
            SessionEntry assistantEntry,
            SuspendedToolBatch batch) {
        return suspendBatch(
                expectedVersion, expectedTipEntryId, assistantEntry, batch, (String) null);
    }

    /** Suspends a batch while fencing the run that owns the safe suspension boundary. */
    synchronized SessionSnapshot suspendBatch(
            long expectedVersion,
            String expectedTipEntryId,
            SessionEntry assistantEntry,
            SuspendedToolBatch batch,
            String ownerId) {
        return suspendBatch(
                expectedVersion,
                expectedTipEntryId,
                assistantEntry,
                batch,
                ownerId == null ? null : requireOwnedToken(batch.continuation().runId(), ownerId));
    }

    /** Suspends a batch only under the current owner-and-generation fence. */
    synchronized SessionSnapshot suspendBatch(
            long expectedVersion,
            String expectedTipEntryId,
            SessionEntry assistantEntry,
            SuspendedToolBatch batch,
            RunOwnership ownership) {
        Objects.requireNonNull(assistantEntry, "assistantEntry");
        Objects.requireNonNull(batch, "batch");
        verifyRunOwnership(batch.continuation().runId(), ownership);
        ensureNotBusy();
        if (!batch.sessionKey().equals(snapshot.key())) {
            throw JaException.invalidArgument("Approval batch sessionKey does not match the session");
        }
        if (!batch.assistantEntryId().equals(assistantEntry.id())) {
            throw JaException.invalidArgument(
                    "Approval batch assistantEntryId does not match the assistant entry");
        }
        if (batch.expectedSessionVersion() != expectedVersion + 1L) {
            throw JaException.invalidArgument(
                    "Approval batch expectedSessionVersion must match the post-append version");
        }
        if (!Objects.equals(batch.expectedTipEntryId(), assistantEntry.id())) {
            throw JaException.invalidArgument(
                    "Approval batch expectedTipEntryId must match the assistant entry id");
        }
        List<SessionEntry> validated =
                validateEntries(expectedVersion, expectedTipEntryId, List.of(assistantEntry));
        Instant now = Instant.now();
        commitAppend(validated, now);
        List<ApprovalView> views = new ArrayList<>();
        for (ApprovalRequest request : batch.approvals()) {
            views.add(new ApprovalView(request, ApprovalStatus.PENDING, null));
        }
        StoredApprovalBatch stored = new StoredApprovalBatch(
                batch, ApprovalBatchStatus.WAITING, 0L, List.copyOf(views), null);
        batches.put(batch.batchId(), stored);
        updateRunForBatch(batch, RunState.WAITING_APPROVAL, now, false);
        return snapshot;
    }

    /** Records one approval decision atomically and advances the batch version on first write. */
    synchronized DecisionWriteResult recordDecision(
            ApprovalSubmission submission, String decidedBy, Instant now) {
        Objects.requireNonNull(submission, "submission");
        Objects.requireNonNull(decidedBy, "decidedBy");
        Objects.requireNonNull(now, "now");
        StoredApprovalBatch stored = locateBatchForDecision(submission.approvalId());
        if (stored == null) {
            throw JaException.approvalConflict(
                    "Session '" + snapshot.sessionId() + "' has no open approval batch");
        }
        if (stored.state() == ApprovalBatchStatus.CANCELLED) {
            throw JaException.approvalConflict(
                    "Approval batch is not accepting decisions in state " + stored.state());
        }
        if (submission.expectedSessionVersion() != stored.batch().expectedSessionVersion()) {
            throw JaException.approvalConflict(
                    "Approval submission expected session version "
                            + submission.expectedSessionVersion() + " but batch froze at "
                            + stored.batch().expectedSessionVersion());
        }
        int index = -1;
        for (int current = 0; current < stored.approvals().size(); current++) {
            if (stored.approvals().get(current).request().approvalId()
                    .equals(submission.approvalId())) {
                index = current;
                break;
            }
        }
        if (index < 0) {
            throw JaException.approvalConflict(
                    "Unknown approval request: " + submission.approvalId());
        }
        ApprovalView current = stored.approvals().get(index);
        if (current.status() == ApprovalStatus.CANCELLED) {
            throw JaException.approvalConflict(
                    "Approval request was cancelled: " + submission.approvalId());
        }
        ApprovalStatus targetStatus = ApprovalStatus.fromDecision(submission.decision());
        if (stored.state() != ApprovalBatchStatus.WAITING
                && stored.state() != ApprovalBatchStatus.READY) {
            if (current.status().isTerminal() && current.status() == targetStatus) {
                return new DecisionWriteResult(batchView(stored, now), true, false);
            }
            if (current.status().isTerminal()) {
                throw JaException.approvalConflict(
                        "Approval request '" + submission.approvalId() + "' was already decided as "
                                + current.status());
            }
            throw JaException.approvalConflict(
                    "Approval batch is not accepting decisions in state " + stored.state());
        }
        if (current.status().isTerminal()) {
            if (current.status() == targetStatus) {
                return new DecisionWriteResult(
                        batchView(stored, now), true, stored.state() == ApprovalBatchStatus.READY);
            }
            throw JaException.approvalConflict(
                    "Approval request '" + submission.approvalId() + "' was already decided as "
                            + current.status());
        }
        ApprovalRequest request = current.request();
        if (submission.decision() != ApprovalDecision.EXPIRED
                && !now.isBefore(request.expiresAt())) {
            throw JaException.approvalExpired(
                    "Approval request '" + request.approvalId() + "' has expired");
        }
        ApprovalResolution resolution = new ApprovalResolution(
                request.approvalId(), submission.decision(), decidedBy, submission.reason(), now);
        List<ApprovalView> updatedViews = new ArrayList<>(stored.approvals());
        updatedViews.set(index, new ApprovalView(request, targetStatus, resolution));
        boolean allTerminal = updatedViews.stream().allMatch(view -> view.status().isTerminal());
        ApprovalBatchStatus nextState =
                allTerminal ? ApprovalBatchStatus.READY : ApprovalBatchStatus.WAITING;
        StoredApprovalBatch updated = new StoredApprovalBatch(
                stored.batch(),
                nextState,
                stored.batchVersion() + 1L,
                updatedViews,
                stored.claimId(),
                stored.leaseExpiresAt());
        batches.put(updated.batch().batchId(), updated);
        return new DecisionWriteResult(
                batchView(updated, now), false, nextState == ApprovalBatchStatus.READY);
    }

    /** Claims a ready batch exactly once under the state monitor. */
    synchronized Optional<ApprovalClaim> claimReadyBatch(
            String batchId, long expectedBatchVersion, String claimId, Instant now) {
        Objects.requireNonNull(batchId, "batchId");
        Objects.requireNonNull(claimId, "claimId");
        Objects.requireNonNull(now, "now");
        if (claimId.isBlank()) {
            throw new IllegalArgumentException("claimId cannot be blank");
        }
        StoredApprovalBatch stored = batches.get(batchId);
        if (stored == null
                || stored.state() != ApprovalBatchStatus.READY
                || stored.batchVersion() != expectedBatchVersion) {
            return Optional.empty();
        }
        List<ApprovalResolution> resolutions = new ArrayList<>(stored.approvals().size());
        for (ApprovalView view : stored.approvals()) {
            if (!view.status().isTerminal() || view.resolution() == null) {
                return Optional.empty();
            }
            ApprovalResolution resolution = view.resolution();
            if (resolution.decision() == ApprovalDecision.APPROVE
                    && !now.isBefore(view.request().expiresAt())) {
                resolution = new ApprovalResolution(
                        resolution.approvalId(),
                        ApprovalDecision.EXPIRED,
                        "system:expiry",
                        "Approval expired before execution",
                        now);
            }
            resolutions.add(resolution);
        }
        long nextVersion = stored.batchVersion() + 1L;
        String runId = stored.batch().continuation().runId();
        String claimOwner = extractClaimOwner(claimId);
        Instant leaseExpiresAt = claimOwner == null
                ? stored.leaseExpiresAt()
                : now.plus(RunOwnership.DEFAULT_LEASE);
        StoredApprovalBatch executing = new StoredApprovalBatch(
                stored.batch(),
                ApprovalBatchStatus.EXECUTING,
                nextVersion,
                stored.approvals(),
                claimId,
                leaseExpiresAt);
        batches.put(batchId, executing);
        List<ApprovalResolution> frozenResolutions = List.copyOf(resolutions);
        claimResolutions.put(batchId, frozenResolutions);
        batchLeases.remove(batchId);
        activeRunId = runId;
        StoredRun existingRun = runs.get(runId);
        if (existingRun != null && claimOwner != null) {
            RunOwnership current = existingRun.executionOwnership();
            long generation = current == null ? 1L : current.executionGeneration() + 1L;
            runs.put(
                    runId,
                    existingRun.withExecutionOwnership(
                            new RunOwnership(claimOwner, generation, leaseExpiresAt)));
        }
        updateRunForBatch(stored.batch(), RunState.RUNNING, now, false);
        StoredRun claimedRun = runs.get(runId);
        RunOwnership claimOwnership = claimedRun == null ? null : claimedRun.executionOwnership();
        return Optional.of(new ApprovalClaim(
                batchId,
                claimId,
                nextVersion,
                stored.batch(),
                frozenResolutions,
                claimOwnership));
    }

    /** Extracts the owner instance from structured claim identities, or null for legacy formats. */
    private static String extractClaimOwner(String claimId) {
        if (claimId == null || !claimId.startsWith("claim:")) {
            return null;
        }
        int separator = claimId.indexOf(':', "claim:".length());
        return separator > "claim:".length()
                ? claimId.substring("claim:".length(), separator)
                : null;
    }

    /** Returns the authoritative claim resolutions frozen when this batch transitioned to EXECUTING. */
    synchronized Optional<List<ApprovalResolution>> findClaimResolutions(String batchId) {
        return Optional.ofNullable(claimResolutions.get(batchId));
    }

    /** Returns the renewable lease deadline for an executing batch when one was recorded. */
    synchronized Optional<Instant> findBatchClaimLeaseExpiresAt(String batchId) {
        StoredApprovalBatch stored = batches.get(batchId);
        if (stored != null && stored.leaseExpiresAt() != null) {
            return Optional.of(stored.leaseExpiresAt());
        }
        BatchLease lease = batchLeases.get(batchId);
        return lease == null ? Optional.empty() : Optional.of(lease.expiresAt());
    }

    /** Renews the executing batch lease only while the supplied claim still owns the batch. */
    synchronized void renewBatchClaimLease(
            String batchId, String claimId, Instant newLeaseExpiresAt) {
        Objects.requireNonNull(batchId, "batchId");
        Objects.requireNonNull(claimId, "claimId");
        Objects.requireNonNull(newLeaseExpiresAt, "newLeaseExpiresAt");
        StoredApprovalBatch stored = batches.get(batchId);
        if (stored == null) {
            throw JaException.approvalConflict("Unknown approval batch: " + batchId);
        }
        if (stored.state() == ApprovalBatchStatus.COMPLETED
                && Objects.equals(stored.claimId(), claimId)) {
            return;
        }
        if (stored.state() != ApprovalBatchStatus.EXECUTING
                || !Objects.equals(stored.claimId(), claimId)) {
            throw JaException.approvalConflict(
                    "Approval batch '" + batchId + "' is not executing under claim " + claimId);
        }
        batchLeases.put(batchId, new BatchLease(claimId, newLeaseExpiresAt));
        StoredApprovalBatch renewed = new StoredApprovalBatch(
                stored.batch(),
                stored.state(),
                stored.batchVersion(),
                stored.approvals(),
                stored.claimId(),
                newLeaseExpiresAt);
        batches.put(batchId, renewed);
        String runId = stored.batch().continuation().runId();
        StoredRun run = runs.get(runId);
        RunOwnership ownership = run == null ? null : run.executionOwnership();
        String claimOwner = extractClaimOwner(claimId);
        if (run != null
                && ownership != null
                && ownership.executionOwner().equals(claimOwner)) {
            runs.put(
                    runId,
                    run.withExecutionOwnership(
                            new RunOwnership(
                                    ownership.executionOwner(),
                                    ownership.executionGeneration(),
                                    newLeaseExpiresAt)));
        }
    }

    /** Replays a persisted lease renewal record after JSONL restart. */
    synchronized void replayBatchLease(
            String batchId, String claimId, Instant leaseExpiresAt) {
        Objects.requireNonNull(batchId, "batchId");
        Objects.requireNonNull(claimId, "claimId");
        Objects.requireNonNull(leaseExpiresAt, "leaseExpiresAt");
        StoredApprovalBatch stored = batches.get(batchId);
        if (stored != null && Objects.equals(stored.claimId(), claimId)) {
            batchLeases.put(batchId, new BatchLease(claimId, leaseExpiresAt));
            batches.put(
                    batchId,
                    new StoredApprovalBatch(
                            stored.batch(),
                            stored.state(),
                            stored.batchVersion(),
                            stored.approvals(),
                            stored.claimId(),
                            leaseExpiresAt));
        }
    }

    /** Atomically appends tool results and closes the executing batch owned by the claim. */
    synchronized SessionSnapshot completeBatch(ApprovalClaim claim, EntryBatch toolResultBatch) {
        return completeBatchTransaction(claim, toolResultBatch, null).snapshot();
    }

    /** Commits tool results, batch completion, and the advanced recovery checkpoint as one unit. */
    synchronized SessionSnapshot completeBatch(
            ApprovalClaim claim,
            EntryBatch toolResultBatch,
            io.github.kongweiguang.ja.agent.domain.approval.RunContinuation postToolContinuation) {
        return completeBatchTransaction(claim, toolResultBatch, postToolContinuation).snapshot();
    }

    /**
     * Executes the shared completion transaction and returns the exact delta for JSONL persistence.
     *
     * <p>The checkpoint is appended to the same validated entry list as the tool results. Its
     * pending queues use a session-scoped writer, and no state is published before every entry,
     * attachment, claim fence, and closure rule has passed validation.
     */
    synchronized Completion completeBatchTransaction(
            ApprovalClaim claim,
            EntryBatch toolResultBatch,
            io.github.kongweiguang.ja.agent.domain.approval.RunContinuation postToolContinuation) {
        Objects.requireNonNull(claim, "claim");
        Objects.requireNonNull(toolResultBatch, "toolResultBatch");
        StoredApprovalBatch stored = batches.get(claim.batchId());
        if (stored == null) {
            throw JaException.approvalConflict("Unknown approval batch: " + claim.batchId());
        }
        String runId = stored.batch().continuation().runId();
        verifyRunOwnership(runId, claim.executionOwnership());
        if (stored.state() == ApprovalBatchStatus.COMPLETED
                && Objects.equals(stored.claimId(), claim.claimId())) {
            List<ApprovalResolution> authoritative = authoritativeResolutions(claim, stored);
            if (!authoritative.equals(claim.resolutions())) {
                throw JaException.approvalConflict(
                        "Approval claim resolutions diverge from the frozen stored decisions for batch '"
                                + claim.batchId() + "'");
            }
            return new Completion(
                    snapshot, stored, runs.get(runId), List.of(), List.of(), true);
        }
        if (stored.state() != ApprovalBatchStatus.EXECUTING
                || !Objects.equals(stored.claimId(), claim.claimId())
                || stored.batchVersion() != claim.batchVersion()) {
            throw JaException.approvalConflict(
                    "Approval batch '" + claim.batchId() + "' is not owned by the supplied claim");
        }
        List<ApprovalResolution> authoritative = authoritativeResolutions(claim, stored);
        if (!authoritative.equals(claim.resolutions())) {
            throw JaException.approvalConflict(
                    "Approval claim resolutions diverge from the frozen stored decisions for batch '"
                            + claim.batchId() + "'");
        }
        BatchClosureValidator.validateCompletion(
                stored.batch(), authoritative, toolResultBatch.entries(), null);
        long expectedVersion = stored.batch().expectedSessionVersion();
        String expectedTip = stored.batch().expectedTipEntryId();
        List<SessionEntry> transactionEntries = new ArrayList<>(toolResultBatch.entries());
        List<StoredAttachment> transactionAttachments =
                new ArrayList<>(toolResultBatch.attachments());
        if (postToolContinuation != null) {
            if (!runId.equals(postToolContinuation.runId())) {
                throw JaException.invalidArgument(
                        "Post-tool checkpoint runId does not match the completed batch");
            }
            String parentId = transactionEntries.isEmpty()
                    ? expectedTip
                    : transactionEntries.getLast().id();
            long revision = expectedVersion + transactionEntries.size() + 1L;
            SessionEntry checkpoint = PostToolCheckpoint.create(
                    snapshot.key(),
                    postToolContinuation,
                    parentId,
                    revision,
                    Instant.now(),
                    content -> writeCheckpointAttachment(content, transactionAttachments));
            transactionEntries.add(checkpoint);
        }
        List<SessionEntry> validated =
                validateEntries(expectedVersion, expectedTip, transactionEntries);
        validateAttachments(transactionAttachments);
        applyAttachmentsValidated(transactionAttachments);
        SessionSnapshot updated = commitAppend(validated, Instant.now());
        StoredApprovalBatch completed = new StoredApprovalBatch(
                stored.batch(),
                ApprovalBatchStatus.COMPLETED,
                stored.batchVersion() + 1L,
                stored.approvals(),
                stored.claimId(),
                stored.leaseExpiresAt());
        batches.put(claim.batchId(), completed);
        return new Completion(
                updated,
                completed,
                runs.get(runId),
                List.copyOf(transactionEntries),
                List.copyOf(transactionAttachments),
                false);
    }

    /** Externalizes one checkpoint queue attachment, reusing an identical durable payload. */
    private AttachmentRef writeCheckpointAttachment(
            io.github.kongweiguang.ja.ai.domain.model.AttachmentContent content,
            List<StoredAttachment> transactionAttachments) {
        byte[] bytes = decodeSeedAttachment(content.base64Data());
        String digest = sha256Hex(bytes);
        String fileName = content instanceof io.github.kongweiguang.ja.ai.domain.model.DocumentContent document
                ? document.fileName()
                : null;
        Optional<AttachmentRef> existing = findAttachmentRefByContent(
                content.modality(), content.mimeType(), fileName, bytes.length, digest);
        if (existing.isPresent()) {
            return existing.get();
        }
        for (StoredAttachment candidate : transactionAttachments) {
            AttachmentRef reference = candidate.reference();
            if (reference.modality() == content.modality()
                    && reference.mimeType().equalsIgnoreCase(content.mimeType())
                    && Objects.equals(reference.fileName(), fileName)
                    && reference.sizeBytes() == bytes.length
                    && reference.sha256().equalsIgnoreCase(digest)
                    && Arrays.equals(candidate.content(), bytes)) {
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
        transactionAttachments.add(new StoredAttachment(created, bytes));
        return created;
    }

    /** Exact durable delta produced by one atomic batch-completion transaction. */
    record Completion(
            SessionSnapshot snapshot,
            StoredApprovalBatch batch,
            StoredRun run,
            List<SessionEntry> entries,
            List<StoredAttachment> attachments,
            boolean alreadyCompleted) {
        /** Freezes all delta collections. */
        Completion {
            Objects.requireNonNull(snapshot, "snapshot");
            Objects.requireNonNull(batch, "batch");
            entries = List.copyOf(entries);
            attachments = List.copyOf(attachments);
        }
    }

    /**
     * Derives authoritative effective resolutions from the stored persisted approval views and the
     * claim-time freeze, never trusting caller-supplied resolutions on the submitted claim.
     */
    private List<ApprovalResolution> authoritativeResolutions(
            ApprovalClaim claim, StoredApprovalBatch stored) {
        List<ApprovalResolution> frozen = claimResolutions.get(claim.batchId());
        if (frozen != null) {
            return frozen;
        }
        // Legacy replay records without separate claim-resolution storage: reconstruct from the
        // persisted views, which already freeze human decisions, expiry audits, and statuses.
        List<ApprovalResolution> derived = new ArrayList<>(stored.approvals().size());
        for (ApprovalView view : stored.approvals()) {
            if (view.resolution() == null) {
                throw JaException.approvalConflict(
                        "Stored approval view has no resolution for batch '" + claim.batchId() + "'");
            }
            derived.add(view.resolution());
        }
        return List.copyOf(derived);
    }

    /** Cancels a waiting or ready batch and appends its cancellation entries atomically. */
    synchronized SessionSnapshot cancelWaitingBatch(
            String batchId,
            long expectedBatchVersion,
            List<SessionEntry> cancellationEntries,
            Instant now) {
        Objects.requireNonNull(batchId, "batchId");
        Objects.requireNonNull(cancellationEntries, "cancellationEntries");
        Objects.requireNonNull(now, "now");
        StoredApprovalBatch stored = batches.get(batchId);
        if (stored == null) {
            throw JaException.approvalConflict("Unknown approval batch: " + batchId);
        }
        if (stored.state() != ApprovalBatchStatus.WAITING
                && stored.state() != ApprovalBatchStatus.READY) {
            throw JaException.approvalConflict(
                    "Approval batch cannot be cancelled in state " + stored.state());
        }
        if (stored.batchVersion() != expectedBatchVersion) {
            throw JaException.approvalConflict(
                    "Approval batch version conflict: expected " + expectedBatchVersion
                            + " but actual is " + stored.batchVersion());
        }
        BatchClosureValidator.validateCancellation(stored.batch(), cancellationEntries);
        long expectedVersion = stored.batch().expectedSessionVersion();
        String expectedTip = stored.batch().expectedTipEntryId();
        List<SessionEntry> validated =
                validateEntries(expectedVersion, expectedTip, cancellationEntries);
        List<ApprovalView> updatedViews = new ArrayList<>(stored.approvals().size());
        for (ApprovalView view : stored.approvals()) {
            if (view.status() == ApprovalStatus.PENDING) {
                updatedViews.add(new ApprovalView(view.request(), ApprovalStatus.CANCELLED, null));
            } else {
                updatedViews.add(view);
            }
        }
        SessionSnapshot updated = commitAppend(validated, now);
        StoredApprovalBatch cancelled = new StoredApprovalBatch(
                stored.batch(),
                ApprovalBatchStatus.CANCELLED,
                stored.batchVersion() + 1L,
                updatedViews,
                null);
        batches.put(batchId, cancelled);
        updateRunForBatch(stored.batch(), RunState.CANCELLED, now, true);
        return updated;
    }

    /** Marks an executing batch outcome unknown while retaining its claim identity. */
    synchronized void markBatchOutcomeUnknown(String batchId, String claimId, Instant now) {
        Objects.requireNonNull(batchId, "batchId");
        Objects.requireNonNull(claimId, "claimId");
        Objects.requireNonNull(now, "now");
        StoredApprovalBatch stored = batches.get(batchId);
        if (stored == null) {
            throw JaException.approvalConflict("Unknown approval batch: " + batchId);
        }
        if (stored.state() == ApprovalBatchStatus.OUTCOME_UNKNOWN
                && Objects.equals(stored.claimId(), claimId)) {
            return;
        }
        if (stored.state() != ApprovalBatchStatus.EXECUTING
                || !Objects.equals(stored.claimId(), claimId)) {
            throw JaException.approvalConflict(
                    "Approval batch is not executing under claim " + claimId);
        }
        StoredApprovalBatch unknown = new StoredApprovalBatch(
                stored.batch(),
                ApprovalBatchStatus.OUTCOME_UNKNOWN,
                stored.batchVersion() + 1L,
                stored.approvals(),
                stored.claimId(),
                stored.leaseExpiresAt());
        batches.put(batchId, unknown);
    }

    /**
     * Atomically transitions a still-expired executing batch claim to OUTCOME_UNKNOWN.
     *
     * <p>Re-verifies under the same state monitor that the claim lease is STILL expired at
     * {@code now}. If a concurrent heartbeat renewed the lease past {@code now}, returns
     * {@code false} and leaves the batch EXECUTING. Only when still expired does the batch
     * transition to OUTCOME_UNKNOWN and return {@code true}.
     */
    synchronized boolean markExpiredBatchOutcomeUnknown(
            String batchId, String claimId, long expectedGeneration, Instant now) {
        Objects.requireNonNull(batchId, "batchId");
        Objects.requireNonNull(claimId, "claimId");
        Objects.requireNonNull(now, "now");
        StoredApprovalBatch stored = batches.get(batchId);
        if (stored == null) {
            return false;
        }
        if (stored.state() != ApprovalBatchStatus.EXECUTING
                || !Objects.equals(stored.claimId(), claimId)) {
            return false;
        }
        if (expectedGeneration > 0L) {
            String runId = stored.batch().continuation().runId();
            StoredRun run = runs.get(runId);
            RunOwnership ownership = run == null ? null : run.executionOwnership();
            if (ownership == null || ownership.executionGeneration() != expectedGeneration) {
                return false;
            }
        }
        Instant leaseExpiresAt = stored.leaseExpiresAt();
        if (leaseExpiresAt == null || now.isBefore(leaseExpiresAt)) {
            // Lease was renewed past now (or never set); do NOT mark unknown.
            return false;
        }
        StoredApprovalBatch unknown = new StoredApprovalBatch(
                stored.batch(),
                ApprovalBatchStatus.OUTCOME_UNKNOWN,
                stored.batchVersion() + 1L,
                stored.approvals(),
                stored.claimId(),
                stored.leaseExpiresAt());
        batches.put(batchId, unknown);
        return true;
    }

    /** Atomically starts a run with initial entries, attachments, operation binding, and record. */
    synchronized SessionStore.OperationAppendResult startRun(
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch initialBatch,
            StoredRun run,
            String operationKey) {
        return startRun(
                expectedVersion, expectedTipEntryId, initialBatch, run, operationKey, null);
    }

    /** Starts a run with a durable execution owner token used for subsequent ownership fencing. */
    synchronized SessionStore.OperationAppendResult startRun(
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch initialBatch,
            StoredRun run,
            String operationKey,
            String ownerId) {
        return startRun(
                expectedVersion,
                expectedTipEntryId,
                initialBatch,
                run,
                operationKey,
                ownerId,
                ownerId == null ? null : Instant.now().plus(RunOwnership.DEFAULT_LEASE));
    }

    /** Starts a run with an explicit absolute ownership lease deadline. */
    synchronized SessionStore.OperationAppendResult startRun(
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch initialBatch,
            StoredRun run,
            String operationKey,
            String ownerId,
            Instant leaseExpiresAt) {
        Objects.requireNonNull(initialBatch, "initialBatch");
        Objects.requireNonNull(run, "run");
        String validOperationKey = OperationKeys.requireValidOperationKey(operationKey);
        String validRunId = OperationKeys.requireValidRunId(run.runId());
        String existing = operations.get(validOperationKey);
        if (existing != null) {
            StoredRun existingRun = runs.get(existing);
            return new SessionStore.OperationAppendResult(
                    snapshot,
                    existing,
                    true,
                    existingRun == null ? null : existingRun.executionOwnership());
        }
        for (StoredRun active : runs.values()) {
            RunState state = active.state();
            if (state == RunState.ACCEPTED
                    || state == RunState.RUNNING
                    || state == RunState.COMPACTING) {
                throw new SessionBusyException(snapshot.key().sessionId());
            }
        }
        ensureNotBusy();
        if (!run.sessionKey().equals(snapshot.key())) {
            throw JaException.invalidArgument("Run sessionKey does not match the target session");
        }
        if (runs.containsKey(validRunId)) {
            throw new SessionConflictException(
                    snapshot.sessionId(), "Run id '" + validRunId + "' already exists for this session");
        }
        List<SessionEntry> validated =
                validateEntries(expectedVersion, expectedTipEntryId, initialBatch.entries());
        validateAttachments(initialBatch.attachments());
        applyAttachmentsValidated(initialBatch.attachments());
        SessionSnapshot updated = commitAppend(validated, Instant.now());
        operations.put(validOperationKey, validRunId);
        StoredRun ownedRun = ownerId == null
                ? run
                : run.withExecutionOwnership(RunOwnership.first(ownerId, leaseExpiresAt));
        runs.put(validRunId, ownedRun);
        activeRunId = validRunId;
        return new SessionStore.OperationAppendResult(
                updated, validRunId, false, ownedRun.executionOwnership());
    }

    /** Atomically finishes a run with final entries, attachments, terminal record, and marker. */
    synchronized SessionSnapshot finishRun(
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch finalBatch,
            StoredRun terminalRun,
            String operationKey) {
        return finishRun(
                expectedVersion,
                expectedTipEntryId,
                finalBatch,
                terminalRun,
                operationKey,
                (RunOwnership) null);
    }

    /** Finishes a run while fencing terminal publication to its durable execution owner. */
    synchronized SessionSnapshot finishRun(
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch finalBatch,
            StoredRun terminalRun,
            String operationKey,
            String ownerId) {
        return finishRun(
                expectedVersion,
                expectedTipEntryId,
                finalBatch,
                terminalRun,
                operationKey,
                ownerId == null ? null : requireOwnedToken(terminalRun.runId(), ownerId));
    }

    /** Finishes a run only under the complete current owner-and-generation fence. */
    synchronized SessionSnapshot finishRun(
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch finalBatch,
            StoredRun terminalRun,
            String operationKey,
            RunOwnership ownership) {
        Objects.requireNonNull(finalBatch, "finalBatch");
        Objects.requireNonNull(terminalRun, "terminalRun");
        String validOperationKey = OperationKeys.requireValidOperationKey(operationKey);
        String validRunId = OperationKeys.requireValidRunId(terminalRun.runId());
        String completedKey = OperationKeys.completedKey(validOperationKey);
        String existingCompleted = operations.get(completedKey);
        if (existingCompleted != null) {
            if (existingCompleted.equals(validRunId)) {
                return snapshot;
            }
            throw new SessionConflictException(
                    snapshot.sessionId(),
                    "Completed operation key '" + completedKey + "' is bound to another run");
        }
        ensureNotBusy();
        if (!terminalRun.sessionKey().equals(snapshot.key())) {
            throw JaException.invalidArgument("Run sessionKey does not match the target session");
        }
        if (!terminalRun.state().isTerminal()) {
            throw JaException.invalidArgument("Terminal run record must be in a terminal state");
        }
        if (!runs.containsKey(validRunId)) {
            throw new SessionConflictException(
                    snapshot.sessionId(), "Run id '" + validRunId + "' does not exist for this session");
        }
        verifyRunOwnership(validRunId, ownership);
        String existingPublic = operations.get(validOperationKey);
        if (existingPublic != null && !existingPublic.equals(validRunId)) {
            throw new SessionConflictException(
                    snapshot.sessionId(),
                    "Operation key '" + validOperationKey + "' is bound to another run");
        }
        List<SessionEntry> validated =
                validateEntries(expectedVersion, expectedTipEntryId, finalBatch.entries());
        validateAttachments(finalBatch.attachments());
        applyAttachmentsValidated(finalBatch.attachments());
        SessionSnapshot updated = commitAppend(validated, Instant.now());
        operations.put(completedKey, validRunId);
        StoredRun existingRun = runs.get(validRunId);
        runs.put(
                validRunId,
                existingRun == null
                        ? terminalRun
                        : terminalRun.withExecutionOwnership(existingRun.executionOwnership()));
        if (validRunId.equals(activeRunId)) {
            activeRunId = null;
        }
        return updated;
    }

    /** Claims execution ownership for a recoverable nonterminal run after exclusive recovery CAS. */
    synchronized boolean claimRunExecutionOwner(String runId, String ownerId) {
        return claimRunExecutionOwnership(
                        runId,
                        ownerId,
                        Instant.now(),
                        Instant.now().plus(RunOwnership.DEFAULT_LEASE))
                .isPresent();
    }

    /** Atomically acquires the next fencing generation when the prior recovery lease allows it. */
    synchronized Optional<StoredRun> claimRunExecutionOwnership(
            String runId, String ownerId, Instant now, Instant leaseExpiresAt) {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(ownerId, "ownerId");
        Objects.requireNonNull(now, "now");
        Objects.requireNonNull(leaseExpiresAt, "leaseExpiresAt");
        return claimOwnership(runId, ownerId, now, leaseExpiresAt, false);
    }

    /** Claims a committed post-tool checkpoint with one ownership-and-recovery CAS. */
    synchronized Optional<StoredRun> claimPostToolRecovery(
            String runId, String ownerId, Instant now, Instant leaseExpiresAt) {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(ownerId, "ownerId");
        Objects.requireNonNull(now, "now");
        Objects.requireNonNull(leaseExpiresAt, "leaseExpiresAt");
        return claimOwnership(runId, ownerId, now, leaseExpiresAt, true);
    }

    /**
     * Renews the durable execution lease of a non-terminal run under the exact
     * owner-and-generation fence.
     *
     * <p>Updates {@code executionLeaseExpiresAt} ONLY when the supplied owner and generation match
     * the persisted fencing token AND the run state is non-terminal ({@code ACCEPTED} or
     * {@code RUNNING}). When the persisted state is {@code ACCEPTED}, this method atomically
     * transitions it to {@code RUNNING} under the same owner+generation predicate — closing the
     * gap where a fresh run is persisted as ACCEPTED but the local handle has already transitioned
     * to RUNNING. Returns {@code true} when renewed, {@code false} when the run is terminal,
     * missing, or fenced differently.
     */
    synchronized boolean renewRunExecutionLease(
            String runId, String ownerId, long generation, Instant newLeaseExpiresAt) {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(ownerId, "ownerId");
        Objects.requireNonNull(newLeaseExpiresAt, "newLeaseExpiresAt");
        StoredRun existing = runs.get(runId);
        if (existing == null || existing.state().isTerminal()) {
            return false;
        }
        if (existing.state() != RunState.ACCEPTED && existing.state() != RunState.RUNNING) {
            return false;
        }
        RunOwnership current = existing.executionOwnership();
        if (current == null
                || !current.executionOwner().equals(ownerId)
                || current.executionGeneration() != generation) {
            return false;
        }
        StoredRun renewed = existing.withExecutionOwnership(
                new RunOwnership(ownerId, generation, newLeaseExpiresAt));
        if (existing.state() == RunState.ACCEPTED) {
            // Atomically transition ACCEPTED -> RUNNING under the same owner+generation fence so
            // the persisted state matches the local handle's active execution segment.
            renewed = new StoredRun(
                    renewed.sessionKey(),
                    renewed.runId(),
                    RunState.RUNNING,
                    renewed.version() + 1L,
                    renewed.firstEntryId(),
                    renewed.finalEntryId(),
                    renewed.turns(),
                    renewed.totalUsage(),
                    renewed.activeDuration(),
                    renewed.outputContractId(),
                    renewed.outputContractFingerprint(),
                    renewed.parentSessionId(),
                    renewed.parentRunId(),
                    renewed.depth(),
                    renewed.errorCode(),
                    renewed.errorMessage(),
                    renewed.createdAt(),
                    Instant.now(),
                    renewed.completedAt(),
                    renewed.executionOwner(),
                    renewed.executionGeneration(),
                    renewed.executionLeaseExpiresAt());
        }
        runs.put(runId, renewed);
        return true;
    }

    /** Performs the shared ownership CAS, optionally requiring a durable post-tool marker. */
    private Optional<StoredRun> claimOwnership(
            String runId,
            String ownerId,
            Instant now,
            Instant leaseExpiresAt,
            boolean requirePostToolCheckpoint) {
        StoredRun existing = runs.get(runId);
        if (existing == null
                || existing.state().isTerminal()
                || (requirePostToolCheckpoint && existing.state() != RunState.RUNNING)
                || (requirePostToolCheckpoint && hasOpenBatch())
                || (activeRunId != null && !activeRunId.equals(runId))) {
            return Optional.empty();
        }
        if (requirePostToolCheckpoint && !hasPostToolCheckpoint(runId)) {
            return Optional.empty();
        }
        RunOwnership current = existing.executionOwnership();
        if (current != null) {
            // P1-04: For post-tool recovery, require the persisted execution lease to have
            // ACTUALLY expired (or the owner to be confirmed closed) before allowing takeover.
            // A continuously-renewed lease must never be stolen by a second runtime.
            if (requirePostToolCheckpoint) {
                boolean leaseExpired = current.leaseExpiresAt() != null
                        && !now.isBefore(current.leaseExpiresAt());
                if (!leaseExpired) {
                    return Optional.empty();
                }
            } else if (!current.isExpiredAt(now)) {
                return Optional.empty();
            }
        }
        long generation = current == null ? 1L : current.executionGeneration() + 1L;
        StoredRun claimed = existing.withExecutionOwnership(
                new RunOwnership(ownerId, generation, leaseExpiresAt), now);
        runs.put(runId, claimed);
        activeRunId = runId;
        return Optional.of(claimed);
    }

    /** Returns whether the durable custom-entry log contains the exact post-tool marker. */
    private boolean hasPostToolCheckpoint(String runId) {
        for (SessionEntry entry : entries) {
            if (entry.type() == EntryType.CUSTOM
                    && entry.payload() instanceof JsonObject object
                    && PostToolCheckpoint.KIND.equals(stringKind(object))
                    && runId.equals(stringRunId(object))) {
                return true;
            }
        }
        return false;
    }

    /** Reads the checkpoint kind without decoding attachment bodies. */
    private static String stringKind(JsonObject object) {
        return object.get("kind")
                instanceof io.github.kongweiguang.ja.ai.domain.json.JsonString string
                ? string.value()
                : null;
    }

    /** Reads the checkpoint run identity without decoding attachment bodies. */
    private static String stringRunId(JsonObject object) {
        return object.get("runId")
                instanceof io.github.kongweiguang.ja.ai.domain.json.JsonString string
                ? string.value()
                : null;
    }

    /** Resolves the current token for legacy owner-id calls without weakening token-based calls. */
    private RunOwnership requireOwnedToken(String runId, String ownerId) {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(ownerId, "ownerId");
        StoredRun run = runs.get(runId);
        RunOwnership current = run == null ? null : run.executionOwnership();
        if (current == null || !current.executionOwner().equals(ownerId)) {
            throw new SessionConflictException(
                    snapshot.sessionId(),
                    "Run '" + runId + "' is not owned by runtime " + ownerId);
        }
        return current;
    }

    /** Rejects stale generations, owner mismatches, terminal writes, and cross-run mutations. */
    private void verifyRunOwnership(String expectedRunId, RunOwnership ownership) {
        if (expectedRunId == null) {
            return;
        }
        StoredRun existing = runs.get(expectedRunId);
        if (existing == null) {
            if (ownership != null) {
                throw new SessionConflictException(
                        snapshot.sessionId(), "Run '" + expectedRunId + "' does not exist");
            }
            // Legacy direct-store approval fixtures may suspend without a run row. Owned runtime
            // calls always carry a token and can never use this unowned compatibility path.
            return;
        }
        if (activeRunId != null && !activeRunId.equals(expectedRunId)) {
            throw new SessionConflictException(
                    snapshot.sessionId(),
                    "Run '" + expectedRunId + "' is not the active durable run of this session");
        }
        if (existing.state().isTerminal()) {
            throw new SessionConflictException(
                    snapshot.sessionId(), "Run '" + expectedRunId + "' is already terminal");
        }
        RunOwnership recorded = existing.executionOwnership();
        if (recorded == null) {
            if (ownership != null) {
                throw new SessionConflictException(
                        snapshot.sessionId(), "Run '" + expectedRunId + "' has no execution owner");
            }
        } else if (ownership == null || !recorded.matches(ownership)) {
            throw new SessionConflictException(
                    snapshot.sessionId(),
                    "Run '" + expectedRunId + "' is fenced by a different execution generation");
        }
        activeRunId = expectedRunId;
    }

    /** Finds an idempotency operation without changing the session version. */
    synchronized Optional<String> findRunId(String operationKey) {
        return Optional.ofNullable(operations.get(Objects.requireNonNull(operationKey, "operationKey")));
    }

    /** Records an idempotency operation once and rejects conflicting reuse. */
    synchronized void recordRunOperation(String operationKey, String runId) {
        recordValidatedOperation(
                OperationKeys.requireValidOperationKey(operationKey),
                OperationKeys.requireValidRunId(runId));
    }

    /** Records the internal completion marker while keeping the reserved namespace closed to callers. */
    synchronized void recordCompletedOperation(String operationKey, String runId) {
        recordValidatedOperation(
                OperationKeys.completedKey(operationKey),
                OperationKeys.requireValidRunId(runId));
    }

    /** Replays a persisted public binding or completion marker after applying the same policy checks. */
    synchronized void replayOperation(String operationKey, String runId) {
        recordValidatedOperation(
                OperationKeys.requireStoredOperationKey(operationKey),
                OperationKeys.requireValidRunId(runId));
    }

    /** Replays one persisted entries transaction including optional attachment metadata. */
    synchronized void replayEntries(
            SessionSnapshot loggedSnapshot,
            List<SessionEntry> newEntries,
            List<AttachmentRef> attachmentRefs,
            String operationKey,
            String runId) {
        Objects.requireNonNull(loggedSnapshot, "loggedSnapshot");
        Objects.requireNonNull(newEntries, "newEntries");
        Objects.requireNonNull(attachmentRefs, "attachmentRefs");
        if ((operationKey == null) != (runId == null)) {
            throw JaException.protocolError("Incomplete operation binding record");
        }
        if (hasOpenBatch()) {
            throw JaException.protocolError("Direct entries record while approval batch is open");
        }
        if (newEntries.isEmpty()) {
            if (!snapshot.equals(loggedSnapshot)) {
                throw JaException.protocolError("Operation record header mismatch");
            }
            if (!attachmentRefs.isEmpty()) {
                validateAttachmentRefs(attachmentRefs);
                applyAttachmentRefsValidated(attachmentRefs);
            }
            if (operationKey != null) {
                replayOperation(operationKey, runId);
            } else if (attachmentRefs.isEmpty()) {
                throw JaException.protocolError("Empty entries record");
            }
            return;
        }
        long expectedVersion = loggedSnapshot.version() - newEntries.size();
        SessionSnapshot reproduced = appendEntriesInternal(
                expectedVersion,
                newEntries.getFirst().parentId(),
                newEntries,
                loggedSnapshot.updatedAt());
        if (!reproduced.equals(loggedSnapshot)) {
            throw JaException.protocolError("Entry header mismatch");
        }
        if (!attachmentRefs.isEmpty()) {
            validateAttachmentRefs(attachmentRefs);
            applyAttachmentRefsValidated(attachmentRefs);
        }
        if (operationKey != null) {
            replayOperation(operationKey, runId);
        }
    }

    /** Replays one persisted suspended-batch transaction and optional updated run record. */
    synchronized void replayApprovalSuspend(
            SessionSnapshot loggedSnapshot,
            SessionEntry assistantEntry,
            StoredApprovalBatch storedBatch,
            StoredRun updatedRun) {
        replayApprovalSuspend(loggedSnapshot, assistantEntry, storedBatch, updatedRun, List.of());
    }

    /** Replays one suspended approval batch while applying queued attachment metadata references. */
    synchronized void replayApprovalSuspend(
            SessionSnapshot loggedSnapshot,
            SessionEntry assistantEntry,
            StoredApprovalBatch storedBatch,
            StoredRun updatedRun,
            List<AttachmentRef> attachmentRefs) {
        Objects.requireNonNull(loggedSnapshot, "loggedSnapshot");
        Objects.requireNonNull(assistantEntry, "assistantEntry");
        Objects.requireNonNull(storedBatch, "storedBatch");
        Objects.requireNonNull(attachmentRefs, "attachmentRefs");
        if (hasOpenBatch()) {
            throw JaException.protocolError("Duplicate open approval batch during JSONL replay");
        }
        if (!storedBatch.batch().sessionKey().equals(snapshot.key())
                || !storedBatch.batch().assistantEntryId().equals(assistantEntry.id())
                || storedBatch.state() != ApprovalBatchStatus.WAITING
                || storedBatch.batchVersion() != 0L) {
            throw JaException.protocolError("Invalid suspended approval batch record");
        }
        long expectedVersion = loggedSnapshot.version() - 1L;
        SessionSnapshot reproduced = appendEntriesInternal(
                expectedVersion, assistantEntry.parentId(), List.of(assistantEntry), loggedSnapshot.updatedAt());
        if (!reproduced.equals(loggedSnapshot)) {
            throw JaException.protocolError("Approval suspend header mismatch");
        }
        if (!attachmentRefs.isEmpty()) {
            validateAttachmentRefs(attachmentRefs);
            applyAttachmentRefsValidated(attachmentRefs);
        }
        batches.put(storedBatch.batch().batchId(), storedBatch);
        if (updatedRun != null) {
            putReplayRun(updatedRun);
        }
    }

    /** Replays one approval batch state update that does not append session entries. */
    synchronized void replayApprovalUpdate(StoredApprovalBatch updatedBatch, StoredRun updatedRun) {
        replayApprovalUpdate(updatedBatch, updatedRun, null);
    }

    /** Replays one approval update including optional frozen claim-time resolutions. */
    synchronized void replayApprovalUpdate(
            StoredApprovalBatch updatedBatch,
            StoredRun updatedRun,
            List<ApprovalResolution> frozenResolutions) {
        replayApprovalUpdate(updatedBatch, updatedRun, frozenResolutions, List.of());
    }

    /** Replays one approval update including queued attachment metadata references. */
    synchronized void replayApprovalUpdate(
            StoredApprovalBatch updatedBatch,
            StoredRun updatedRun,
            List<ApprovalResolution> frozenResolutions,
            List<AttachmentRef> attachmentRefs) {
        Objects.requireNonNull(updatedBatch, "updatedBatch");
        Objects.requireNonNull(attachmentRefs, "attachmentRefs");
        if (!updatedBatch.batch().sessionKey().equals(snapshot.key())) {
            throw JaException.protocolError("Approval batch sessionKey mismatch during replay");
        }
        StoredApprovalBatch existing = batches.get(updatedBatch.batch().batchId());
        if (existing == null) {
            throw JaException.protocolError(
                    "Approval update references unknown batch: " + updatedBatch.batch().batchId());
        }
        if (!attachmentRefs.isEmpty()) {
            validateAttachmentRefs(attachmentRefs);
            applyAttachmentRefsValidated(attachmentRefs);
        }
        batches.put(updatedBatch.batch().batchId(), updatedBatch);
        if (updatedBatch.state() == ApprovalBatchStatus.EXECUTING) {
            if (frozenResolutions != null) {
                claimResolutions.put(updatedBatch.batch().batchId(), List.copyOf(frozenResolutions));
            }
            activeRunId = updatedBatch.batch().continuation().runId();
        }
        if (updatedRun != null) {
            putReplayRun(updatedRun);
        }
    }

    /** Replays one approval batch transition that appends entries and attachments atomically. */
    synchronized void replayApprovalAppend(
            SessionSnapshot loggedSnapshot,
            List<SessionEntry> newEntries,
            List<AttachmentRef> attachmentRefs,
            StoredApprovalBatch updatedBatch,
            StoredRun updatedRun) {
        Objects.requireNonNull(loggedSnapshot, "loggedSnapshot");
        Objects.requireNonNull(newEntries, "newEntries");
        Objects.requireNonNull(attachmentRefs, "attachmentRefs");
        Objects.requireNonNull(updatedBatch, "updatedBatch");
        if (!updatedBatch.batch().sessionKey().equals(snapshot.key())) {
            throw JaException.protocolError("Approval batch sessionKey mismatch during replay");
        }
        StoredApprovalBatch existing = batches.get(updatedBatch.batch().batchId());
        if (existing == null) {
            throw JaException.protocolError(
                    "Approval completion references unknown batch: " + updatedBatch.batch().batchId());
        }
        if (newEntries.isEmpty()) {
            if (!snapshot.equals(loggedSnapshot)) {
                throw JaException.protocolError("Approval append header mismatch");
            }
        } else {
            long expectedVersion = loggedSnapshot.version() - newEntries.size();
            SessionSnapshot reproduced = appendEntriesInternal(
                    expectedVersion,
                    newEntries.getFirst().parentId(),
                    newEntries,
                    loggedSnapshot.updatedAt());
            if (!reproduced.equals(loggedSnapshot)) {
                throw JaException.protocolError("Approval append header mismatch");
            }
        }
        if (!attachmentRefs.isEmpty()) {
            validateAttachmentRefs(attachmentRefs);
            applyAttachmentRefsValidated(attachmentRefs);
        }
        batches.put(updatedBatch.batch().batchId(), updatedBatch);
        if (updatedRun != null) {
            putReplayRun(updatedRun);
        }
    }

    /** Replays one atomic run-start transaction. */
    synchronized void replayRunStart(
            SessionSnapshot loggedSnapshot,
            List<SessionEntry> newEntries,
            List<AttachmentRef> attachmentRefs,
            String operationKey,
            String runId,
            StoredRun run) {
        Objects.requireNonNull(loggedSnapshot, "loggedSnapshot");
        Objects.requireNonNull(newEntries, "newEntries");
        Objects.requireNonNull(attachmentRefs, "attachmentRefs");
        Objects.requireNonNull(run, "run");
        if (!run.sessionKey().equals(snapshot.key()) || !run.runId().equals(runId)) {
            throw JaException.protocolError("Run start record does not match its session identity");
        }
        if (hasOpenBatch()) {
            throw JaException.protocolError("Run start record while approval batch is open");
        }
        replaySnapshotAppend(loggedSnapshot, newEntries);
        if (!attachmentRefs.isEmpty()) {
            validateAttachmentRefs(attachmentRefs);
            applyAttachmentRefsValidated(attachmentRefs);
        }
        replayOperation(operationKey, runId);
        putReplayRun(run);
    }

    /** Replays one atomic run-finish transaction including its terminal record and marker. */
    synchronized void replayRunFinish(
            SessionSnapshot loggedSnapshot,
            List<SessionEntry> newEntries,
            List<AttachmentRef> attachmentRefs,
            String completedKey,
            String runId,
            StoredRun terminalRun) {
        Objects.requireNonNull(loggedSnapshot, "loggedSnapshot");
        Objects.requireNonNull(newEntries, "newEntries");
        Objects.requireNonNull(attachmentRefs, "attachmentRefs");
        Objects.requireNonNull(terminalRun, "terminalRun");
        if (!terminalRun.sessionKey().equals(snapshot.key())
                || !terminalRun.runId().equals(runId)) {
            throw JaException.protocolError("Run finish record does not match its session identity");
        }
        if (!runs.containsKey(runId)) {
            throw JaException.protocolError("Run finish references an unknown run: " + runId);
        }
        if (hasOpenBatch()) {
            throw JaException.protocolError("Run finish record while approval batch is open");
        }
        replaySnapshotAppend(loggedSnapshot, newEntries);
        if (!attachmentRefs.isEmpty()) {
            validateAttachmentRefs(attachmentRefs);
            applyAttachmentRefsValidated(attachmentRefs);
        }
        replayOperation(completedKey, runId);
        putReplayRun(terminalRun);
    }

    /** Replays one durable ownership-generation CAS without changing lifecycle state. */
    synchronized void replayRunOwnership(StoredRun updatedRun) {
        putReplayRun(Objects.requireNonNull(updatedRun, "updatedRun"));
    }

    /** Replays an append portion of a transaction while comparing against the logged snapshot. */
    private void replaySnapshotAppend(SessionSnapshot loggedSnapshot, List<SessionEntry> newEntries) {
        if (newEntries.isEmpty()) {
            if (!snapshot.equals(loggedSnapshot)) {
                throw JaException.protocolError("Transaction header mismatch during JSONL replay");
            }
            return;
        }
        long expectedVersion = loggedSnapshot.version() - newEntries.size();
        SessionSnapshot reproduced = appendEntriesInternal(
                expectedVersion,
                newEntries.getFirst().parentId(),
                newEntries,
                loggedSnapshot.updatedAt());
        if (!reproduced.equals(loggedSnapshot)) {
            throw JaException.protocolError("Transaction header mismatch during JSONL replay");
        }
    }

    /** Stores one replayed run record after verifying session ownership. */
    private void putReplayRun(StoredRun run) {
        if (!run.sessionKey().equals(snapshot.key())) {
            throw JaException.protocolError("Run record sessionKey mismatch during JSONL replay");
        }
        runs.put(run.runId(), run);
        if (run.state().isTerminal()) {
            if (run.runId().equals(activeRunId)) {
                activeRunId = null;
            }
        } else {
            activeRunId = run.runId();
        }
    }

    /** Updates the matching run record when the session already persisted one for the batch run. */
    private void updateRunForBatch(
            SuspendedToolBatch batch, RunState target, Instant now, boolean terminal) {
        String runId = batch.continuation().runId();
        StoredRun existing = runs.get(runId);
        if (existing == null) {
            return;
        }
        Instant completedAt = terminal
                ? (existing.completedAt() == null ? now : existing.completedAt())
                : existing.completedAt();
        StoredRun updated = new StoredRun(
                existing.sessionKey(),
                existing.runId(),
                target,
                existing.version() + 1L,
                existing.firstEntryId(),
                existing.finalEntryId(),
                existing.turns(),
                existing.totalUsage(),
                existing.activeDuration(),
                existing.outputContractId(),
                existing.outputContractFingerprint(),
                existing.parentSessionId(),
                existing.parentRunId(),
                existing.depth(),
                existing.errorCode(),
                existing.errorMessage(),
                existing.createdAt(),
                now,
                completedAt,
                existing.executionOwner(),
                existing.executionGeneration(),
                existing.executionLeaseExpiresAt());
        runs.put(runId, updated);
    }

    /** Builds the client-facing batch view with a millisecond server clock snapshot. */
    private static ApprovalBatchView batchView(
            StoredApprovalBatch stored, Instant serverTime) {
        return new ApprovalBatchView(
                stored.batch().batchId(),
                stored.batch().continuation().runId(),
                stored.batchVersion(),
                stored.batch().expectedSessionVersion(),
                stored.approvals(),
                serverTime);
    }

    /** Stores one already validated binding and rejects attempts to rebind it to another run. */
    private void recordValidatedOperation(String operationKey, String runId) {
        String existing = operations.putIfAbsent(operationKey, runId);
        if (existing != null && !existing.equals(runId)) {
            throw new SessionConflictException(
                    snapshot.sessionId(),
                    "Operation key '" + operationKey + "' is already bound to run '" + existing + "'");
        }
    }

    /** Appends entries after checking both optimistic-lock values and validating every node. */
    private SessionSnapshot appendEntriesInternal(
            long expectedVersion,
            String expectedTipEntryId,
            List<SessionEntry> newEntries,
            Instant updatedAt) {
        List<SessionEntry> validated = validateEntries(expectedVersion, expectedTipEntryId, newEntries);
        return commitAppend(validated, updatedAt);
    }

    /** Validates CAS and every entry before any state mutation. */
    private List<SessionEntry> validateEntries(
            long expectedVersion, String expectedTipEntryId, List<SessionEntry> newEntries) {
        Objects.requireNonNull(newEntries, "newEntries");
        List<SessionEntry> copy = List.copyOf(newEntries);
        verifyVersion(expectedVersion);
        if (!Objects.equals(expectedTipEntryId, snapshot.tipEntryId())) {
            throw new SessionConflictException(
                    snapshot.sessionId(),
                    expectedVersion,
                    snapshot.version(),
                    "Session tip conflict: expected " + expectedTipEntryId + " but actual is "
                            + snapshot.tipEntryId(),
                    null);
        }
        if (copy.isEmpty()) {
            return copy;
        }
        String expectedParentId = snapshot.tipEntryId();
        long expectedRevision = snapshot.version();
        Set<String> entryIds = new HashSet<>();
        entries.forEach(entry -> entryIds.add(entry.id()));
        for (SessionEntry entry : copy) {
            expectedRevision++;
            validateEntry(entry, expectedParentId, expectedRevision, entryIds);
            expectedParentId = entry.id();
        }
        return copy;
    }

    /** Commits a fully validated entry batch and advances the immutable snapshot once per entry. */
    private SessionSnapshot commitAppend(List<SessionEntry> validated, Instant updatedAt) {
        if (validated.isEmpty()) {
            return snapshot;
        }
        entries.addAll(validated);
        SessionEntry tip = validated.getLast();
        snapshot = new SessionSnapshot(
                snapshot.key(),
                snapshot.version() + validated.size(),
                tip.id(),
                snapshot.title(),
                snapshot.metadata(),
                snapshot.createdAt(),
                updatedAt);
        return snapshot;
    }

    /** Rejects direct mutations while an open approval batch owns the session boundary. */
    private void ensureNotBusy() {
        if (hasOpenBatch()) {
            throw JaException.approvalConflict(
                    "Session '" + snapshot.sessionId() + "' has an open approval batch");
        }
    }

    /** Validates attachment metadata conflicts without touching existing payloads. */
    private void validateAttachments(List<StoredAttachment> attachments) {
        Objects.requireNonNull(attachments, "attachments");
        Map<String, AttachmentRef> incoming = new LinkedHashMap<>();
        for (StoredAttachment attachment : attachments) {
            Objects.requireNonNull(attachment, "attachment");
            AttachmentRef reference = attachment.reference();
            AttachmentRef existing = attachmentRefs.get(reference.attachmentId());
            if (existing != null && !existing.equals(reference)) {
                throw JaException.invalidArgument(
                        "Attachment '" + reference.attachmentId()
                                + "' already exists with different metadata");
            }
            AttachmentRef prior = incoming.putIfAbsent(reference.attachmentId(), reference);
            if (prior != null && !prior.equals(reference)) {
                throw JaException.invalidArgument(
                        "Attachment '" + reference.attachmentId()
                                + "' appears with conflicting metadata in one batch");
            }
        }
    }

    /** Stores already validated attachment metadata and defensive content copies. */
    private void applyAttachmentsValidated(List<StoredAttachment> attachments) {
        for (StoredAttachment attachment : attachments) {
            AttachmentRef reference = attachment.reference();
            attachmentRefs.put(reference.attachmentId(), reference);
            attachmentContents.put(
                    reference.attachmentId(), new StoredAttachment(reference, attachment.content()));
        }
    }

    /** Validates metadata-only attachment references during JSONL replay. */
    private void validateAttachmentRefs(List<AttachmentRef> references) {
        Map<String, AttachmentRef> incoming = new LinkedHashMap<>();
        for (AttachmentRef reference : references) {
            Objects.requireNonNull(reference, "reference");
            AttachmentRef existing = attachmentRefs.get(reference.attachmentId());
            if (existing != null && !existing.equals(reference)) {
                throw JaException.invalidArgument(
                        "Attachment '" + reference.attachmentId()
                                + "' already exists with different metadata");
            }
            AttachmentRef prior = incoming.putIfAbsent(reference.attachmentId(), reference);
            if (prior != null && !prior.equals(reference)) {
                throw JaException.invalidArgument(
                        "Attachment '" + reference.attachmentId()
                                + "' appears with conflicting metadata in one record");
            }
        }
    }

    /** Stores already validated metadata-only attachment references during replay. */
    private void applyAttachmentRefsValidated(List<AttachmentRef> references) {
        for (AttachmentRef reference : references) {
            attachmentRefs.put(reference.attachmentId(), reference);
        }
    }

    /** Checks the expected version before any mutation. */
    private void verifyVersion(long expectedVersion) {
        if (snapshot.version() != expectedVersion) {
            throw new SessionConflictException(snapshot.sessionId(), expectedVersion, snapshot.version());
        }
    }

    /** Locates the open or latest stored batch containing the submitted approval identity. */
    private StoredApprovalBatch locateBatchForDecision(String approvalId) {
        StoredApprovalBatch open = findOpenBatch().orElse(null);
        if (open != null && containsApproval(open, approvalId)) {
            return open;
        }
        StoredApprovalBatch matching = null;
        for (StoredApprovalBatch candidate : batches.values()) {
            if (containsApproval(candidate, approvalId)) {
                matching = candidate;
            }
        }
        return matching != null ? matching : open;
    }

    /** Returns whether one stored batch owns the given approval identity. */
    private static boolean containsApproval(StoredApprovalBatch stored, String approvalId) {
        for (ApprovalView view : stored.approvals()) {
            if (view.request().approvalId().equals(approvalId)) {
                return true;
            }
        }
        return false;
    }

    /** Renewable claim lease recorded outside the immutable approval batch record. */
    private record BatchLease(String claimId, Instant expiresAt) {
        private BatchLease {
            Objects.requireNonNull(claimId, "claimId");
            Objects.requireNonNull(expiresAt, "expiresAt");
        }
    }

    /** Returns whether an approval batch lifecycle state still guards the session. */
    private static boolean isOpen(ApprovalBatchStatus state) {
        return state == ApprovalBatchStatus.WAITING
                || state == ApprovalBatchStatus.READY
                || state == ApprovalBatchStatus.EXECUTING
                || state == ApprovalBatchStatus.OUTCOME_UNKNOWN;
    }

    /** Validates identity, revision, parent linkage, and global id uniqueness for one appended node. */
    private void validateEntry(
            SessionEntry entry, String expectedParentId, long expectedRevision, Set<String> entryIds) {
        Objects.requireNonNull(entry, "entry");
        if (!snapshot.sessionId().equals(entry.sessionId())) {
            throw JaException.invalidArgument("Entry sessionId does not match the target session");
        }
        if (entry.revision() != expectedRevision) {
            throw JaException.invalidArgument(
                    "Entry revision must be " + expectedRevision + " but was " + entry.revision());
        }
        if (!Objects.equals(expectedParentId, entry.parentId())) {
            throw JaException.invalidArgument("Entry parentId does not continue the current tip");
        }
        if (!entryIds.add(entry.id())) {
            throw JaException.invalidArgument("Duplicate session entry id: " + entry.id());
        }
    }
}
