/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.spi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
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

    /** Creates a retryable error without a server delay hint. */
    private static JaException hintedWithoutHint() {
        return JaException.providerError("temporary", true, 500, null);
    }
}
