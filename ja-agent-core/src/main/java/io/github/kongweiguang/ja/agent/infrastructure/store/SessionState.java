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
import io.github.kongweiguang.ja.agent.domain.session.DecisionWriteResult;
import io.github.kongweiguang.ja.agent.domain.session.EntryBatch;
import io.github.kongweiguang.ja.agent.domain.session.EntryType;
import io.github.kongweiguang.ja.agent.domain.session.OperationKeys;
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
import io.github.kongweiguang.ja.ai.domain.model.Message;
import java.time.Instant;
import java.util.ArrayList;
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

    /** Creates state for an existing header during log replay. */
    SessionState(SessionSnapshot snapshot) {
        this.snapshot = Objects.requireNonNull(snapshot, "snapshot");
    }

    /** Creates version-zero state with identical creation and update timestamps. */
    static SessionState create(SessionKey key, String title, Map<String, String> metadata) {
        Instant now = Instant.now();
        return new SessionState(new SessionSnapshot(key, 0L, null, title, metadata, now, now));
    }

    /**
     * Builds a fully initialized child session state from one frozen parent context seed.
     *
     * <p>Every inherited message receives a fresh entry identity and linear revision chain, then the
     * source custom record is appended as the new tip so context projection reads messages naturally.
     */
    static SessionState seeded(
            SessionKey childKey,
            String title,
            Map<String, String> metadata,
            InitialContextSeed seed,
            List<StoredAttachment> attachments) {
        Objects.requireNonNull(childKey, "childKey");
        Objects.requireNonNull(metadata, "metadata");
        Objects.requireNonNull(seed, "seed");
        Objects.requireNonNull(attachments, "attachments");
        seed.validateTargetSession(childKey);
        Instant now = Instant.now();
        Instant entryTime = seed.capturedAt();
        SessionState state = new SessionState(
                new SessionSnapshot(childKey, 0L, null, title, metadata, now, now));
        List<SessionEntry> newEntries = new ArrayList<>();
        String parentId = null;
        long revision = 0L;
        for (Message message : seed.messages()) {
            revision++;
            String entryId = "seed-" + UUID.randomUUID();
            newEntries.add(SessionEntry.message(
                    entryId, childKey.sessionId(), parentId, revision, message, entryTime));
            parentId = entryId;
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
        List<SessionEntry> validated = state.validateEntries(0L, null, newEntries);
        state.validateAttachments(attachments);
        state.applyAttachmentsValidated(attachments);
        state.commitAppend(validated, now);
        return state;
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
        Objects.requireNonNull(assistantEntry, "assistantEntry");
        Objects.requireNonNull(batch, "batch");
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
        StoredApprovalBatch stored = findOpenBatch()
                .orElseThrow(() -> JaException.approvalConflict(
                        "Session '" + snapshot.sessionId() + "' has no open approval batch"));
        if (stored.state() != ApprovalBatchStatus.WAITING
                && stored.state() != ApprovalBatchStatus.READY) {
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
                stored.claimId());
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
            resolutions.add(view.resolution());
        }
        long nextVersion = stored.batchVersion() + 1L;
        StoredApprovalBatch executing = new StoredApprovalBatch(
                stored.batch(),
                ApprovalBatchStatus.EXECUTING,
                nextVersion,
                stored.approvals(),
                claimId);
        batches.put(batchId, executing);
        updateRunForBatch(stored.batch(), RunState.RUNNING, now, false);
        return Optional.of(new ApprovalClaim(
                batchId, claimId, nextVersion, stored.batch(), resolutions));
    }

    /** Atomically appends tool results and closes the executing batch owned by the claim. */
    synchronized SessionSnapshot completeBatch(ApprovalClaim claim, EntryBatch toolResultBatch) {
        Objects.requireNonNull(claim, "claim");
        Objects.requireNonNull(toolResultBatch, "toolResultBatch");
        StoredApprovalBatch stored = batches.get(claim.batchId());
        if (stored == null) {
            throw JaException.approvalConflict("Unknown approval batch: " + claim.batchId());
        }
        if (stored.state() == ApprovalBatchStatus.COMPLETED
                && Objects.equals(stored.claimId(), claim.claimId())) {
            return snapshot;
        }
        if (stored.state() != ApprovalBatchStatus.EXECUTING
                || !Objects.equals(stored.claimId(), claim.claimId())
                || stored.batchVersion() != claim.batchVersion()) {
            throw JaException.approvalConflict(
                    "Approval batch '" + claim.batchId() + "' is not owned by the supplied claim");
        }
        long expectedVersion = stored.batch().expectedSessionVersion();
        String expectedTip = stored.batch().expectedTipEntryId();
        List<SessionEntry> validated =
                validateEntries(expectedVersion, expectedTip, toolResultBatch.entries());
        validateAttachments(toolResultBatch.attachments());
        applyAttachmentsValidated(toolResultBatch.attachments());
        SessionSnapshot updated = commitAppend(validated, Instant.now());
        StoredApprovalBatch completed = new StoredApprovalBatch(
                stored.batch(),
                ApprovalBatchStatus.COMPLETED,
                stored.batchVersion() + 1L,
                stored.approvals(),
                stored.claimId());
        batches.put(claim.batchId(), completed);
        return updated;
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
                stored.claimId());
        batches.put(batchId, unknown);
    }

    /** Atomically starts a run with initial entries, attachments, operation binding, and record. */
    synchronized SessionStore.OperationAppendResult startRun(
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch initialBatch,
            StoredRun run,
            String operationKey) {
        Objects.requireNonNull(initialBatch, "initialBatch");
        Objects.requireNonNull(run, "run");
        String validOperationKey = OperationKeys.requireValidOperationKey(operationKey);
        String validRunId = OperationKeys.requireValidRunId(run.runId());
        String existing = operations.get(validOperationKey);
        if (existing != null) {
            return new SessionStore.OperationAppendResult(snapshot, existing, true);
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
        runs.put(validRunId, run);
        return new SessionStore.OperationAppendResult(updated, validRunId, false);
    }

    /** Atomically finishes a run with final entries, attachments, terminal record, and marker. */
    synchronized SessionSnapshot finishRun(
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch finalBatch,
            StoredRun terminalRun,
            String operationKey) {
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
        runs.put(validRunId, terminalRun);
        return updated;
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
        Objects.requireNonNull(loggedSnapshot, "loggedSnapshot");
        Objects.requireNonNull(assistantEntry, "assistantEntry");
        Objects.requireNonNull(storedBatch, "storedBatch");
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
        batches.put(storedBatch.batch().batchId(), storedBatch);
        if (updatedRun != null) {
            putReplayRun(updatedRun);
        }
    }

    /** Replays one approval batch state update that does not append session entries. */
    synchronized void replayApprovalUpdate(StoredApprovalBatch updatedBatch, StoredRun updatedRun) {
        Objects.requireNonNull(updatedBatch, "updatedBatch");
        if (!updatedBatch.batch().sessionKey().equals(snapshot.key())) {
            throw JaException.protocolError("Approval batch sessionKey mismatch during replay");
        }
        StoredApprovalBatch existing = batches.get(updatedBatch.batch().batchId());
        if (existing == null) {
            throw JaException.protocolError(
                    "Approval update references unknown batch: " + updatedBatch.batch().batchId());
        }
        batches.put(updatedBatch.batch().batchId(), updatedBatch);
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
        runs.put(runId, run);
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
        runs.put(runId, terminalRun);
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
                completedAt);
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
