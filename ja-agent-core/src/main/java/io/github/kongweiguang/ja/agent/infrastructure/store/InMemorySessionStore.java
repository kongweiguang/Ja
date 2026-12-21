/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.infrastructure.store;

import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalSubmission;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalView;
import io.github.kongweiguang.ja.agent.domain.approval.SuspendedToolBatch;
import io.github.kongweiguang.ja.agent.domain.session.ApprovalClaim;
import io.github.kongweiguang.ja.agent.domain.session.DecisionWriteResult;
import io.github.kongweiguang.ja.agent.domain.session.EntryBatch;
import io.github.kongweiguang.ja.agent.domain.session.ExpiredApprovalRef;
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

    /** Creates an empty store. */
    public InMemorySessionStore() {
    }

    /** Creates one version-zero tree or rejects a duplicate identity. */
    @Override
    public SessionSnapshot createSession(SessionKey key, String title, Map<String, String> metadata) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(metadata, "metadata");
        SessionState newState = SessionState.create(key, title, metadata);
        SessionState existing = sessions.putIfAbsent(key, newState);
        if (existing != null) {
            throw new SessionConflictException(key.sessionId(), 0L, existing.snapshot().version());
        }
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

    /** Deletes all in-memory state for exactly one identity while rejecting busy sessions. */
    @Override
    public void deleteSession(SessionKey key) {
        Objects.requireNonNull(key, "key");
        SessionState state = sessions.get(key);
        if (state == null) {
            return;
        }
        synchronized (state) {
            if (state.hasOpenBatch()) {
                throw JaException.approvalConflict(
                        "Cannot delete session '" + key.sessionId() + "' with an open approval batch");
            }
            sessions.remove(key, state);
        }
    }

    /** Appends one atomic batch after version and tip comparison. */
    @Override
    public SessionSnapshot appendEntries(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            List<SessionEntry> entries) {
        return requireState(key).appendEntries(expectedVersion, expectedTipEntryId, entries);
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
        return requireState(key).appendEntriesWithOperation(
                expectedVersion, expectedTipEntryId, entries, operationKey, proposedRunId);
    }

    /** Switches only the active tip pointer. */
    @Override
    public SessionSnapshot switchTip(SessionKey key, long expectedVersion, String targetEntryId) {
        return requireState(key).switchTip(expectedVersion, targetEntryId);
    }

    /** Updates title and metadata with optimistic locking. */
    @Override
    public SessionSnapshot updateMetadata(
            SessionKey key, long expectedVersion, String title, Map<String, String> metadata) {
        return requireState(key).updateMetadata(expectedVersion, title, metadata);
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
        requireState(key).recordRunOperation(operationKey, runId);
    }

    /** Records an internal completion marker through the validated internal store path. */
    @Override
    public void recordCompletedOperation(SessionKey key, String operationKey, String runId) {
        requireState(key).recordCompletedOperation(operationKey, runId);
    }

    /** Atomically appends entries and attachments with compare-and-set validation. */
    @Override
    public SessionSnapshot appendBatch(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch batch) {
        return requireState(key).appendBatch(expectedVersion, expectedTipEntryId, batch);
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
        return requireState(key).appendBatchWithOperation(
                expectedVersion, expectedTipEntryId, batch, operationKey, proposedRunId);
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
        return requireState(key).startRun(
                expectedVersion, expectedTipEntryId, initialBatch, run, operationKey);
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
        return requireState(key).finishRun(
                expectedVersion, expectedTipEntryId, finalBatch, terminalRun, operationKey);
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
        SessionState newState = SessionState.seeded(childKey, title, metadata, seed, attachments);
        SessionState existing = sessions.putIfAbsent(childKey, newState);
        if (existing != null) {
            throw new SessionConflictException(childKey.sessionId(), 0L, existing.snapshot().version());
        }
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
        return requireState(key).suspendBatch(
                expectedVersion, expectedTipEntryId, assistantEntry, batch);
    }

    /** Records one approval decision atomically and advances the batch version on first write. */
    @Override
    public DecisionWriteResult recordDecision(
            SessionKey key, ApprovalSubmission submission, String decidedBy, Instant now) {
        return requireState(key).recordDecision(submission, decidedBy, now);
    }

    /** Claims a ready batch for execution at most once. */
    @Override
    public Optional<ApprovalClaim> claimReadyBatch(
            SessionKey key,
            String batchId,
            long expectedBatchVersion,
            String claimId,
            Instant now) {
        return requireState(key).claimReadyBatch(batchId, expectedBatchVersion, claimId, now);
    }

    /** Atomically appends tool results and closes the executing batch. */
    @Override
    public SessionSnapshot completeBatch(SessionKey key, ApprovalClaim claim, EntryBatch toolResultBatch) {
        return requireState(key).completeBatch(claim, toolResultBatch);
    }

    /** Cancels a not-yet-executing batch and appends its cancellation entries. */
    @Override
    public SessionSnapshot cancelWaitingBatch(
            SessionKey key,
            String batchId,
            long expectedBatchVersion,
            List<SessionEntry> cancellationEntries,
            Instant now) {
        return requireState(key).cancelWaitingBatch(
                batchId, expectedBatchVersion, cancellationEntries, now);
    }

    /** Marks an executing batch outcome unknown while retaining its claim identity. */
    @Override
    public void markBatchOutcomeUnknown(
            SessionKey key, String batchId, String claimId, Instant now) {
        requireState(key).markBatchOutcomeUnknown(batchId, claimId, now);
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
