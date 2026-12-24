/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.governance;

import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.trace.OperationalMetrics;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Bounded fair concurrency admission controller for runs and tool invocations.
 *
 * <p>Permits are always acquired narrow-scope-first (tenant before global runs, per-run before
 * global tools) so a saturated tenant or run cannot hoard global permits while waiting on its own
 * cap. Polling in short slices against a monotonic deadline respects cooperative cancellation
 * without risking spurious thread interrupts after permit acquisition.
 *
 * @author kongweiguang
 */
public final class ExecutionAdmissionController {
    private static final Logger LOGGER = LoggerFactory.getLogger(ExecutionAdmissionController.class);
    private static final long POLL_SLICE_NANOS = TimeUnit.MILLISECONDS.toNanos(25L);

    private final ExecutionAdmissionPolicy policy;
    private final OperationalMetrics operationalMetrics;
    private final Semaphore globalRuns;
    private final ConcurrentHashMap<String, TenantSlot> tenantRuns = new ConcurrentHashMap<>();
    private final Semaphore globalTools;
    private final ConcurrentHashMap<RunKey, TenantSlot> runTools = new ConcurrentHashMap<>();

    /**
     * Creates a controller enforcing the configured concurrency limits and wait timeout with no-op
     * operational metrics.
     *
     * @param policy immutable concurrency and timeout policy
     */
    public ExecutionAdmissionController(ExecutionAdmissionPolicy policy) {
        this(policy, OperationalMetrics.noop());
    }

    /**
     * Creates a controller enforcing the configured concurrency limits, wait timeout, and optional
     * operational metrics instrumentation.
     *
     * @param policy immutable concurrency and timeout policy
     * @param operationalMetrics optional metrics sink recording admission wait duration; null uses no-op
     */
    public ExecutionAdmissionController(
            ExecutionAdmissionPolicy policy, OperationalMetrics operationalMetrics) {
        this.policy = Objects.requireNonNull(policy, "policy");
        this.operationalMetrics = operationalMetrics == null
                ? OperationalMetrics.noop()
                : operationalMetrics;
        this.globalRuns = new Semaphore(policy.maxGlobalConcurrentRuns(), true);
        this.globalTools = new Semaphore(policy.maxGlobalConcurrentTools(), true);
    }

    /** Returns the admission policy enforced by this controller. */
    public ExecutionAdmissionPolicy policy() {
        return policy;
    }

    /**
     * Acquires both tenant-scoped and global run execution permits.
     *
     * @param tenantId owning tenant partition identifier
     * @param cancellation cooperative cancellation token, or {@code null} for never-cancelled
     * @return idempotent permit releasing both quotas when closed
     * @throws JaException with {@code CANCELLED} on cancellation or interruption, or {@code
     *     EXECUTION_REJECTED} when {@link ExecutionAdmissionPolicy#acquireTimeout()} expires
     */
    public AdmissionPermit acquireRun(String tenantId, CancellationToken cancellation) {
        return acquireRun(tenantId, cancellation, null);
    }

