/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.infrastructure.store;

import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalSubmission;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalView;
import io.github.kongweiguang.ja.agent.domain.approval.SuspendedToolBatch;
import io.github.kongweiguang.ja.agent.domain.session.ApprovalClaim;
import io.github.kongweiguang.ja.agent.domain.session.ChildRunAdmission;
import io.github.kongweiguang.ja.agent.domain.session.DecisionWriteResult;
import io.github.kongweiguang.ja.agent.domain.session.EntryBatch;
import io.github.kongweiguang.ja.agent.domain.session.ExpiredApprovalRef;
import io.github.kongweiguang.ja.agent.domain.session.RunOwnership;
import io.github.kongweiguang.ja.agent.domain.session.SessionConflictException;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionNotFoundException;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.domain.session.SessionStore;
import io.github.kongweiguang.ja.agent.domain.session.StoredApprovalBatch;
import io.github.kongweiguang.ja.agent.domain.session.StoredAttachment;
import io.github.kongweiguang.ja.agent.domain.session.StoredRun;
import io.github.kongweiguang.ja.agent.domain.subrun.InitialContextSeed;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * Thread-safe in-memory session store keyed by complete tenant-scoped session identities.
 *
 * <p>All tree, attachment, approval, and run state for one session lives behind its
 * {@link SessionState} monitor so compound mutations are atomic without global locking.
 *
 * @author kongweiguang
 */
public final class InMemorySessionStore implements SessionStore {
    private final ConcurrentHashMap<SessionKey, SessionState> sessions = new ConcurrentHashMap<>();
    private final Object childAdmissionLock = new Object();

    /** Creates an empty store. */
    public InMemorySessionStore() {
    }

