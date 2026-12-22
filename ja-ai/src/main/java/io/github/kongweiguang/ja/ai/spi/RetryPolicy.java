/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.spi;

import io.github.kongweiguang.ja.ai.error.JaException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.DoubleSupplier;

/**
 * Retry strategy with a hard boundary against replaying any stream that emitted visible content.
 *
 * @author kongweiguang
 */
public interface RetryPolicy {
    /** Default upper bound for honoring server-requested {@code Retry-After} waits. */
    Duration DEFAULT_MAX_RETRY_AFTER_WAIT = Duration.ofSeconds(30);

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

        @Override
        public RetryDecision evaluate(RetryContext context) {
            Objects.requireNonNull(context, "context");
            return RetryDecision.stop();
        }
    };

    /** Returns the shared no-retry policy. */
    static RetryPolicy none() {
        return NONE;
    }

    /**
     * Creates capped exponential backoff without jitter; {@code maxAttempts} includes the initial
     * request.
     *
     * <p>A server retry-after hint wins over computed backoff up to the default wait bound
     * ({@code max(maxDelay, 30s)}). Unknown exception types and explicit non-retryable failures are
     * rejected, and visible output always wins over every other rule.
     */
    static RetryPolicy exponential(
            int maxAttempts, Duration initialDelay, Duration maxDelay) {
        Objects.requireNonNull(maxDelay, "maxDelay");
        Duration defaultMaxRetryAfterWait = maxDelay.compareTo(DEFAULT_MAX_RETRY_AFTER_WAIT) > 0
                ? maxDelay
                : DEFAULT_MAX_RETRY_AFTER_WAIT;
        return exponential(maxAttempts, initialDelay, maxDelay, defaultMaxRetryAfterWait, 0.0, null);
    }

    /**
     * Creates capped exponential backoff with an explicit {@code Retry-After} ceiling, optional
     * multiplicative jitter, and an injectable random source for deterministic tests.
     *
     * <p>Server {@code Retry-After} delays are never jittered or truncated downward: if the server
     * asks to wait longer than {@code maxRetryAfterWait} or {@link RetryContext#remainingDeadline()},
     * this policy stops retrying instead of retrying early.
     *
     * @param maxAttempts total attempts including the initial request (must be positive)
     * @param initialDelay initial backoff delay (non-negative, {@code <= maxDelay})
     * @param maxDelay maximum computed backoff delay (non-negative)
     * @param maxRetryAfterWait maximum server {@code Retry-After} wait tolerated (non-negative)
     * @param jitterFactor multiplicative jitter fraction in {@code [0.0, 1.0]}
     * @param randomSource optional uniform random source in {@code [0.0, 1.0]}
     */
    static RetryPolicy exponential(
            int maxAttempts,
            Duration initialDelay,
            Duration maxDelay,
            Duration maxRetryAfterWait,
            double jitterFactor,
            DoubleSupplier randomSource) {
        if (maxAttempts <= 0) {
            throw JaException.invalidArgument("maxAttempts must be positive");
        }
        Objects.requireNonNull(initialDelay, "initialDelay");
        Objects.requireNonNull(maxDelay, "maxDelay");
        Objects.requireNonNull(maxRetryAfterWait, "maxRetryAfterWait");
        if (initialDelay.isNegative() || maxDelay.isNegative() || initialDelay.compareTo(maxDelay) > 0) {
            throw JaException.invalidArgument("Retry delays must be non-negative and initial <= max");
        }
        if (maxRetryAfterWait.isNegative()) {
            throw JaException.invalidArgument("maxRetryAfterWait must not be negative");
        }
        if (!Double.isFinite(jitterFactor) || jitterFactor < 0.0 || jitterFactor > 1.0) {
            throw JaException.invalidArgument("jitterFactor must be finite and within [0.0, 1.0]");
        }
        DoubleSupplier source = randomSource == null
                ? () -> ThreadLocalRandom.current().nextDouble()
                : randomSource;
        return new RetryPolicy() {
            @Override
            public boolean shouldRetry(
                    int attempt, Throwable error, boolean hasEmittedVisibleOutput) {
                if (attempt < 1) {
                    throw JaException.invalidArgument("attempt is one-based");
                }
                if (hasEmittedVisibleOutput || attempt >= maxAttempts || !(error instanceof JaException jaError)) {
                    return false;
                }
                if (!jaError.retryable()) {
                    return false;
                }
                Duration retryAfter = normalizedRetryAfter(jaError);
                return retryAfter == null || retryAfter.compareTo(maxRetryAfterWait) <= 0;
            }

            @Override
            public Duration nextDelay(int attempt, Throwable error) {
                if (attempt < 1) {
                    throw JaException.invalidArgument("attempt is one-based");
                }
                if (error instanceof JaException jaError) {
                    Duration retryAfter = normalizedRetryAfter(jaError);
                    if (retryAfter != null) {
                        return retryAfter;
                    }
                }
                return applyJitter(cappedDelay(attempt, initialDelay, maxDelay), jitterFactor, source);
            }

            @Override
            public RetryDecision evaluate(RetryContext context) {
                Objects.requireNonNull(context, "context");
                if (context.hasEmittedVisibleOutput()
                        || context.attempt() >= maxAttempts
                        || !(context.error() instanceof JaException jaError)
                        || !jaError.retryable()) {
                    return RetryDecision.stop();
                }
                Duration remaining = context.remainingDeadline();
                if (remaining != null && (remaining.isNegative() || remaining.isZero())) {
                    return RetryDecision.stop();
                }
                Duration retryAfter = normalizedRetryAfter(jaError);
                Duration delay;
                if (retryAfter != null) {
                    if (retryAfter.compareTo(maxRetryAfterWait) > 0) {
                        return RetryDecision.stop();
                    }
                    delay = retryAfter;
                } else {
                    delay = applyJitter(
                            cappedDelay(context.attempt(), initialDelay, maxDelay), jitterFactor, source);
                }
                if (remaining != null && delay.compareTo(remaining) > 0) {
                    return RetryDecision.stop();
                }
                return RetryDecision.retryAfter(delay);
            }
        };
    }

    /**
     * Evaluates whether to retry and how long to wait in a single cohesive decision.
     *
     * <p>The default delegates to {@link #shouldRetry(int, Throwable, boolean)} and
     * {@link #nextDelay(int, Throwable)} for compatibility with existing implementations while
     * enforcing any supplied {@link RetryContext#remainingDeadline()}.
     */
    default RetryDecision evaluate(RetryContext context) {
        Objects.requireNonNull(context, "context");
        if (!shouldRetry(context.attempt(), context.error(), context.hasEmittedVisibleOutput())) {
            return RetryDecision.stop();
        }
        Duration delay = nextDelay(context.attempt(), context.error());
        if (delay == null || delay.isNegative()) {
            delay = Duration.ZERO;
        }
        Duration remaining = context.remainingDeadline();
        if (remaining != null
                && (remaining.isNegative() || remaining.isZero() || delay.compareTo(remaining) > 0)) {
            return RetryDecision.stop();
        }
        return RetryDecision.retryAfter(delay);
    }

    /** Returns whether another attempt is allowed after the supplied one-based failed attempt. */
    boolean shouldRetry(int attempt, Throwable error, boolean hasEmittedVisibleOutput);

    /** Returns the delay before the next attempt. */
    Duration nextDelay(int attempt, Throwable error);

    /** Normalizes any negative server Retry-After hint to zero without truncating positive values. */
    private static Duration normalizedRetryAfter(JaException error) {
        Duration retryAfter = error.retryAfter();
        if (retryAfter == null) {
            return null;
        }
        return retryAfter.isNegative() ? Duration.ZERO : retryAfter;
    }

    /** Applies bounded multiplicative jitter in {@code [base * (1 - jitterFactor), base]}. */
    private static Duration applyJitter(
            Duration base, double jitterFactor, DoubleSupplier randomSource) {
        if (jitterFactor == 0.0 || base.isZero()) {
            return base;
        }
        double raw = randomSource.getAsDouble();
        double sample = Double.isNaN(raw) ? 0.0 : Math.min(1.0, Math.max(0.0, raw));
        BigDecimal multiplier = BigDecimal.ONE.subtract(
                BigDecimal.valueOf(jitterFactor).multiply(BigDecimal.valueOf(sample)));
        BigDecimal totalSeconds = BigDecimal.valueOf(base.getSeconds())
                .add(BigDecimal.valueOf(base.getNano(), 9))
                .multiply(multiplier);
        long seconds = totalSeconds.longValue();
        int nanos = totalSeconds.subtract(BigDecimal.valueOf(seconds))
                .movePointRight(9)
                .setScale(0, RoundingMode.HALF_UP)
                .intValue();
        return Duration.ofSeconds(seconds, nanos);
    }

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
