/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.spi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.error.JaException;
import java.time.Duration;
import org.junit.jupiter.api.Test;

/**
 * Correctness and boundary tests for retry eligibility, server hints, and capped backoff.
 *
 * @author kongweiguang
 */
class RetryPolicyTest {
    /** Verifies visible output is an absolute no-replay boundary even with a server retry hint. */
    @Test
    void visibleOutputAlwaysPreventsRetry() {
        RetryPolicy policy = RetryPolicy.exponential(
                5, Duration.ofMillis(10), Duration.ofSeconds(1));
        JaException error = JaException.rateLimited("limited", 429, Duration.ZERO);

        assertFalse(policy.shouldRetry(1, error, true));
    }

    /** Verifies attempt bounds, explicit retryability, and unknown failure conservatism. */
    @Test
    void enforcesAttemptAndErrorEligibility() {
        RetryPolicy policy = RetryPolicy.exponential(
                2, Duration.ofMillis(10), Duration.ofSeconds(1));
        JaException retryable = JaException.providerError("temporary", true, 500, null);

        assertTrue(policy.shouldRetry(1, retryable, false));
        assertFalse(policy.shouldRetry(2, retryable, false));
        assertFalse(policy.shouldRetry(1, JaException.protocolError("bad"), false));
        assertFalse(policy.shouldRetry(1, JaException.contextLengthExceeded("too long", 400, null), false));
        assertFalse(policy.shouldRetry(1, JaException.requestTooLarge("too large", 413, null), false));
        assertFalse(policy.shouldRetry(1, JaException.contextBudgetExceeded("budget exceeded"), false));
        assertFalse(policy.shouldRetry(1, new IllegalStateException("unknown"), false));
        assertFalse(RetryPolicy.none().shouldRetry(1, retryable, false));
    }

    /** Verifies retry-after priority and exponential cap without overflow. */
    @Test
    void honorsRetryAfterAndCapsExponentialDelay() {
        RetryPolicy policy = RetryPolicy.exponential(
                100, Duration.ofMillis(100), Duration.ofMillis(500));
        JaException hinted = JaException.rateLimited("limited", 429, Duration.ofMillis(50));

        assertEquals(Duration.ofMillis(50), policy.nextDelay(1, hinted));
        assertEquals(Duration.ofMillis(100), policy.nextDelay(1, hintedWithoutHint()));
        assertEquals(Duration.ofMillis(200), policy.nextDelay(2, hintedWithoutHint()));
        assertEquals(Duration.ofMillis(500), policy.nextDelay(100, hintedWithoutHint()));
        assertEquals(Duration.ZERO, RetryPolicy.none().nextDelay(1, hinted));
    }

    /** Verifies deterministic multiplicative jitter with an injected random source. */
    @Test
    void evaluateAppliesDeterministicJitter() {
        RetryPolicy lowSample = RetryPolicy.exponential(
                3, Duration.ofMillis(100), Duration.ofSeconds(1), Duration.ofSeconds(30), 0.5, () -> 0.0);
        RetryPolicy midSample = RetryPolicy.exponential(
                3, Duration.ofMillis(100), Duration.ofSeconds(1), Duration.ofSeconds(30), 0.5, () -> 0.5);
        RetryPolicy highSample = RetryPolicy.exponential(
                3, Duration.ofMillis(100), Duration.ofSeconds(1), Duration.ofSeconds(30), 0.5, () -> 1.0);
        RetryPolicy nanSample = RetryPolicy.exponential(
                3, Duration.ofMillis(100), Duration.ofSeconds(1), Duration.ofSeconds(30), 0.5, () -> Double.NaN);

        RetryContext context = new RetryContext(1, hintedWithoutHint(), false, Duration.ofSeconds(10), null);
        assertEquals(RetryDecision.retryAfter(Duration.ofMillis(100)), lowSample.evaluate(context));
        assertEquals(RetryDecision.retryAfter(Duration.ofMillis(75)), midSample.evaluate(context));
        assertEquals(RetryDecision.retryAfter(Duration.ofMillis(50)), highSample.evaluate(context));
        assertEquals(RetryDecision.retryAfter(Duration.ofMillis(100)), nanSample.evaluate(context));
    }

    /** Verifies server Retry-After is respected exactly or rejected instead of retrying early. */
    @Test
    void evaluateEnforcesRetryAfterCeilingAndDeadlineWithoutJitteringDownward() {
        RetryPolicy policy = RetryPolicy.exponential(
                3, Duration.ofMillis(100), Duration.ofSeconds(1), Duration.ofSeconds(5), 1.0, () -> 1.0);

        JaException withinBounds = JaException.rateLimited("limited", 429, Duration.ofSeconds(4));
        RetryDecision allowed = policy.evaluate(
                new RetryContext(1, withinBounds, false, Duration.ofSeconds(10), null));
        assertTrue(allowed.retry());
        assertEquals(Duration.ofSeconds(4), allowed.delay());

        JaException exceedsWaitCap = JaException.rateLimited("limited", 429, Duration.ofSeconds(6));
        assertFalse(policy.evaluate(
                new RetryContext(1, exceedsWaitCap, false, Duration.ofSeconds(60), null)).retry());

        assertFalse(policy.evaluate(
                new RetryContext(1, withinBounds, false, Duration.ofSeconds(3), null)).retry());

        assertFalse(policy.evaluate(
                new RetryContext(1, withinBounds, false, Duration.ZERO, null)).retry());
        assertFalse(policy.evaluate(
                new RetryContext(1, withinBounds, false, Duration.ofMillis(-1), null)).retry());

        assertFalse(policy.evaluate(
                new RetryContext(1, withinBounds, true, Duration.ofSeconds(10), null)).retry());
    }

    /** Creates a retryable error without a server delay hint. */
    private static JaException hintedWithoutHint() {
        return JaException.providerError("temporary", true, 500, null);
    }
}