    /** Creates one version-zero tree or rejects a duplicate identity. */
    @Override
    public SessionSnapshot createSession(SessionKey key, String title, Map<String, String> metadata) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(metadata, "metadata");
        SessionState newState = SessionState.create(key, title, metadata);
        sessions.compute(key, (ignored, existing) -> {
            if (existing != null) {
                throw new SessionConflictException(key.sessionId(), 0L, existing.snapshot().version());
            }
            return newState;
        });
        return newState.snapshot();
    }

    /** Returns an immutable header snapshot when the full identity exists. */
    @Override
    public Optional<SessionSnapshot> findSession(SessionKey key) {
        Objects.requireNonNull(key, "key");
        return Optional.ofNullable(sessions.get(key)).map(SessionState::snapshot);
    }

    /** Lists a bounded partition page ordered by most recently updated session. */
    @Override
    public List<SessionSnapshot> listSessions(String tenantId, String userId, int limit, int offset) {
        if (limit < 0 || offset < 0) {
            throw JaException.invalidArgument("limit and offset cannot be negative");
        }
        String normalizedTenant = normalize(tenantId, SessionKey.DEFAULT_TENANT);
        String normalizedUser = normalize(userId, SessionKey.DEFAULT_USER);
        return sessions.values().stream()
                .map(SessionState::snapshot)
                .filter(snapshot -> snapshot.key().tenantId().equals(normalizedTenant))
                .filter(snapshot -> snapshot.key().userId().equals(normalizedUser))
                .sorted(Comparator.comparing(SessionSnapshot::updatedAt)
                        .reversed()
                        .thenComparing(SessionSnapshot::sessionId))
                .skip(offset)
                .limit(limit)
                .toList();
    }

    /** Lists all sessions across every partition with bounded pagination for partition discovery. */
    @Override
    public List<SessionSnapshot> listAllSessions(int limit, int offset) {
        if (limit < 0 || offset < 0) {
            throw JaException.invalidArgument("limit and offset cannot be negative");
        }
        if (limit == 0) {
            return List.of();
        }
        return sessions.values().stream()
                .map(SessionState::snapshot)
                .sorted(Comparator.comparing(SessionSnapshot::updatedAt)
                        .reversed()
                        .thenComparing(snapshot -> snapshot.key().tenantId())
                        .thenComparing(snapshot -> snapshot.key().userId())
                        .thenComparing(SessionSnapshot::sessionId))
                .skip(offset)
                .limit(limit)
                .toList();
    }

    /**
     * Atomically counts durable children and publishes the prepared aggregate under a private lock,
     * avoiding external monitor access to the concurrent map itself.
     */
    @Override
    public Optional<OperationAppendResult> admitChildRun(ChildRunAdmission admission) {
        Objects.requireNonNull(admission, "admission");
        synchronized (childAdmissionLock) {
            int active = countActiveChildren(admission.parentKey(), admission.parentRunId());
            if (active >= admission.maxConcurrentChildren()) {
                return Optional.empty();
            }
            SessionKey childKey = admission.childKey();
            SessionState state = SessionState.fromChildAdmission(admission);
            SessionState existing = sessions.putIfAbsent(childKey, state);
            if (existing != null) {
                throw new SessionConflictException(
                        childKey.sessionId(), 0L, existing.snapshot().version());
            }
            return Optional.of(new OperationAppendResult(
                    state.snapshot(),
                    admission.initialRun().runId(),
                    false,
                    admission.initialRun().executionOwnership()));
        }
    }

    /** Counts only the durable states which consume child admission capacity. */
    private int countActiveChildren(SessionKey parentKey, String parentRunId) {
        int count = 0;
        for (SessionState state : sessions.values()) {
            SessionSnapshot snapshot = state.snapshot();
            if (!snapshot.key().tenantId().equals(parentKey.tenantId())
                    || !snapshot.key().userId().equals(parentKey.userId())) {
                continue;
            }
            for (StoredRun run : state.runs()) {
                if (parentKey.sessionId().equals(run.parentSessionId())
                        && parentRunId.equals(run.parentRunId())
                        && ChildRunAdmission.isAdmissionActive(run.state())) {
                    count++;
                }
            }
        }
        return count;
    }

    /** Deletes all in-memory state for exactly one identity while rejecting busy sessions. */
    @Override
    public void deleteSession(SessionKey key) {
        Objects.requireNonNull(key, "key");
        sessions.compute(key, (ignored, state) -> {
            if (state == null) {
                return null;
            }
            if (state.hasOpenBatch()) {
                throw JaException.approvalConflict(
                        "Cannot delete session '" + key.sessionId() + "' with an open approval batch");
            }
            return null;
        });
    }

    /** Appends one atomic batch after version and tip comparison. */
    @Override
    public SessionSnapshot appendEntries(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            List<SessionEntry> entries) {
        return mutate(key, state -> state.appendEntries(expectedVersion, expectedTipEntryId, entries));
    }

    /** Appends entries with durable active-run ownership fencing. */
    @Override
    public SessionSnapshot appendEntriesOwned(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            List<SessionEntry> entries,
            String expectedRunId,
            String ownerId) {
        return mutate(
                key,
                state -> state.appendEntriesOwned(
                        expectedVersion, expectedTipEntryId, entries, expectedRunId, ownerId));
    }

    /** Appends entries under the exact owner-and-generation fence. */
    @Override
    public SessionSnapshot appendEntriesOwned(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            List<SessionEntry> entries,
            String expectedRunId,
            RunOwnership ownership) {
        return mutate(
                key,
                state -> state.appendEntriesOwned(
                        expectedVersion, expectedTipEntryId, entries, expectedRunId, ownership));
    }

    /** Appends entries and records an operation key atomically under the session state lock. */
    @Override
    public OperationAppendResult appendEntriesWithOperation(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            List<SessionEntry> entries,
            String operationKey,
            String proposedRunId) {
        return mutate(
                key,
                state -> state.appendEntriesWithOperation(
                        expectedVersion, expectedTipEntryId, entries, operationKey, proposedRunId));
    }

    /** Switches only the active tip pointer. */
    @Override
    public SessionSnapshot switchTip(SessionKey key, long expectedVersion, String targetEntryId) {
        return mutate(key, state -> state.switchTip(expectedVersion, targetEntryId));
    }

    /** Updates title and metadata with optimistic locking. */
    @Override
    public SessionSnapshot updateMetadata(
            SessionKey key, long expectedVersion, String title, Map<String, String> metadata) {
        return mutate(key, state -> state.updateMetadata(expectedVersion, title, metadata));
    }

    /** Returns every entry, including inactive branches. */
    @Override
    public List<SessionEntry> loadEntries(SessionKey key) {
        return requireState(key).entries();
    }

    /** Finds an idempotency-key binding within the target session identity. */
    @Override
    public Optional<String> findRunIdByOperationKey(SessionKey key, String operationKey) {
        return requireState(key).findRunId(operationKey);
    }

    /** Records an idempotency-key binding without replacing an existing different run. */
    @Override
    public void recordRunOperation(SessionKey key, String operationKey, String runId) {
        mutate(key, state -> {
            state.recordRunOperation(operationKey, runId);
            return null;
        });
    }

    /** Records an internal completion marker through the validated internal store path. */
    @Override
    public void recordCompletedOperation(SessionKey key, String operationKey, String runId) {
        mutate(key, state -> {
            state.recordCompletedOperation(operationKey, runId);
            return null;
        });
    }

    /** Atomically appends entries and attachments with compare-and-set validation. */
    @Override
    public SessionSnapshot appendBatch(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch batch) {
        return mutate(key, state -> state.appendBatch(expectedVersion, expectedTipEntryId, batch));
    }

    /** Appends an attachment batch with durable active-run ownership fencing. */
    @Override
    public SessionSnapshot appendBatchOwned(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch batch,
            String expectedRunId,
            String ownerId) {
        return mutate(
                key,
                state -> state.appendBatchOwned(
                        expectedVersion, expectedTipEntryId, batch, expectedRunId, ownerId));
    }

    /** Appends an attachment batch under the exact owner-and-generation fence. */
    @Override
    public SessionSnapshot appendBatchOwned(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch batch,
            String expectedRunId,
            RunOwnership ownership) {
        return mutate(
                key,
                state -> state.appendBatchOwned(
                        expectedVersion, expectedTipEntryId, batch, expectedRunId, ownership));
    }

    /** Atomically appends an entry batch, stores attachments, and binds an operation key. */
    @Override
    public OperationAppendResult appendBatchWithOperation(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch batch,
            String operationKey,
            String proposedRunId) {
        return mutate(
                key,
                state -> state.appendBatchWithOperation(
                        expectedVersion, expectedTipEntryId, batch, operationKey, proposedRunId));
    }

    /** Finds one stored attachment by full tenant-scoped session and attachment identity. */
    @Override
    public Optional<StoredAttachment> findAttachment(SessionKey key, String attachmentId) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(attachmentId, "attachmentId");
        SessionState state = sessions.get(key);
        return state == null ? Optional.empty() : state.findAttachment(attachmentId);
    }

    /** Finds one durable run record by full tenant-scoped session and run identity. */
    @Override
    public Optional<StoredRun> findRun(SessionKey key, String runId) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(runId, "runId");
        SessionState state = sessions.get(key);
        return state == null ? Optional.empty() : state.findRun(runId);
    }

    /** Lists all durable runs owned by one session, ordered by creation time then run identity. */
    @Override
    public List<StoredRun> listRuns(SessionKey key) {
        Objects.requireNonNull(key, "key");
        SessionState state = sessions.get(key);
        if (state == null) {
            return List.of();
        }
        return state.runs().stream()
                .sorted(Comparator.comparing(StoredRun::createdAt).thenComparing(StoredRun::runId))
                .toList();
    }

    /** Lists child runs ordered by creation time then run identity. */
    @Override
    public List<StoredRun> findChildRuns(SessionKey parentKey, String parentRunId) {
        Objects.requireNonNull(parentKey, "parentKey");
        Objects.requireNonNull(parentRunId, "parentRunId");
        List<StoredRun> matches = new ArrayList<>();
        for (SessionState state : sessions.values()) {
            SessionSnapshot snapshot = state.snapshot();
            if (!snapshot.key().tenantId().equals(parentKey.tenantId())
                    || !snapshot.key().userId().equals(parentKey.userId())) {
                continue;
            }
            for (StoredRun run : state.runs()) {
                if (parentKey.sessionId().equals(run.parentSessionId())
                        && parentRunId.equals(run.parentRunId())) {
                    matches.add(run);
                }
            }
        }
        return matches.stream()
                .sorted(Comparator.comparing(StoredRun::createdAt).thenComparing(StoredRun::runId))
                .toList();
    }

    /** Atomically starts a run with initial entries, attachments, binding, and record. */
    @Override
    public OperationAppendResult startRun(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch initialBatch,
            StoredRun run,
            String operationKey) {
        return mutate(
                key,
                state -> state.startRun(
                        expectedVersion, expectedTipEntryId, initialBatch, run, operationKey));
    }

    /** Starts a run bound to one runtime execution owner identity. */
    @Override
    public OperationAppendResult startRunOwned(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch initialBatch,
            StoredRun run,
            String operationKey,
            String ownerId) {
        return mutate(
                key,
                state -> state.startRun(
                        expectedVersion,
                        expectedTipEntryId,
                        initialBatch,
                        run,
                        operationKey,
                        ownerId));
    }

    /** Starts a run with an explicit absolute ownership lease deadline. */
    @Override
    public OperationAppendResult startRunOwned(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch initialBatch,
            StoredRun run,
            String operationKey,
            String ownerId,
            Instant leaseExpiresAt) {
        return mutate(
                key,
                state -> state.startRun(
                        expectedVersion,
                        expectedTipEntryId,
                        initialBatch,
                        run,
                        operationKey,
                        ownerId,
                        leaseExpiresAt));
    }

    /** Atomically finishes a run with final entries, attachments, terminal record, and marker. */
    @Override
    public SessionSnapshot finishRun(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch finalBatch,
            StoredRun terminalRun,
            String operationKey) {
        return mutate(
                key,
                state -> state.finishRun(
                        expectedVersion, expectedTipEntryId, finalBatch, terminalRun, operationKey));
    }

    /** Claims durable execution ownership for a recoverable nonterminal run. */
    @Override
    public boolean claimRunExecutionOwner(SessionKey key, String runId, String ownerId) {
        return mutate(key, state -> state.claimRunExecutionOwner(runId, ownerId));
    }

    /** Claims the next execution generation with an explicit lease deadline. */
    @Override
    public boolean claimRunExecutionOwner(
            SessionKey key,
            String runId,
            String ownerId,
            Instant now,
            Instant leaseExpiresAt) {
        return mutate(
                key,
                state -> state.claimRunExecutionOwnership(runId, ownerId, now, leaseExpiresAt)
                        .isPresent());
    }

    /** Atomically claims a durable post-tool checkpoint and its next execution generation. */
    @Override
    public boolean claimPostToolRecovery(
            SessionKey key, String runId, String ownerId, Instant now) {
        return claimPostToolRecovery(
                key, runId, ownerId, now, now.plus(RunOwnership.DEFAULT_LEASE));
    }

    /** Atomically claims post-tool recovery with an explicit absolute lease deadline. */
    @Override
    public boolean claimPostToolRecovery(
            SessionKey key,
            String runId,
            String ownerId,
            Instant now,
            Instant leaseExpiresAt) {
        return mutate(
                key,
                state -> state.claimPostToolRecovery(runId, ownerId, now, leaseExpiresAt)
                        .isPresent());
    }

    /** Renews a non-terminal RUNNING run's execution lease under the owner-and-generation fence. */
    @Override
    public boolean renewRunExecutionLease(
            SessionKey key,
            String runId,
            String ownerId,
            long generation,
            Instant newLeaseExpiresAt) {
        return mutate(
                key,
                state -> state.renewRunExecutionLease(
                        runId, ownerId, generation, newLeaseExpiresAt));
    }

    /** Finishes a run while fencing terminal publication to its durable owner. */
    @Override
    public SessionSnapshot finishRunOwned(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch finalBatch,
            StoredRun terminalRun,
            String operationKey,
            String ownerId) {
        return mutate(
                key,
                state -> state.finishRun(
                        expectedVersion,
                        expectedTipEntryId,
                        finalBatch,
                        terminalRun,
                        operationKey,
                        ownerId));
    }

    /** Finishes a run under the exact owner-and-generation fence. */
    @Override
    public SessionSnapshot finishRunOwned(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch finalBatch,
            StoredRun terminalRun,
            String operationKey,
            RunOwnership ownership) {
        return mutate(
                key,
                state -> state.finishRun(
                        expectedVersion,
                        expectedTipEntryId,
                        finalBatch,
                        terminalRun,
                        operationKey,
                        ownership));
    }

    /** Atomically creates a seeded child session with frozen messages, source record, and attachments. */
    @Override
    public SessionSnapshot createSeededSession(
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
        SessionState existingBeforeCreate = sessions.get(childKey);
        if (existingBeforeCreate != null) {
            throw new SessionConflictException(
                    childKey.sessionId(), 0L, existingBeforeCreate.snapshot().version());
        }
        SessionState.SeededState seeded = SessionState.seeded(
                childKey, title, metadata, seed, attachments);
        SessionState newState = seeded.state();
        sessions.compute(childKey, (ignored, existing) -> {
            if (existing != null) {
                throw new SessionConflictException(
                        childKey.sessionId(), 0L, existing.snapshot().version());
            }
            return newState;
        });
        return newState.snapshot();
    }

    /** Finds the current non-terminal approval batch for one session. */
    @Override
    public Optional<StoredApprovalBatch> findOpenBatch(SessionKey key) {
        Objects.requireNonNull(key, "key");
        SessionState state = sessions.get(key);
        return state == null ? Optional.empty() : state.findOpenBatch();
    }

    /** Finds one approval batch in any state by full session and batch identities. */
    @Override
    public Optional<StoredApprovalBatch> findBatch(SessionKey key, String batchId) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(batchId, "batchId");
        SessionState state = sessions.get(key);
        return state == null ? Optional.empty() : state.findBatch(batchId);
    }

    /** Atomically appends the assistant entry and freezes the suspended tool batch. */
    @Override
    public SessionSnapshot suspendBatch(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            SessionEntry assistantEntry,
            SuspendedToolBatch batch) {
        return mutate(
                key,
                state -> state.suspendBatch(
                        expectedVersion, expectedTipEntryId, assistantEntry, batch));
    }

    /** Suspends a batch while fencing its owning run. */
    @Override
    public SessionSnapshot suspendBatchOwned(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            SessionEntry assistantEntry,
            SuspendedToolBatch batch,
            String ownerId) {
        return mutate(
                key,
                state -> state.suspendBatch(
                        expectedVersion, expectedTipEntryId, assistantEntry, batch, ownerId));
    }

    /** Suspends a batch under the exact owner-and-generation fence. */
    @Override
    public SessionSnapshot suspendBatchOwned(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            SessionEntry assistantEntry,
            SuspendedToolBatch batch,
            RunOwnership ownership) {
        return mutate(
                key,
                state -> state.suspendBatch(
                        expectedVersion, expectedTipEntryId, assistantEntry, batch, ownership));
    }

    /** Records one approval decision atomically and advances the batch version on first write. */
    @Override
    public DecisionWriteResult recordDecision(
            SessionKey key, ApprovalSubmission submission, String decidedBy, Instant now) {
        return mutate(key, state -> state.recordDecision(submission, decidedBy, now));
    }

    /** Claims a ready batch for execution at most once. */
    @Override
    public Optional<ApprovalClaim> claimReadyBatch(
            SessionKey key,
            String batchId,
            long expectedBatchVersion,
            String claimId,
            Instant now) {
        return mutate(
                key,
                state -> state.claimReadyBatch(batchId, expectedBatchVersion, claimId, now));
    }

    /** Atomically appends tool results and closes the executing batch. */
    @Override
    public SessionSnapshot completeBatch(SessionKey key, ApprovalClaim claim, EntryBatch toolResultBatch) {
        return mutate(key, state -> state.completeBatch(claim, toolResultBatch));
    }

    /** Commits tool results, batch completion, and the post-tool checkpoint atomically. */
    @Override
    public SessionSnapshot completeBatch(
            SessionKey key,
            ApprovalClaim claim,
            EntryBatch toolResultBatch,
            io.github.kongweiguang.ja.agent.domain.approval.RunContinuation postToolContinuation) {
        return mutate(
                key,
                state -> state.completeBatch(claim, toolResultBatch, postToolContinuation));
    }

    /** Cancels a not-yet-executing batch and appends its cancellation entries. */
    @Override
    public SessionSnapshot cancelWaitingBatch(
            SessionKey key,
            String batchId,
            long expectedBatchVersion,
            List<SessionEntry> cancellationEntries,
            Instant now) {
        return mutate(
                key,
                state -> state.cancelWaitingBatch(
                        batchId, expectedBatchVersion, cancellationEntries, now));
    }

    /** Marks an executing batch outcome unknown while retaining its claim identity. */
    @Override
    public void markBatchOutcomeUnknown(
            SessionKey key, String batchId, String claimId, Instant now) {
        mutate(key, state -> {
            state.markBatchOutcomeUnknown(batchId, claimId, now);
            return null;
        });
    }

    /** Atomically transitions a still-expired executing claim to OUTCOME_UNKNOWN. */
    @Override
    public boolean markExpiredBatchOutcomeUnknown(
            SessionKey key,
            String batchId,
            String claimId,
            long expectedGeneration,
            Instant now) {
        return mutate(
                key,
                state -> state.markExpiredBatchOutcomeUnknown(
                        batchId, claimId, expectedGeneration, now));
    }

    /** Renews the executing batch lease under the session state monitor. */
    @Override
    public void renewBatchClaimLease(
            SessionKey key, String batchId, String claimId, Instant newLeaseExpiresAt) {
        mutate(key, state -> {
            state.renewBatchClaimLease(batchId, claimId, newLeaseExpiresAt);
            return null;
        });
    }

    /** Returns the renewable executing lease deadline for the batch when present. */
    @Override
    public Optional<Instant> findBatchClaimLeaseExpiresAt(SessionKey key, String batchId) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(batchId, "batchId");
        SessionState state = sessions.get(key);
        return state == null ? Optional.empty() : state.findBatchClaimLeaseExpiresAt(batchId);
    }

    /** Scans only the requested tenant/user partition for due pending approvals. */
    @Override
    public List<ExpiredApprovalRef> findExpiredApprovals(
            String tenantId, String userId, Instant now, int limit) {
        if (limit < 0) {
            throw JaException.invalidArgument("limit cannot be negative");
        }
        Objects.requireNonNull(now, "now");
        if (limit == 0) {
            return List.of();
        }
        String normalizedTenant = normalize(tenantId, SessionKey.DEFAULT_TENANT);
        String normalizedUser = normalize(userId, SessionKey.DEFAULT_USER);
        List<DueApproval> due = new ArrayList<>();
        for (SessionState state : sessions.values()) {
            SessionSnapshot snapshot = state.snapshot();
            if (!snapshot.key().tenantId().equals(normalizedTenant)
                    || !snapshot.key().userId().equals(normalizedUser)) {
                continue;
            }
            state.findOpenBatch().ifPresent(batch -> {
                if (batch.state() != ApprovalBatchStatus.WAITING) {
                    return;
                }
                for (ApprovalView view : batch.approvals()) {
                    if (view.status() == ApprovalStatus.PENDING
                            && !now.isBefore(view.request().expiresAt())) {
                        due.add(new DueApproval(
                                view.request().expiresAt(),
                                new ExpiredApprovalRef(
                                        snapshot.key(),
                                        batch.batch().batchId(),
                                        view.request().approvalId())));
                    }
                }
            });
        }
        return due.stream()
                .sorted(DueApproval.ORDER)
                .limit(limit)
                .map(DueApproval::reference)
                .toList();
    }

    /** Returns the required state or translates absence into the domain exception. */
    private SessionState requireState(SessionKey key) {
        Objects.requireNonNull(key, "key");
        SessionState state = sessions.get(key);
        if (state == null) {
            throw new SessionNotFoundException(key.sessionId());
        }
        return state;
    }

    /**
     * Serializes one mutating lifecycle operation with deletion for the exact key under the map's
     * per-key compute lock so no caller can ever mutate a detached removed state instance.
     */
    private <T> T mutate(SessionKey key, Function<SessionState, T> action) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(action, "action");
        AtomicReference<T> result = new AtomicReference<>();
        sessions.compute(key, (ignored, state) -> {
            if (state == null) {
                throw new SessionNotFoundException(key.sessionId());
            }
            result.set(action.apply(state));
            return state;
        });
        return result.get();
    }

    /** Normalizes a nullable partition value consistently with {@link SessionKey}. */
    private static String normalize(String value, String defaultValue) {
        return value == null || value.isBlank() ? defaultValue : value;
    }

    /** Intermediate due-approval record carrying the fixed expiry used for deterministic ordering. */
    private record DueApproval(Instant expiresAt, ExpiredApprovalRef reference) {
        private static final Comparator<DueApproval> ORDER = Comparator.comparing(DueApproval::expiresAt)
                .thenComparing(item -> item.reference().sessionKey().tenantId())
                .thenComparing(item -> item.reference().sessionKey().userId())
                .thenComparing(item -> item.reference().sessionKey().sessionId())
                .thenComparing(item -> item.reference().batchId())
                .thenComparing(item -> item.reference().approvalId());
    }
}