    /**
     * Acquires both tenant-scoped and global run execution permits, bounding the combined wait
     * across both semaphores by the tighter of {@link ExecutionAdmissionPolicy#acquireTimeout()} and
     * {@code maxWait}.
     *
     * @param tenantId owning tenant partition identifier
     * @param cancellation cooperative cancellation token, or {@code null} for never-cancelled
     * @param maxWait optional caller-supplied wait cap; {@code null} uses the policy timeout
     * @return idempotent permit releasing both quotas when closed
     * @throws JaException with {@code CANCELLED} on cancellation or interruption, {@code
     *     BUDGET_EXCEEDED} when a caller-supplied {@code maxWait} expires, or {@code
     *     EXECUTION_REJECTED} when {@link ExecutionAdmissionPolicy#acquireTimeout()} expires
     */
    public AdmissionPermit acquireRun(
            String tenantId, CancellationToken cancellation, Duration maxWait) {
        Objects.requireNonNull(tenantId, "tenantId");
        if (tenantId.isBlank()) {
            throw JaException.invalidArgument("tenantId cannot be blank");
        }
        if (maxWait != null && (maxWait.isZero() || maxWait.isNegative())) {
            recordAdmissionWaitQuietly(Duration.ZERO, false);
            throw JaException.budgetExceeded(
                    "Budget deadline exceeded while waiting for run admission permit");
        }
        CancellationToken token = cancellation == null ? CancellationToken.none() : cancellation;
        Duration policyTimeout = policy.acquireTimeout();
        boolean callerBound = maxWait != null && maxWait.compareTo(policyTimeout) < 0;
        Duration effectiveTimeout = callerBound ? maxWait : policyTimeout;
        long startNanos = System.nanoTime();
        long deadlineNanos = computeDeadlineNanos(effectiveTimeout);
        TenantSlot slot = retainTenantSlot(tenantId);

        boolean tenantAcquired = false;
        boolean admitted = false;
        try {
            acquireSemaphore(slot.semaphore, token, deadlineNanos, "tenant run", callerBound);
            tenantAcquired = true;
            acquireSemaphore(globalRuns, token, deadlineNanos, "global run", callerBound);
            admitted = true;
        } catch (RuntimeException failure) {
            releaseTenantSlot(tenantId, slot, tenantAcquired);
            throw failure;
        } finally {
            recordAdmissionWaitQuietly(
                    Duration.ofNanos(Math.max(0L, System.nanoTime() - startNanos)), admitted);
        }
        return runPermit(tenantId, slot);
    }

    /**
     * Attempts a non-blocking acquisition of both tenant-scoped and global run execution permits.
     *
     * <p>Used by recovery scans, READY suspension resumes, and child-run spawns so single-permit
     * runtimes never deadlock parent-child execution and full nodes never claim wasted leases.
     *
     * @param tenantId owning tenant partition identifier
     * @return idempotent permit when both quotas are immediately available, otherwise empty
     */
    public Optional<AdmissionPermit> tryAcquireRun(String tenantId) {
        Objects.requireNonNull(tenantId, "tenantId");
        if (tenantId.isBlank()) {
            throw JaException.invalidArgument("tenantId cannot be blank");
        }
        TenantSlot slot = retainTenantSlot(tenantId);
        if (!slot.semaphore.tryAcquire()) {
            releaseTenantSlot(tenantId, slot, false);
            return Optional.empty();
        }
        if (!globalRuns.tryAcquire()) {
            releaseTenantSlot(tenantId, slot, true);
            return Optional.empty();
        }
        return Optional.of(runPermit(tenantId, slot));
    }

    /**
     * Acquires both per-run and global tool execution permits.
     *
     * @param runKey owning run identity
     * @param cancellation cooperative cancellation token, or {@code null} for never-cancelled
     * @return idempotent permit releasing both quotas when closed
     * @throws JaException with {@code CANCELLED} on cancellation or interruption, or {@code
     *     EXECUTION_REJECTED} when {@link ExecutionAdmissionPolicy#acquireTimeout()} expires
     */
    public AdmissionPermit acquireTool(RunKey runKey, CancellationToken cancellation) {
        return acquireTool(runKey, cancellation, null);
    }

