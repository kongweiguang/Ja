/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.tool;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import java.time.Duration;
import java.util.Objects;

/**
 * Immutable execution bounds governing tool timeouts, concurrency, and safe-replay attempts.
 *
 * @author kongweiguang
 * @param timeout maximum duration permitted for a single tool invocation
 * @param mode default batch execution mode when tools allow parallel scheduling
 * @param maxConcurrent maximum number of tool calls executed concurrently within one batch
 * @param maxReplayAttempts maximum automated replay attempts allowed for safe intents
 */
public record ToolExecutionPolicy(
        Duration timeout,
        ToolExecutionMode mode,
        int maxConcurrent,
        int maxReplayAttempts) {
    /** Rejects non-positive timeouts or concurrency caps and negative replay counts. */
    public ToolExecutionPolicy {
        Objects.requireNonNull(timeout, "timeout");
        if (timeout.isZero() || timeout.isNegative()) {
            throw JaException.invalidArgument("timeout must be positive");
        }
        Objects.requireNonNull(mode, "mode");
        if (maxConcurrent <= 0) {
            throw JaException.invalidArgument("maxConcurrent must be positive");
        }
        if (maxReplayAttempts < 0) {
            throw JaException.invalidArgument("maxReplayAttempts cannot be negative");
        }
    }

    /** Returns default limits: 30s timeout, parallel execution, 8 concurrent calls, 1 replay. */
    public static ToolExecutionPolicy defaults() {
        return new ToolExecutionPolicy(Duration.ofSeconds(30), ToolExecutionMode.PARALLEL, 8, 1);
    }
}
