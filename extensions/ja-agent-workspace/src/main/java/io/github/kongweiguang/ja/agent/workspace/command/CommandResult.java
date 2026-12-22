/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.workspace.command;

import java.time.Duration;
import java.util.Objects;

/**
 * Immutable outcome produced by a {@link CommandExecutor}.
 *
 * @author kongweiguang
 * @param exitCode process exit code ({@code 0} typically indicates success; {@code -1} when unavailable)
 * @param stdout captured standard output (possibly truncated)
 * @param stderr captured standard error (possibly truncated)
 * @param timedOut whether execution was terminated because the timeout elapsed
 * @param truncated whether either output stream exceeded the capture limit
 * @param duration monotonic elapsed execution duration
 */
public record CommandResult(
        int exitCode,
        String stdout,
        String stderr,
        boolean timedOut,
        boolean truncated,
        Duration duration) {
    /** Normalizes nullable stream captures to empty strings and rejects negative durations. */
    public CommandResult {
        stdout = Objects.requireNonNullElse(stdout, "");
        stderr = Objects.requireNonNullElse(stderr, "");
        Objects.requireNonNull(duration, "duration");
        if (duration.isNegative()) {
            throw new IllegalArgumentException("duration cannot be negative");
        }
    }
}
