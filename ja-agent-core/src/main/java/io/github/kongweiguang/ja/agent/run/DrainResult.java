/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.run;

import java.time.Duration;
import java.util.Objects;

/**
 * Outcome summary returned by {@code AgentRuntime.drain(Duration)}.
 *
 * <p>Exposing remaining active run and tool counts alongside elapsed wait time lets callers
 * distinguish a clean drain from a timed-out drain without confusing graceful shutdown with
 * user-initiated business cancellation.
 *
 * @author kongweiguang
 * @param drained whether all active runs and tool executions completed before the drain deadline
 * @param activeRuns number of runs still active when draining ended
 * @param remainingTools number of tool executions still active when draining ended
 * @param elapsed wall-clock duration spent waiting during drain
 */
public record DrainResult(
        boolean drained, int activeRuns, int remainingTools, Duration elapsed) {
    /** Validates non-negative counters and duration so drain telemetry cannot report impossible states. */
    public DrainResult {
        if (activeRuns < 0) {
            throw new IllegalArgumentException("activeRuns cannot be negative");
        }
        if (remainingTools < 0) {
            throw new IllegalArgumentException("remainingTools cannot be negative");
        }
        Objects.requireNonNull(elapsed, "elapsed");
        if (elapsed.isNegative()) {
            throw new IllegalArgumentException("elapsed cannot be negative");
        }
    }
}
