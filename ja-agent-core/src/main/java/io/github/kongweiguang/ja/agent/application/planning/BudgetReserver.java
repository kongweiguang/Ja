/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application.planning;

import io.github.kongweiguang.ja.agent.domain.governance.BudgetReservation;

/**
 * Functional port invoked by {@link RequestPlanner} to reserve run budget atomically before a
 * planned model request is dispatched without coupling planning to governance internals.
 *
 * @author kongweiguang
 */
@FunctionalInterface
public interface BudgetReserver {
    /**
     * Reserves worst-case input/output token and call capacity for one outbound dispatch.
     *
     * @param estimatedInputTokens metered effective input token count
     * @param estimatedOutputTokens upper-bound or reserved output token count
     * @param modelCalls number of model calls to reserve
     * @param toolCalls number of tool calls to reserve
     * @return immutable reservation handle to settle, release, or mark unknown after execution
     */
    BudgetReservation reserve(
            long estimatedInputTokens,
            long estimatedOutputTokens,
            int modelCalls,
            int toolCalls);
}