    /**
     * Acquires both per-run and global tool permits within the tighter of the admission policy and
     * an optional run-budget deadline, so permit waiting cannot consume execution past the budget.
     *
     * @param runKey owning run identity
     * @param cancellation cooperative cancellation token, or {@code null} for never-cancelled
     * @param remainingBudget optional remaining run deadline to cap the complete permit wait
     * @return idempotent permit releasing both quotas when closed
     * @throws JaException with {@code BUDGET_EXCEEDED} when the run deadline expires, or with
     *     {@code EXECUTION_REJECTED} when the admission policy timeout expires first
     */
    public AdmissionPermit acquireTool(
            RunKey runKey, CancellationToken cancellation, Duration remainingBudget) {
        Objects.requireNonNull(runKey, "runKey");
        CancellationToken token = cancellation == null ? CancellationToken.none() : cancellation;
        Duration timeout = policy.acquireTimeout();
        boolean budgetBound = false;
        if (remainingBudget != null) {
            if (remainingBudget.isZero() || remainingBudget.isNegative()) {
                throw JaException.budgetExceeded("Run deadline exceeded before tool admission");
            }
            if (remainingBudget.compareTo(timeout) <= 0) {
                timeout = remainingBudget;
                budgetBound = true;
            }
        }
        long deadlineNanos = computeDeadlineNanos(timeout);
        TenantSlot runToolSlot = retainRunToolSlot(runKey);
        try {
            acquireSemaphore(runToolSlot.semaphore, token, deadlineNanos, "per-run tool", budgetBound);
        } catch (RuntimeException failure) {
            releaseRunToolSlot(runKey, runToolSlot, false);
            throw failure;
        }
        try {
            acquireSemaphore(globalTools, token, deadlineNanos, "global tool", budgetBound);
        } catch (RuntimeException failure) {
            releaseRunToolSlot(runKey, runToolSlot, true);
            throw failure;
        }
        return toolPermit(runKey, runToolSlot);
    }

    /** Returns the approximate count of currently active global run permits. */
    public int activeGlobalRuns() {
        return Math.max(0, policy.maxGlobalConcurrentRuns() - globalRuns.availablePermits());
    }

    /** Returns the approximate count of currently active global tool permits. */
    public int activeGlobalTools() {
        return Math.max(0, policy.maxGlobalConcurrentTools() - globalTools.availablePermits());
    }

    /** Returns the count of tenant semaphore entries currently retained by waiting or active runs. */
    public int activeTenantSlots() {
        return tenantRuns.size();
    }

    /**
     * Releases the per-run tool semaphore entry once a run reaches a terminal state so finished
     * runs do not accumulate in memory.
     *
     * @param runKey completed run identifier, or {@code null} as a no-op
     */
    public void releaseRun(RunKey runKey) {
        if (runKey != null) {
            runTools.computeIfPresent(
                    runKey, (ignored, slot) -> slot.waitersAndHolders.get() == 0 ? null : slot);
        }
    }

    /** Atomically looks up or creates a tenant slot while counting this thread as a waiter/holder. */
    private TenantSlot retainTenantSlot(String tenantId) {
        return tenantRuns.compute(tenantId, (ignored, existing) -> {
            TenantSlot slot = existing != null
                    ? existing
                    : new TenantSlot(policy.maxTenantConcurrentRuns());
            slot.waitersAndHolders.incrementAndGet();
            return slot;
        });
    }

    /**
     * Releases the tenant permit when held and removes the map entry only when zero waiting and
     * holding threads remain, eliminating split-semaphore races under concurrent contention.
     */
    private void releaseTenantSlot(String tenantId, TenantSlot slot, boolean releasePermit) {
        if (releasePermit) {
            slot.semaphore.release();
        }
        tenantRuns.computeIfPresent(tenantId, (ignored, current) -> {
            if (current == slot && current.waitersAndHolders.decrementAndGet() == 0) {
                return null;
            }
            return current;
        });
    }

    /** Creates an idempotent run permit releasing global quota before tenant slot ref-count. */
    private AdmissionPermit runPermit(String tenantId, TenantSlot slot) {
        AtomicBoolean released = new AtomicBoolean(false);
        return () -> {
            if (released.compareAndSet(false, true)) {
                try {
                    globalRuns.release();
                } finally {
                    releaseTenantSlot(tenantId, slot, true);
                }
            }
        };
    }

