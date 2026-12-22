/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store;

import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.store.command.ChildRunAdmission;
import io.github.kongweiguang.ja.agent.store.command.CommitResult;
import io.github.kongweiguang.ja.agent.store.command.RunCommit;
import io.github.kongweiguang.ja.agent.store.command.StartRunCommand;

import io.github.kongweiguang.ja.agent.execution.RunCheckpoint;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntent;
import io.github.kongweiguang.ja.agent.run.ExecutionFence;
import io.github.kongweiguang.ja.agent.run.RunKey;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Durable execution, leasing, checkpoint, tool-intent, and child-admission storage port.
 *
 * <p>All runtime state transitions pass through {@link #commit(RunCommit)} so cross-table writes
 * share one transaction and consistent lock ordering.
 *
 * @author kongweiguang
 */
public interface RunExecutionStore {
    /** Atomically starts a new run or replays an already-bound idempotent operation. */
    CommitResult start(StartRunCommand command);

    /**
     * Attempts to claim execution ownership of a recoverable run with a new fencing generation.
     *
     * @return the newly granted {@link ExecutionFence}, or empty when fenced or unclaimable
     */
    Optional<ExecutionFence> claim(RunKey runKey, String ownerId, Instant now, Instant leaseUntil);

    /**
     * Renews an active execution lease only when {@code fence} matches the persisted owner and
     * generation.
     *
     * <p>When a durable {@link CancellationIntent} exists, the lease must still be extended and
     * reported as {@link LeaseStatus#CANCEL_REQUESTED} so the owning worker completes safe cleanup
     * without another node stealing execution ownership mid-flight.
     */
    RenewResult renew(RunKey runKey, ExecutionFence fence, Instant newLeaseUntil);

    /**
     * Durably records a cancellation intent for {@code request.runKey()} without stealing another
     * owner's live lease or bumping {@code run_revision} against in-flight execution commits.
     */
    CancelResult requestCancel(CancelRequest request);

    /**
     * Batch-loads lightweight {@link RunStatus} projections omitting frozen profile snapshots and
     * terminal payloads for cross-node reconciliation.
     */
    Map<RunKey, RunStatus> findRunStatuses(Collection<RunKey> keys);

    /** Executes one atomic {@link RunCommit} transaction under {@code fence}. */
    CommitResult commit(RunCommit commit);

    /** Finds one durable run record by full tenant-scoped run identity. */
    Optional<StoredRun> findRun(RunKey runKey);

    /**
     * Looks up a persisted idempotent start-operation binding inside {@code sessionKey} so callers
     * can replay in-flight retries without acquiring the session's exclusive execution permit.
     */
    default Optional<StoredOperation> findOperation(SessionKey sessionKey, String operationKey) {
        return Optional.empty();
    }

    /** Lists durable runs belonging to one session in deterministic creation order. */
    List<StoredRun> listRuns(SessionKey sessionKey);

    /** Lists child runs spawned by {@code parentRun} in deterministic creation order. */
    List<StoredRun> findChildren(RunKey parentRun);

    /** Finds the latest durable {@link RunCheckpoint} for {@code runKey}, if any. */
    Optional<RunCheckpoint> findCheckpoint(RunKey runKey);

    /** Lists frozen {@link ToolIntent} rows for one batch in original call order. */
    List<ToolIntent> findIntents(RunKey runKey, String batchId);

    /** Lists all {@link ToolIntent} rows persisted for {@code runKey}. */
    List<ToolIntent> findAllIntents(RunKey runKey);

    /**
     * Scans runs eligible for lease recovery using a deterministic composite {@link RecoveryCursor}
     * ordered by {@code (runId, tenantId, userId, sessionId)} so recovery never skips rows across
     * partitions sharing local run identifiers.
     */
    List<StoredRun> findRecoverable(Instant now, int limit, RecoveryCursor after);

    /**
     * Atomically checks durable active-child capacity under the parent boundary and publishes the
     * prepared child aggregate, returning empty when capacity is already exhausted.
     */
    Optional<CommitResult> admitChildRun(ChildRunAdmission admission);
}
