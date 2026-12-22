/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.profile;

import io.github.kongweiguang.ja.agent.governance.BudgetReservation;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.model.ModelRef;

/**
 * Port invoked by request planning and execution to reserve run budget atomically before a model
 * or tool dispatch without coupling callers to governance internals.
 *
 * <p>Splitting model reservations from tool reservations ensures pricing policies always receive
 * the concrete routed {@link ModelRef} before an outbound model call is allowed to proceed.
 *
 * @author kongweiguang
 */
public interface BudgetReserver {
    /**
     * Reserves token, call, and pricing-policy capacity for one outbound model invocation.
     *
     * @param model concrete routed model reference being dispatched
     * @param estimatedInputTokens metered effective input token count
     * @param maxOutputTokens upper-bound or reserved output token count
     * @return immutable reservation handle to settle, release, or mark unknown after execution
     */
    BudgetReservation reserveModel(
            ModelRef model, long estimatedInputTokens, long maxOutputTokens);

    /**
     * Reserves invocation capacity for a batch of tool calls.
     *
     * @param toolCalls number of tool calls to reserve
     * @return immutable reservation handle to settle, release, or mark unknown after execution
     */
    BudgetReservation reserveTools(int toolCalls);

    /**
     * Legacy model-agnostic reservation hook retained solely for transitional tool-only callers.
     *
     * <p>Model and token reservations are rejected explicitly because enforcing
     * {@code CostPolicy.REQUIRE_PRICING} requires a concrete {@link ModelRef}.
     *
     * @deprecated Use {@link #reserveModel(ModelRef, long, long)} or {@link #reserveTools(int)}.
     */
    @Deprecated(forRemoval = false)
    default BudgetReservation reserve(
            long estimatedInputTokens,
            long estimatedOutputTokens,
            int modelCalls,
            int toolCalls) {
        if (modelCalls > 0 || estimatedInputTokens > 0L || estimatedOutputTokens > 0L) {
            throw JaException.invalidArgument(
                    "Model and token reservations must use reserveModel(ModelRef, long, long)");
        }
        return reserveTools(toolCalls);
    }
}
