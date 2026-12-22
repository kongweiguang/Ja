/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.testkit;

import io.github.kongweiguang.ja.agent.execution.RunCheckpoint;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntent;
import io.github.kongweiguang.ja.agent.run.ExecutionFence;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.store.AgentStore;
import io.github.kongweiguang.ja.agent.store.CancelRequest;
import io.github.kongweiguang.ja.agent.store.CancelResult;
import io.github.kongweiguang.ja.agent.store.DueSuspensionCursor;
import io.github.kongweiguang.ja.agent.store.RecoveryCursor;
import io.github.kongweiguang.ja.agent.store.RenewResult;
import io.github.kongweiguang.ja.agent.store.RetentionBatchResult;
import io.github.kongweiguang.ja.agent.store.RunStatus;
import io.github.kongweiguang.ja.agent.store.command.ChildRunAdmission;
import io.github.kongweiguang.ja.agent.store.command.CommitResult;
import io.github.kongweiguang.ja.agent.store.JournalEvent;
import io.github.kongweiguang.ja.agent.store.command.RunCommit;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.session.SessionReadView;
import io.github.kongweiguang.ja.agent.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.session.SessionTree;
import io.github.kongweiguang.ja.agent.store.command.StartRunCommand;
import io.github.kongweiguang.ja.agent.session.attachment.StoredAttachment;
import io.github.kongweiguang.ja.agent.store.StoredOperation;
import io.github.kongweiguang.ja.agent.store.StoredRun;
import io.github.kongweiguang.ja.agent.store.command.SuspensionSubmitResult;
import io.github.kongweiguang.ja.agent.subrun.InitialContextSeed;
import io.github.kongweiguang.ja.agent.suspension.DueSuspension;
import io.github.kongweiguang.ja.agent.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.agent.suspension.SuspensionSubmission;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Delegating {@link AgentStore} wrapper enabling deterministic fault injection around commit and
 * active-path read boundaries.
 *
 * <p>Tests use before-commit faults to simulate pre-persistence failures, after-commit faults to
 * simulate crashes where state persisted before the caller observed acknowledgement (driving
 * {@code OUTCOME_UNKNOWN} recovery), and {@code readActive} faults to verify compaction lock
 * release (P0-1) without modifying production store adapters.
 *
 * @author kongweiguang
 */
public final class FaultInjectingStore implements AgentStore {
    private final AgentStore delegate;
    private final CopyOnWriteArrayList<FaultRule<StartRunCommand>> beforeStartFaults =
            new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<FaultRule<StartRunCommand>> afterStartFaults =
            new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<FaultRule<RunCommit>> beforeCommitFaults =
            new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<FaultRule<RunCommit>> afterCommitFaults =
            new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<FaultRule<SessionKey>> readActiveFaults =
            new CopyOnWriteArrayList<>();

