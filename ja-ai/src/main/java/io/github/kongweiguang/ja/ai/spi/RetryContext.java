/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.spi;

import io.github.kongweiguang.ja.ai.error.JaException;
import java.time.Duration;
import java.time.Instant;

/**
 * Immutable input for a single {@link RetryPolicy#evaluate(RetryContext)} decision.
 *
 * @author kongweiguang
 * @param attempt one-based index of the failed attempt
 * @param error failure produced by the attempt
 * @param hasEmittedVisibleOutput whether any visible output was already emitted
 * @param remainingDeadline remaining run deadline budget, or {@code null} when unbounded
 * @param now evaluation timestamp used for deterministic policy checks
 */
public record RetryContext(
        int attempt,
        Throwable error,
        boolean hasEmittedVisibleOutput,
        Duration remainingDeadline,
        Instant now) {
    /** Validates that attempt numbering is one-based and defaults a null timestamp to epoch. */
    public RetryContext {
        if (attempt < 1) {
            throw JaException.invalidArgument("attempt is one-based");
        }
        if (now == null) {
            now = Instant.EPOCH;
        }
    }
}
