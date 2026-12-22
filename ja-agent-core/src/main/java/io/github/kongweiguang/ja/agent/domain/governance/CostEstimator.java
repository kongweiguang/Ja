/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.governance;

import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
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

    /** Returns a no-op estimator that always reports pricing as unavailable. */
    static CostEstimator none() {
        return (model, usage) -> Optional.empty();
    }
}
