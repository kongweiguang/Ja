/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.governance;

import io.github.kongweiguang.ja.ai.error.JaException;
import java.util.Objects;

/**
 * Atomic pre-execution budget reservation held before a model or tool invocation settles.
 *
 * <p>Parallel dispatches reserve worst-case capacity up front using a stable {@code reservationId}
 * so settlement, release, or unknown-usage marking can reconcile each flight exactly once.
 *
 * @author kongweiguang
 * @param reservationId stable non-blank identifier for this reservation
 * @param reservedInputTokens reserved input token count
 * @param reservedOutputTokens reserved output token count
 * @param reservedModelCalls reserved model invocation count
 * @param reservedToolCalls reserved tool invocation count
 * @param reservedCost optional estimated worst-case monetary cost held by this reservation
 */
public record BudgetReservation(
        String reservationId,
        long reservedInputTokens,
        long reservedOutputTokens,
        int reservedModelCalls,
        int reservedToolCalls,
        MoneyAmount reservedCost) {
    /** Creates a reservation without an estimated monetary cost reservation. */
    public BudgetReservation(
            String reservationId,
            long reservedInputTokens,
            long reservedOutputTokens,
            int reservedModelCalls,
            int reservedToolCalls) {
        this(
                reservationId,
                reservedInputTokens,
                reservedOutputTokens,
                reservedModelCalls,
                reservedToolCalls,
                null);
    }

    /** Rejects blank identifiers and negative reservation quantities. */
    public BudgetReservation {
        Objects.requireNonNull(reservationId, "reservationId");
        if (reservationId.isBlank()) {
            throw JaException.invalidArgument("reservationId cannot be blank");
        }
        if (reservedInputTokens < 0L) {
            throw JaException.invalidArgument("reservedInputTokens cannot be negative");
        }
        if (reservedOutputTokens < 0L) {
            throw JaException.invalidArgument("reservedOutputTokens cannot be negative");
        }
        if (reservedModelCalls < 0) {
            throw JaException.invalidArgument("reservedModelCalls cannot be negative");
        }
        if (reservedToolCalls < 0) {
            throw JaException.invalidArgument("reservedToolCalls cannot be negative");
        }
        if (reservedCost != null && reservedCost.amount().signum() < 0) {
            throw JaException.invalidArgument("reservedCost cannot be negative");
        }
    }
}