    /** Wraps {@code delegate} with initially empty fault rules. */
    public FaultInjectingStore(AgentStore delegate) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
    }

    /** Returns the underlying wrapped {@link AgentStore}. */
    public AgentStore delegate() {
        return delegate;
    }

    /** Registers a fault thrown before {@link #start(StartRunCommand)} delegates when {@code predicate} matches. */
    public FaultInjectingStore failBeforeStart(
            Predicate<StartRunCommand> predicate, Supplier<RuntimeException> exceptionSupplier) {
        beforeStartFaults.add(new FaultRule<>(predicate, exceptionSupplier, false));
        return this;
    }

    /** Registers a one-shot fault thrown before the first matching {@link #start(StartRunCommand)}. */
    public FaultInjectingStore failOnceBeforeStart(
            Predicate<StartRunCommand> predicate, Supplier<RuntimeException> exceptionSupplier) {
        beforeStartFaults.add(new FaultRule<>(predicate, exceptionSupplier, true));
        return this;
    }

    /**
     * Registers a fault thrown after {@link #start(StartRunCommand)} has already persisted inside
     * the delegate, simulating an ambiguous commit outcome ({@code RUN_ADMISSION_OUTCOME_UNKNOWN}).
     */
    public FaultInjectingStore failAfterStart(
            Predicate<StartRunCommand> predicate, Supplier<RuntimeException> exceptionSupplier) {
        afterStartFaults.add(new FaultRule<>(predicate, exceptionSupplier, false));
        return this;
    }

    /**
     * Registers a one-shot fault thrown after the first matching {@link #start(StartRunCommand)}
     * persists, allowing Gate A06 tests to verify {@code RUN_ADMISSION_OUTCOME_UNKNOWN}.
     */
    public FaultInjectingStore failOnceAfterStart(
            Predicate<StartRunCommand> predicate, Supplier<RuntimeException> exceptionSupplier) {
        afterStartFaults.add(new FaultRule<>(predicate, exceptionSupplier, true));
        return this;
    }

    /** Registers a fault thrown before {@link #commit(RunCommit)} delegates when {@code predicate} matches. */
    public FaultInjectingStore failBeforeCommit(
            Predicate<RunCommit> predicate, Supplier<RuntimeException> exceptionSupplier) {
        beforeCommitFaults.add(new FaultRule<>(predicate, exceptionSupplier, false));
        return this;
    }

    /** Registers a one-shot fault thrown before the first matching {@link #commit(RunCommit)}. */
    public FaultInjectingStore failOnceBeforeCommit(
            Predicate<RunCommit> predicate, Supplier<RuntimeException> exceptionSupplier) {
        beforeCommitFaults.add(new FaultRule<>(predicate, exceptionSupplier, true));
        return this;
    }

    /**
     * Registers a fault thrown after {@link #commit(RunCommit)} has already persisted inside the
     * delegate, simulating a crash between commit and acknowledgement.
     */
    public FaultInjectingStore failAfterCommit(
            Predicate<RunCommit> predicate, Supplier<RuntimeException> exceptionSupplier) {
        afterCommitFaults.add(new FaultRule<>(predicate, exceptionSupplier, false));
        return this;
    }

    /** Registers a one-shot fault thrown after the first matching {@link #commit(RunCommit)} persists. */
    public FaultInjectingStore failOnceAfterCommit(
            Predicate<RunCommit> predicate, Supplier<RuntimeException> exceptionSupplier) {
        afterCommitFaults.add(new FaultRule<>(predicate, exceptionSupplier, true));
        return this;
    }

    /** Registers a fault thrown before every {@link #readActive(SessionKey)} call. */
    public FaultInjectingStore failOnReadActive(Supplier<RuntimeException> exceptionSupplier) {
        return failOnReadActive(ignored -> true, exceptionSupplier);
    }

    /** Registers a fault thrown before {@link #readActive(SessionKey)} when {@code predicate} matches. */
    public FaultInjectingStore failOnReadActive(
            Predicate<SessionKey> predicate, Supplier<RuntimeException> exceptionSupplier) {
        readActiveFaults.add(new FaultRule<>(predicate, exceptionSupplier, false));
        return this;
    }

    /** Registers a one-shot fault thrown before the first matching {@link #readActive(SessionKey)}. */
    public FaultInjectingStore failOnceOnReadActive(Supplier<RuntimeException> exceptionSupplier) {
        readActiveFaults.add(new FaultRule<>(ignored -> true, exceptionSupplier, true));
        return this;
    }

    /** Removes all registered start, commit, and readActive fault rules. */
    public void clearFaults() {
        beforeStartFaults.clear();
        afterStartFaults.clear();
        beforeCommitFaults.clear();
        afterCommitFaults.clear();
        readActiveFaults.clear();
    }

    /** Delegates session creation. */
    @Override
    public SessionSnapshot create(SessionKey key, String title, Map<String, String> metadata) {
        return delegate.create(key, title, metadata);
    }

    /** Delegates session header lookup. */
    @Override
    public Optional<SessionSnapshot> find(SessionKey key) {
        return delegate.find(key);
    }

    /** Checks injected {@code readActive} faults before delegating. */
    @Override
    public SessionReadView readActive(SessionKey key) {
        triggerFault(readActiveFaults, key);
        return delegate.readActive(key);
    }

    /** Delegates full session tree reads. */
    @Override
    public SessionTree readTree(SessionKey key) {
        return delegate.readTree(key);
    }

    /** Delegates session branching. */
    @Override
    public SessionSnapshot branch(SessionKey key, long expectedVersion, String targetEntryId) {
        return delegate.branch(key, expectedVersion, targetEntryId);
    }

    /** Delegates session metadata updates. */
    @Override
    public SessionSnapshot updateMetadata(
            SessionKey key, long expectedVersion, String title, Map<String, String> metadata) {
        return delegate.updateMetadata(key, expectedVersion, title, metadata);
    }

    /** Delegates attachment lookup. */
    @Override
    public Optional<StoredAttachment> findAttachment(SessionKey key, String attachmentId) {
        return delegate.findAttachment(key, attachmentId);
    }

    /** Delegates idle session deletion. */
    @Override
    public void delete(SessionKey key) {
        delegate.delete(key);
    }

    /** Delegates atomic seeded session creation. */
    @Override
    public SessionSnapshot createSeededSession(
            SessionKey childKey,
            String title,
            Map<String, String> metadata,
            InitialContextSeed seed,
            List<StoredAttachment> attachments) {
        return delegate.createSeededSession(childKey, title, metadata, seed, attachments);
    }

    /** Fires matching before-start faults, starts through delegate, then fires after-start faults. */
    @Override
    public CommitResult start(StartRunCommand command) {
        triggerFault(beforeStartFaults, command);
        CommitResult result = delegate.start(command);
        triggerFault(afterStartFaults, command);
        return result;
    }

    /** Delegates execution lease claiming. */
    @Override
    public Optional<ExecutionFence> claim(
            RunKey runKey, String ownerId, Instant now, Instant leaseUntil) {
        return delegate.claim(runKey, ownerId, now, leaseUntil);
    }

    /** Delegates execution lease renewal returning {@link RenewResult}. */
    @Override
    public RenewResult renew(RunKey runKey, ExecutionFence fence, Instant newLeaseUntil) {
        return delegate.renew(runKey, fence, newLeaseUntil);
    }

    /** Delegates monotonic durable run cancellation requests. */
    @Override
    public CancelResult requestCancel(CancelRequest request) {
        return delegate.requestCancel(request);
    }

    /** Delegates lightweight batch run-status lookups. */
    @Override
    public Map<RunKey, RunStatus> findRunStatuses(Collection<RunKey> keys) {
        return delegate.findRunStatuses(keys);
    }

    /** Fires matching before-commit faults, commits through delegate, then fires after-commit faults. */
    @Override
    public CommitResult commit(RunCommit commit) {
        triggerFault(beforeCommitFaults, commit);
        CommitResult result = delegate.commit(commit);
        triggerFault(afterCommitFaults, commit);
        return result;
    }

    /** Delegates run lookup. */
    @Override
    public Optional<StoredRun> findRun(RunKey runKey) {
        return delegate.findRun(runKey);
    }

    /** Delegates persisted operation lookup including resolution-prefixed keys. */
    @Override
    public Optional<StoredOperation> findOperation(SessionKey sessionKey, String operationKey) {
        return delegate.findOperation(sessionKey, operationKey);
    }

    /** Delegates session run listing. */
    @Override
    public List<StoredRun> listRuns(SessionKey sessionKey) {
        return delegate.listRuns(sessionKey);
    }

    /** Delegates child run lookup. */
    @Override
    public List<StoredRun> findChildren(RunKey parentRun) {
        return delegate.findChildren(parentRun);
    }

    /** Delegates checkpoint lookup. */
    @Override
    public Optional<RunCheckpoint> findCheckpoint(RunKey runKey) {
        return delegate.findCheckpoint(runKey);
    }

    /** Delegates batch tool-intent lookup. */
    @Override
    public List<ToolIntent> findIntents(RunKey runKey, String batchId) {
        return delegate.findIntents(runKey, batchId);
    }

    /** Delegates run-wide tool-intent lookup. */
    @Override
    public List<ToolIntent> findAllIntents(RunKey runKey) {
        return delegate.findAllIntents(runKey);
    }

    /** Delegates recoverable run scanning using composite keyset cursor pagination. */
    @Override
    public List<StoredRun> findRecoverable(Instant now, int limit, RecoveryCursor after) {
        return delegate.findRecoverable(now, limit, after);
    }

    /** Delegates atomic child run admission. */
    @Override
    public Optional<CommitResult> admitChildRun(ChildRunAdmission admission) {
        return delegate.admitChildRun(admission);
    }

    /** Delegates open suspension lookup. */
    @Override
    public Optional<SuspensionBatch> findOpen(RunKey runKey) {
        return delegate.findOpen(runKey);
    }

    /** Delegates suspension batch lookup by id. */
    @Override
    public Optional<SuspensionBatch> findBatch(RunKey runKey, String batchId) {
        return delegate.findBatch(runKey, batchId);
    }

    /** Delegates suspension submission. */
    @Override
    public SuspensionSubmitResult submit(
            RunKey runKey, String batchId, SuspensionSubmission submission, Instant now) {
        return delegate.submit(runKey, batchId, submission, now);
    }

    /** Delegates atomic cancellation of an open or ready suspension batch. */
    @Override
    public Optional<SuspensionBatch> cancelOpen(
            RunKey runKey, String actor, String reason, Instant now) {
        return delegate.cancelOpen(runKey, actor, reason, now);
    }

    /** Delegates overdue suspension scanning using composite keyset cursor pagination. */
    @Override
    public List<DueSuspension> findDue(Instant now, int limit, DueSuspensionCursor after) {
        return delegate.findDue(now, limit, after);
    }

    /** Delegates milestone journal cursor reads. */
    @Override
    public List<JournalEvent> readAfter(RunKey runKey, long afterCursor, int limit) {
        return delegate.readAfter(runKey, afterCursor, limit);
    }

    /** Delegates journal high-watermark lookup. */
    @Override
    public long highWatermark(RunKey runKey) {
        return delegate.highWatermark(runKey);
    }

    /** Delegates authoritative run snapshot lookup for reconnect reconciliation. */
    @Override
    public Optional<StoredRun> snapshot(RunKey runKey) {
        return delegate.snapshot(runKey);
    }

    /** Delegates partition-scoped session listing. */
    @Override
    public List<SessionSnapshot> listSessions(String tenantId, String userId, int limit, int offset) {
        return delegate.listSessions(tenantId, userId, limit, offset);
    }

    /** Delegates cross-partition session listing. */
    @Override
    public List<SessionSnapshot> listAllSessions(int limit, int offset) {
        return delegate.listAllSessions(limit, offset);
    }

    /** Delegates idle session archival. */
    @Override
    public SessionSnapshot archive(SessionKey key, Instant now) {
        return delegate.archive(key, now);
    }

    /** Delegates idle/archived session purge. */
    @Override
    public void purge(SessionKey key) {
        delegate.purge(key);
    }

    /** Delegates safe bounded retention cleanup of archived sessions before {@code cutoff}. */
    @Override
    public RetentionBatchResult purgeArchivedSessionsBefore(Instant cutoff, int batchSize) {
        return delegate.purgeArchivedSessionsBefore(cutoff, batchSize);
    }

    /** Evaluates matching fault rules in registration order and throws the first triggered fault. */
    private static <T> void triggerFault(CopyOnWriteArrayList<FaultRule<T>> rules, T target) {
        for (FaultRule<T> rule : rules) {
            if (rule.matchesAndConsume(target)) {
                RuntimeException error = Objects.requireNonNull(
                        rule.exceptionSupplier.get(), "fault exception supplier returned null");
                throw error;
            }
        }
    }

    /** Internal predicate-scoped fault trigger supporting optional one-shot semantics. */
    private static final class FaultRule<T> {
        private final Predicate<T> predicate;
        private final Supplier<RuntimeException> exceptionSupplier;
        private final boolean oneShot;
        private final AtomicBoolean consumed = new AtomicBoolean();

        private FaultRule(
                Predicate<T> predicate,
                Supplier<RuntimeException> exceptionSupplier,
                boolean oneShot) {
            this.predicate = Objects.requireNonNull(predicate, "predicate");
            this.exceptionSupplier = Objects.requireNonNull(exceptionSupplier, "exceptionSupplier");
            this.oneShot = oneShot;
        }

        private boolean matchesAndConsume(T target) {
            if (!predicate.test(target)) {
                return false;
            }
            if (!oneShot) {
                return true;
            }
            return consumed.compareAndSet(false, true);
        }
    }
}
