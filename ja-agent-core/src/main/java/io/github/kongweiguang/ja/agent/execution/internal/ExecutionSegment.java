/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.execution.internal;

import io.github.kongweiguang.ja.agent.governance.ExecutionAdmissionController;
import io.github.kongweiguang.ja.agent.internal.SessionLifecycle;
import io.github.kongweiguang.ja.agent.run.ExecutionFence;
import io.github.kongweiguang.ja.agent.trace.TraceContext;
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
