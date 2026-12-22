/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application.governance;

import io.github.kongweiguang.ja.agent.domain.governance.ExecutionAdmissionPolicy;
import io.github.kongweiguang.ja.agent.domain.run.RunKey;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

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
    private static final long POLL_SLICE_NANOS = TimeUnit.MILLISECONDS.toNanos(25L);

    private final ExecutionAdmissionPolicy policy;
    private final Semaphore globalRuns;
    private final ConcurrentHashMap<String, Semaphore> tenantRuns = new ConcurrentHashMap<>();
    private final Semaphore globalTools;
    private final ConcurrentHashMap<RunKey, Semaphore> runTools = new ConcurrentHashMap<>();

    /**
     * Creates a controller enforcing the configured concurrency limits and wait timeout.
     *
     * @param policy immutable concurrency and timeout policy
     */
    public ExecutionAdmissionController(ExecutionAdmissionPolicy policy) {
        this.policy = Objects.requireNonNull(policy, "policy");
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
        Objects.requireNonNull(tenantId, "tenantId");
        if (tenantId.isBlank()) {
            throw JaException.invalidArgument("tenantId cannot be blank");
        }
        CancellationToken token = cancellation == null ? CancellationToken.none() : cancellation;
        long deadlineNanos = computeDeadlineNanos();
        Semaphore tenantSemaphore =
                tenantRuns.computeIfAbsent(
                        tenantId,
                        ignored -> new Semaphore(policy.maxTenantConcurrentRuns(), true));

        acquireSemaphore(tenantSemaphore, token, deadlineNanos, "tenant run");
        try {
            acquireSemaphore(globalRuns, token, deadlineNanos, "global run");
        } catch (RuntimeException failure) {
            tenantSemaphore.release();
            throw failure;
        }
        return combinedPermit(tenantSemaphore, globalRuns);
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
        Objects.requireNonNull(runKey, "runKey");
        CancellationToken token = cancellation == null ? CancellationToken.none() : cancellation;
        long deadlineNanos = computeDeadlineNanos();
        Semaphore runToolSemaphore =
                runTools.computeIfAbsent(
                        runKey,
                        ignored -> new Semaphore(policy.maxConcurrentToolsPerRun(), true));

        acquireSemaphore(runToolSemaphore, token, deadlineNanos, "per-run tool");
        try {
            acquireSemaphore(globalTools, token, deadlineNanos, "global tool");
        } catch (RuntimeException failure) {
            runToolSemaphore.release();
            throw failure;
        }
        return combinedPermit(runToolSemaphore, globalTools);
    }

    /** Returns the approximate count of currently active global run permits. */
    public int activeGlobalRuns() {
        return Math.max(0, policy.maxGlobalConcurrentRuns() - globalRuns.availablePermits());
    }

    /** Returns the approximate count of currently active global tool permits. */
    public int activeGlobalTools() {
        return Math.max(0, policy.maxGlobalConcurrentTools() - globalTools.availablePermits());
    }

    /**
     * Releases the per-run tool semaphore entry once a run reaches a terminal state so finished
     * runs do not accumulate in memory.
     *
     * @param runKey completed run identifier, or {@code null} as a no-op
     */
    public void releaseRun(RunKey runKey) {
        if (runKey != null) {
            runTools.remove(runKey);
        }
    }

    private long computeDeadlineNanos() {
        long timeoutNanos = policy.acquireTimeout().toNanos();
        return System.nanoTime() + timeoutNanos;
    }

    private static void acquireSemaphore(
            Semaphore semaphore,
            CancellationToken cancellation,
            long deadlineNanos,
            String scope) {
        while (true) {
            if (cancellation.isCancelled()) {
                throw JaException.cancelled(cancellationReason(cancellation, scope));
            }
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0L) {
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

    private static AdmissionPermit combinedPermit(Semaphore first, Semaphore second) {
        AtomicBoolean released = new AtomicBoolean(false);
        return () -> {
            if (released.compareAndSet(false, true)) {
                try {
                    second.release();
                } finally {
                    first.release();
                }
            }
        };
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
