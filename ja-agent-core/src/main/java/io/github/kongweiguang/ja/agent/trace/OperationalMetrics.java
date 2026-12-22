/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.trace;

import java.time.Duration;
import java.util.function.IntSupplier;

/**
 * Framework-neutral operational instrumentation SPI for lease renewals, recovery scans, admission
 * waits, and live resource gauges.
 *
 * <p>Core runtime and extension modules depend only on this interface (never on Micrometer or any
 * telemetry vendor), defaulting to {@link #noop()} when no observability backend is installed.
 *
 * @author kongweiguang
 */
public interface OperationalMetrics {
    /** Returns a shared no-op implementation used when operational metrics are disabled. */
    static OperationalMetrics noop() {
        return NoopHolder.INSTANCE;
    }

    /** Records one failed execution-lease renewal attempt. */
    default void recordLeaseRenewFailure() {
        // Intentional no-op default.
    }

    /**
     * Records the outcome of one recovery-scan pass.
     *
     * @param scanned number of candidate runs inspected
     * @param recovered number of runs reclaimed or reconciled
     */
    default void recordRecoveryScan(int scanned, int recovered) {
        // Intentional no-op default.
    }

    /**
     * Records the outcome and elapsed duration of one recovery-scan pass.
     *
     * <p>Defaults to {@link #recordRecoveryScan(int, int)} so existing metrics implementations
     * stay source-compatible while newer recorders capture scan latency.
     *
     * @param scanned number of candidate runs inspected
     * @param recovered number of runs reclaimed or reconciled
     * @param duration non-negative scan elapsed duration
     */
    default void recordRecoveryScan(int scanned, int recovered, Duration duration) {
        recordRecoveryScan(scanned, recovered);
    }

    /**
     * Records time spent waiting for an execution admission permit.
     *
     * @param waitDuration non-negative admission wait duration
     */
    default void recordAdmissionWait(Duration waitDuration) {
        // Intentional no-op default.
    }

    /**
     * Records time spent waiting for an execution admission permit along with whether admission
     * succeeded.
     *
     * <p>Defaults to {@link #recordAdmissionWait(Duration)} so existing metrics implementations
     * remain compatible while newer recorders separate admitted vs rejected waits.
     *
     * @param waitDuration non-negative admission wait duration
     * @param admitted whether the run was admitted after waiting
     */
    default void recordAdmissionWait(Duration waitDuration, boolean admitted) {
        recordAdmissionWait(waitDuration);
    }

    /** Binds a live gauge supplier reporting active SSE stream subscriptions. */
    default void bindActiveSseSubscriptions(IntSupplier countSupplier) {
        // Intentional no-op default.
    }

    /** Binds a live gauge supplier reporting active MCP client sessions. */
    default void bindActiveMcpSessions(IntSupplier countSupplier) {
        // Intentional no-op default.
    }

    /** Binds a live gauge supplier reporting active sandbox containers. */
    default void bindActiveSandboxContainers(IntSupplier countSupplier) {
        // Intentional no-op default.
    }

    /** Binds a live gauge supplier reporting the current pending recovery backlog count. */
    default void bindRecoveryBacklog(IntSupplier countSupplier) {
        // Intentional no-op default.
    }

    /** Lazy holder avoiding a public constant field on the interface. */
    final class NoopHolder {
        static final OperationalMetrics INSTANCE = new OperationalMetrics() {
        };

        private NoopHolder() {
        }
    }
}
