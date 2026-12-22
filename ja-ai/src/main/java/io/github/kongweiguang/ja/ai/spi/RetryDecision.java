/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.spi;

import io.github.kongweiguang.ja.ai.error.JaException;
import java.time.Duration;
import java.util.Objects;

/**
 * Single-shot result returned by {@link RetryPolicy#evaluate(RetryContext)}.
 *
 * @author kongweiguang
 * @param retry whether another attempt is allowed
 * @param delay non-negative wait duration before the next attempt ({@link Duration#ZERO} when stopping)
 */
public record RetryDecision(boolean retry, Duration delay) {
    /** Shared decision indicating that no retry should be attempted. */
    public static final RetryDecision NO_RETRY = new RetryDecision(false, Duration.ZERO);

    /** Enforces a non-null, non-negative delay and normalizes stop decisions to zero delay. */
    public RetryDecision {
        Objects.requireNonNull(delay, "delay");
        if (delay.isNegative()) {
            throw JaException.invalidArgument("delay must not be negative");
        }
        if (!retry) {
            delay = Duration.ZERO;
        }
    }

    /** Returns the shared no-retry decision. */
    public static RetryDecision stop() {
        return NO_RETRY;
    }

    /** Returns a retry decision carrying the exact delay to wait before reattempting. */
    public static RetryDecision retryAfter(Duration delay) {
        Objects.requireNonNull(delay, "delay");
        return new RetryDecision(true, delay);
    }
}
