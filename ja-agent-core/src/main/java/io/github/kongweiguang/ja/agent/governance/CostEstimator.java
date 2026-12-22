/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.governance;

import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.Usage;
import java.util.Objects;
import java.util.Optional;

/**
 * Estimates monetary cost for a concrete model route and provider usage breakdown.
 *
 * <p>Implementations receive the full {@link ModelRef} and {@link Usage} so pricing rules can
 * account for actual routed model identity and provider-specific cached-token semantics.
 *
 * @author kongweiguang
 */
@FunctionalInterface
public interface CostEstimator {
    /**
     * Computes an estimated cost when pricing data is available for the routed model.
     *
     * @param model resolved model reference actually invoked
     * @param usage reported token usage breakdown
     * @return estimated cost, or {@link Optional#empty()} when pricing is unavailable
     */
    Optional<MoneyAmount> estimate(ModelRef model, Usage usage);

    /**
     * Estimates worst-case cost for a model reservation using estimated input and max output tokens.
     *
     * <p>Saturates combined token count at {@link Long#MAX_VALUE} so adversarial estimates cannot
     * trigger arithmetic overflow before budget validation rejects the reservation.
     *
     * @param model concrete routed model reference
     * @param estimatedInputTokens non-negative estimated input token count
     * @param maxOutputTokens non-negative reserved output token count
     * @return estimated reservation cost, or {@link Optional#empty()} when pricing is unavailable
     */
    default Optional<MoneyAmount> estimateReservation(
            ModelRef model, long estimatedInputTokens, long maxOutputTokens) {
        Objects.requireNonNull(model, "model");
        if (estimatedInputTokens < 0L) {
            throw JaException.invalidArgument("estimatedInputTokens cannot be negative");
        }
        if (maxOutputTokens < 0L) {
            throw JaException.invalidArgument("maxOutputTokens cannot be negative");
        }
        long total = Long.MAX_VALUE - estimatedInputTokens < maxOutputTokens
                ? Long.MAX_VALUE
                : estimatedInputTokens + maxOutputTokens;
        return estimate(model, new Usage(estimatedInputTokens, maxOutputTokens, 0L, 0L, 0L, total));
    }

    /** Returns a no-op estimator that always reports pricing as unavailable. */
    static CostEstimator none() {
        return (model, usage) -> Optional.empty();
    }
}
