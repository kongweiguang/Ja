/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.governance;

/**
 * Explicit policy controlling how missing model pricing is handled during reservation and
 * settlement.
 *
 * <p>Modeling pricing strictness directly on {@link RunBudget} prevents runtime logic from
 * inferring policy from whether a {@link CostEstimator} happens to equal {@link CostEstimator#none()}.
 *
 * @author kongweiguang
 */
public enum CostPolicy {
    /** Records estimated cost when pricing is available and allows execution when pricing is absent. */
    TRACK_IF_AVAILABLE,
    /** Fails fast during reservation or settlement when pricing is unavailable for a routed model. */
    REQUIRE_PRICING
}
