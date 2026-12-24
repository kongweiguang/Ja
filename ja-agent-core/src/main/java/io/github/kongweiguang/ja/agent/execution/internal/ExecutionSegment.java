/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.execution.internal;

import io.github.kongweiguang.ja.agent.governance.ExecutionAdmissionController;
import io.github.kongweiguang.ja.agent.governance.MoneyAmount;
import io.github.kongweiguang.ja.agent.governance.RunAccounting;
import io.github.kongweiguang.ja.agent.internal.SessionLifecycle;
import io.github.kongweiguang.ja.agent.run.ExecutionFence;
import io.github.kongweiguang.ja.agent.trace.TraceContext;
import io.github.kongweiguang.ja.ai.model.Usage;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Owns the complete permit and trace lifecycle for a single {@code RunEngine.advance} segment.
 *
 * <p>Holding {@code sessionPermit} and {@code runPermit} behind idempotent {@link AtomicBoolean}
 * release flags lets {@link #releaseSessionPermit()} detach the session write slot early when a
 * run parks in {@code SUSPENDED} or {@code OUTCOME_UNKNOWN} (preventing deadlocks against fast
 * external resumes) while retaining the global run permit until {@link #close()} runs at segment
 * exit.
 *
 * @author kongweiguang
 */
public final class ExecutionSegment implements AutoCloseable {
    private final RunEngine.RunHandle handle;
    private final ExecutionFence fence;
    private final SessionLifecycle.SessionPermit sessionPermit;
    private final ExecutionAdmissionController.AdmissionPermit runPermit;
    private final TraceContext traceContext;
    private final AtomicBoolean sessionPermitReleased = new AtomicBoolean();
    private final AtomicBoolean runPermitReleased = new AtomicBoolean();
    private final AtomicBoolean dispatcherManaged = new AtomicBoolean();
    private final AtomicBoolean initializationCompleted = new AtomicBoolean();
    private final AtomicBoolean leaseReacquireRequested = new AtomicBoolean();
    private final AtomicBoolean carriedAccountingPersisted = new AtomicBoolean();
    private final AtomicBoolean durableProgressCommitted = new AtomicBoolean();
    private volatile RunAccounting carriedAccounting;
    private volatile RunAccounting seededInitialAccounting;
    private final List<Runnable> afterExitCallbacks = new ArrayList<>();
    private boolean afterExitCallbacksRun;

    /**
     * Creates a segment transferring ownership of the supplied permits and captured trace context.
     *
     * @param handle active run handle being advanced (required)
     * @param fence execution fence owned by this segment (required)
     * @param sessionPermit optional session write-slot permit (nullable for isolated unit tests)
     * @param runPermit optional tenant/global run admission permit (nullable for isolated unit tests)
     * @param traceContext trace context captured on the caller thread before async dispatch;
     *     {@code null} normalizes to {@link TraceContext#empty()}
     */
    public ExecutionSegment(
            RunEngine.RunHandle handle,
            ExecutionFence fence,
            SessionLifecycle.SessionPermit sessionPermit,
            ExecutionAdmissionController.AdmissionPermit runPermit,
            TraceContext traceContext) {
        this.handle = Objects.requireNonNull(handle, "handle");
        this.fence = Objects.requireNonNull(fence, "fence");
        this.sessionPermit = sessionPermit;
        this.runPermit = runPermit;
        this.traceContext = traceContext == null ? TraceContext.empty() : traceContext;
    }

    /** Returns the run handle advanced by this segment. */
    public RunEngine.RunHandle handle() {
        return handle;
    }

    /** Returns the execution fence assigned to this segment. */
    public ExecutionFence fence() {
        return fence;
    }

    /** Returns the optional session write-slot permit owned by this segment. */
    public SessionLifecycle.SessionPermit sessionPermit() {
        return sessionPermit;
    }

    /** Returns the optional tenant/global run admission permit owned by this segment. */
    public ExecutionAdmissionController.AdmissionPermit runPermit() {
        return runPermit;
    }

    /** Returns the immutable trace context captured prior to executor submission. */
    public TraceContext traceContext() {
        return traceContext;
    }

    /** Marks that the dispatcher owns deferred completion ordering for this segment. */
    void markDispatcherManaged() {
        dispatcherManaged.set(true);
    }

    /** Returns whether the dispatcher will run deferred completion after its exit hooks. */
    boolean isDispatcherManaged() {
        return dispatcherManaged.get();
    }

    /** Marks that pre-side-effect segment initialization has completed and execution is entering the loop. */
    public void markInitializationCompleted() {
        initializationCompleted.set(true);
    }

    /** Returns whether segment initialization has passed the pre-side-effect read boundary. */
    public boolean isInitializationCompleted() {
        return initializationCompleted.get();
    }

    /** Marks that this segment exited due to lease loss/expiry and should reconcile for reacquisition. */
    public void requestLeaseReacquireAfterExit() {
        leaseReacquireRequested.set(true);
    }

    /** Returns whether this segment requested post-exit lease reconciliation and bounded reacquisition. */
    public boolean isLeaseReacquireRequested() {
        return leaseReacquireRequested.get();
    }

    /** Records settled accounting from a partial execution (for example compaction) before exit. */
    public void recordSettledAccounting(RunAccounting accounting) {
        this.carriedAccounting = accounting;
        if (accounting != null) {
            this.carriedAccountingPersisted.set(false);
        }
    }

    /** Returns settled accounting captured during a non-terminal lease-loss exit, if any. */
    public RunAccounting carriedAccounting() {
        return carriedAccounting;
    }

    /** Seeds carried accounting from a prior exiting segment before initializing {@code BudgetTracker}. */
    public void seedInitialAccounting(RunAccounting accounting) {
        this.seededInitialAccounting = accounting;
    }

    /** Returns carried accounting seeded from a prior segment for this run, if any. */
    public RunAccounting seededInitialAccounting() {
        return seededInitialAccounting;
    }

    /** Marks any previously carried accounting as incorporated into a durable checkpoint. */
    public void markCarriedAccountingPersisted() {
        this.carriedAccounting = null;
        carriedAccountingPersisted.set(true);
    }

    /** Returns whether this segment confirmed all settled accounting is persisted durably. */
    public boolean isCarriedAccountingPersisted() {
        return carriedAccountingPersisted.get();
    }

    /** Records that this segment durably committed forward checkpoint progress. */
    public void markDurableProgressCommitted() {
        durableProgressCommitted.set(true);
    }

    /** Returns whether this segment durably committed at least one checkpoint update. */
    public boolean hasDurableProgressCommitted() {
        return durableProgressCommitted.get();
    }

    /**
     * Merges locally settled but unpersisted accounting monotonically into durable accounting so
     * reacquisition, abort, and dispatch-compensation paths never understate consumed budget.
     */
    public static RunAccounting mergeCarriedAccounting(
            RunAccounting baseAccounting, RunAccounting carried) {
        if (carried == null) {
            return baseAccounting;
        }
        if (baseAccounting == null) {
            return carried;
        }
        int modelCalls = Math.max(baseAccounting.modelCalls(), carried.modelCalls());
        int toolCalls = Math.max(baseAccounting.toolCalls(), carried.toolCalls());
        Usage cu = baseAccounting.consumedUsage();
        Usage pu = carried.consumedUsage();
        Usage mergedUsage = new Usage(
                Math.max(cu.inputTokens(), pu.inputTokens()),
                Math.max(cu.outputTokens(), pu.outputTokens()),
                Math.max(cu.cacheReadTokens(), pu.cacheReadTokens()),
                Math.max(cu.cacheWriteTokens(), pu.cacheWriteTokens()),
                Math.max(cu.reasoningTokens(), pu.reasoningTokens()),
                Math.max(cu.totalTokens(), pu.totalTokens()));
        boolean unknownUsage =
                baseAccounting.unknownUsagePresent() || carried.unknownUsagePresent();
        int turnCount = Math.max(baseAccounting.turnCount(), carried.turnCount());
        Duration activeDuration = carried.activeDuration().compareTo(baseAccounting.activeDuration()) > 0
                ? carried.activeDuration()
                : baseAccounting.activeDuration();
        MoneyAmount baseCost = baseAccounting.estimatedCost();
        MoneyAmount carriedCost = carried.estimatedCost();
        MoneyAmount estimatedCost;
        if (baseCost == null) {
            estimatedCost = carriedCost;
        } else if (carriedCost == null) {
            estimatedCost = baseCost;
        } else if (baseCost.currency().equals(carriedCost.currency())) {
            estimatedCost = carriedCost.isGreaterThan(baseCost) ? carriedCost : baseCost;
        } else {
            estimatedCost = baseCost;
        }
        return new RunAccounting(
                modelCalls,
                toolCalls,
                mergedUsage,
                baseAccounting.reservedUsage(),
                unknownUsage,
                turnCount,
                activeDuration,
                estimatedCost);
    }

    /**
     * Idempotently releases the session write-slot permit so fast external resumes or approvals
     * arriving right after parking never collide with the exiting segment.
     */
    public void releaseSessionPermit() {
        if (sessionPermit != null && sessionPermitReleased.compareAndSet(false, true)) {
            try {
                sessionPermit.close();
            } catch (RuntimeException ignored) {
                // Permit release must never mask execution or shutdown progress.
            }
        }
    }

    /**
     * Defers external completion until the dispatcher has released permits and detached the segment.
     *
     * <p>If the dispatcher already exited, the callback runs immediately because all segment
     * resources have already been released.
     *
     * @param callback completion work that must observe released segment permits
     */
    public void afterExit(Runnable callback) {
        Objects.requireNonNull(callback, "callback");
        boolean runNow;
        synchronized (afterExitCallbacks) {
            runNow = afterExitCallbacksRun;
            if (!runNow) {
                afterExitCallbacks.add(callback);
            }
        }
        if (runNow) {
            callback.run();
        }
    }

    /**
     * Runs deferred completion callbacks after the dispatcher has closed this segment and invoked
     * its exit handler. Each callback is isolated so one observer cannot block later completions.
     */
    public void completeAfterExit() {
        List<Runnable> callbacks;
        synchronized (afterExitCallbacks) {
            if (afterExitCallbacksRun) {
                return;
            }
            afterExitCallbacksRun = true;
            callbacks = List.copyOf(afterExitCallbacks);
            afterExitCallbacks.clear();
        }
        for (Runnable callback : callbacks) {
            try {
                callback.run();
            } catch (RuntimeException error) {
                System.getLogger(ExecutionSegment.class.getName()).log(
                        System.Logger.Level.ERROR,
                        "Deferred run completion callback failed",
                        error);
            }
        }
    }

    /**
     * Idempotently releases {@code sessionPermit} followed by {@code runPermit}, never throwing so
     * cleanup stays safe across failure, rejection, and graceful shutdown paths.
     */
    @Override
    public void close() {
        releaseSessionPermit();
        if (runPermit != null && runPermitReleased.compareAndSet(false, true)) {
            try {
                runPermit.close();
            } catch (RuntimeException ignored) {
                // Permit release must never mask execution or shutdown progress.
            }
        }
    }
}
