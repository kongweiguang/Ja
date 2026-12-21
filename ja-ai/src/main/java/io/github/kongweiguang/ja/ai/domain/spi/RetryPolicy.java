/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.spi;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import java.time.Duration;
import java.util.Objects;

/**
 * Retry strategy with a hard boundary against replaying any stream that emitted visible content.
 *
 * @author kongweiguang
 */
public interface RetryPolicy {
    /** Shared no-retry policy. */
    RetryPolicy NONE = new RetryPolicy() {
        @Override
        public boolean shouldRetry(int attempt, Throwable error, boolean hasEmittedVisibleOutput) {
            return false;
        }

        @Override
        public Duration nextDelay(int attempt, Throwable error) {
            return Duration.ZERO;
        }
    };

    /** Returns the shared no-retry policy. */
    static RetryPolicy none() {
        return NONE;
    }

    /**
     * Creates capped exponential backoff; maxAttempts includes the initial request.
     *
     * <p>A server retry-after hint wins over computed backoff. Unknown exception types and explicit
     * non-retryable failures are rejected, and visible output always wins over every other rule.
     */
    static RetryPolicy exponential(
            int maxAttempts, Duration initialDelay, Duration maxDelay) {
        if (maxAttempts <= 0) {
            throw JaException.invalidArgument("maxAttempts must be positive");
        }
        Objects.requireNonNull(initialDelay, "initialDelay");
        Objects.requireNonNull(maxDelay, "maxDelay");
        if (initialDelay.isNegative() || maxDelay.isNegative() || initialDelay.compareTo(maxDelay) > 0) {
            throw JaException.invalidArgument("Retry delays must be non-negative and initial <= max");
        }
        return new RetryPolicy() {
            @Override
            public boolean shouldRetry(
                    int attempt, Throwable error, boolean hasEmittedVisibleOutput) {
                if (hasEmittedVisibleOutput) {
                    return false;
                }
                if (attempt < 1) {
                    throw JaException.invalidArgument("attempt is one-based");
                }
                if (attempt >= maxAttempts || !(error instanceof JaException jaError)) {
                    return false;
                }
                return jaError.retryable();
            }

            @Override
            public Duration nextDelay(int attempt, Throwable error) {
                if (attempt < 1) {
                    throw JaException.invalidArgument("attempt is one-based");
                }
                if (error instanceof JaException jaError && jaError.retryAfter() != null) {
                    return jaError.retryAfter().isNegative() ? Duration.ZERO : jaError.retryAfter();
                }
                return cappedDelay(attempt, initialDelay, maxDelay);
            }
        };
    }

    /** Returns whether another attempt is allowed after the supplied one-based failed attempt. */
    boolean shouldRetry(int attempt, Throwable error, boolean hasEmittedVisibleOutput);

    /** Returns the delay before the next attempt. */
    Duration nextDelay(int attempt, Throwable error);

    /** Computes capped backoff without overflow or unbounded loops for zero delays. */
    private static Duration cappedDelay(int attempt, Duration initialDelay, Duration maxDelay) {
        if (initialDelay.isZero() || maxDelay.isZero()) {
            return Duration.ZERO;
        }
        Duration delay = initialDelay;
        for (int index = 1; index < attempt && delay.compareTo(maxDelay) < 0; index++) {
            if (delay.compareTo(maxDelay.dividedBy(2)) >= 0) {
                return maxDelay;
            }
            delay = delay.multipliedBy(2);
        }
        return delay.compareTo(maxDelay) > 0 ? maxDelay : delay;
    }
}