    /** Atomically looks up or creates a per-run tool slot while counting this waiter/holder. */
    private TenantSlot retainRunToolSlot(RunKey runKey) {
        return runTools.compute(runKey, (ignored, existing) -> {
            TenantSlot slot = existing != null
                    ? existing
                    : new TenantSlot(policy.maxConcurrentToolsPerRun());
            slot.waitersAndHolders.incrementAndGet();
            return slot;
        });
    }

    /** Releases a per-run tool slot permit and removes the map entry only when ref-count hits zero. */
    private void releaseRunToolSlot(RunKey runKey, TenantSlot slot, boolean releasePermit) {
        if (releasePermit) {
            slot.semaphore.release();
        }
        runTools.computeIfPresent(runKey, (ignored, current) -> {
            if (current == slot && current.waitersAndHolders.decrementAndGet() == 0) {
                return null;
            }
            return current;
        });
    }

    /** Creates an idempotent tool permit releasing global quota before per-run slot ref-count. */
    private AdmissionPermit toolPermit(RunKey runKey, TenantSlot slot) {
        AtomicBoolean released = new AtomicBoolean(false);
        return () -> {
            if (released.compareAndSet(false, true)) {
                try {
                    globalTools.release();
                } finally {
                    releaseRunToolSlot(runKey, slot, true);
                }
            }
        };
    }

    /** Ref-counted tenant semaphore keeping waiting and holding threads on a single instance. */
    private static final class TenantSlot {
        private final Semaphore semaphore;
        private final AtomicInteger waitersAndHolders = new AtomicInteger(0);

        private TenantSlot(int permits) {
            this.semaphore = new Semaphore(permits, true);
        }
    }

    /** Records run admission wait time and outcome without letting metrics errors interrupt acquisition. */
    private void recordAdmissionWaitQuietly(Duration waitDuration, boolean admitted) {
        try {
            operationalMetrics.recordAdmissionWait(waitDuration, admitted);
        } catch (RuntimeException error) {
            LOGGER.warn(
                    "OperationalMetrics.recordAdmissionWait failed: {}",
                    error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage());
        }
    }

    /** Computes a monotonic deadline while guarding extremely large durations from overflowing. */
    private static long computeDeadlineNanos(Duration timeout) {
        long timeoutNanos;
        try {
            timeoutNanos = timeout.toNanos();
        } catch (ArithmeticException overflow) {
            timeoutNanos = Long.MAX_VALUE / 2L;
        }
        return System.nanoTime() + Math.max(0L, timeoutNanos);
    }

    private static void acquireSemaphore(
            Semaphore semaphore,
            CancellationToken cancellation,
            long deadlineNanos,
            String scope,
            boolean budgetBound) {
        while (true) {
            if (cancellation.isCancelled()) {
                throw JaException.cancelled(cancellationReason(cancellation, scope));
            }
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0L) {
                if (budgetBound) {
                    throw JaException.budgetExceeded(
                            "Budget deadline exceeded while waiting for " + scope + " admission permit");
                }
                throw JaException.executionRejected(
                        "Timed out waiting for " + scope + " admission permit");
            }
            long waitNanos = Math.min(remainingNanos, POLL_SLICE_NANOS);
            try {
                if (semaphore.tryAcquire(waitNanos, TimeUnit.NANOSECONDS)) {
                    if (cancellation.isCancelled()) {
                        semaphore.release();
                        throw JaException.cancelled(cancellationReason(cancellation, scope));
                    }
                    return;
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw JaException.cancelled(
                        "Interrupted while waiting for " + scope + " admission permit",
                        interrupted);
            }
        }
    }

    private static String cancellationReason(CancellationToken cancellation, String scope) {
        String reason = cancellation.reason();
        return reason == null || reason.isBlank()
                ? "Cancelled while waiting for " + scope + " admission permit"
                : reason;
    }


    /**
     * Idempotent handle releasing acquired concurrency permits on {@link #close()}.
     *
     * @author kongweiguang
     */
    public interface AdmissionPermit extends AutoCloseable {
        @Override
        void close();
    }
}
