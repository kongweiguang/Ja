/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.subrun;

import io.github.kongweiguang.ja.agent.profile.RunProfileSnapshot;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.store.CancelRequest;
import io.github.kongweiguang.ja.agent.store.CancelResult;
import io.github.kongweiguang.ja.agent.suspension.ChildWaitResult;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * Application service managing isolated child runs spawned from a parent run.
 *
 * <p>All methods carry explicit tenant-scoped {@link RunKey} identities and cooperative
 * {@link CancellationToken} instances so sub-run delegation stays free of thread-local state and
 * circular runtime dependencies.
 *
 * @author kongweiguang
 */
public interface SubRunExecutor {
    /**
     * Validates policy limits, narrows child permissions by strict intersection, atomically admits
     * the child aggregate, and starts the child run without blocking on its completion.
     *
     * @param parentRun tenant-scoped identity of the spawning parent run
     * @param parentProfile frozen effective profile snapshot governing the parent run
     * @param parentDepth nesting depth of the parent run ({@code 0} for top-level runs)
     * @param request child task, optional profile id, background summary, context choice, and output contract
     * @param parentCancellation cooperative cancellation token linked to the child run
     * @param <T> decoded terminal output type
     * @return handle exposing the child run key, completion stage, and cancel hook
     */
    <T> ChildRunHandle<T> spawn(
            RunKey parentRun,
            RunProfileSnapshot parentProfile,
            int parentDepth,
            ChildRunRequest<T> request,
            CancellationToken parentCancellation);

    /**
     * Waits for child runs owned by {@code parentRun} up to a bounded {@code timeout}.
     *
     * @param parentRun tenant-scoped identity of the owning parent run
     * @param childRuns non-empty list of child run keys belonging to {@code parentRun}
     * @param requireAll whether all children must reach a terminal state instead of returning on the first
     * @param timeout maximum wait duration; non-negative
     * @param cancellation optional cooperative cancellation token interrupting the wait
     * @return observed child outcomes and whether the deadline elapsed before completion
     */
    ChildWaitResult waitForChildren(
            RunKey parentRun,
            List<RunKey> childRuns,
            boolean requireAll,
            Duration timeout,
            CancellationToken cancellation);

    /**
     * Requests cooperative and durable cancellation for one child run strictly scoped to {@code parent}.
     *
     * <p>Returns the authoritative store-observed state so callers distinguish an accepted
     * {@code CANCEL_REQUESTED} intent from a converged {@code CANCELLED} terminal state.
     *
     * @param parent tenant-scoped identity of the owning parent run
     * @param request durable cancel request naming the target child run, operation key, actor, and reason
     * @return authoritative cancellation result from the execution store
     */
    CancelResult cancelChild(RunKey parent, CancelRequest request);

    /**
     * Looks up a child run's current or terminal result strictly within {@code parentRun}'s ownership scope.
     *
     * @param parentRun tenant-scoped identity of the owning parent run
     * @param childRun tenant-scoped identity of the child run
     * @return child result snapshot when owned by {@code parentRun}, otherwise empty
     */
    Optional<ChildRunResult<?>> getChildResult(RunKey parentRun, RunKey childRun);
}
