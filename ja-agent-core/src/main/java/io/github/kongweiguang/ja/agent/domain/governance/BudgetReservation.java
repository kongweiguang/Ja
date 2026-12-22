/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.governance;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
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
 */
public record BudgetReservation(
        String reservationId,
        long reservedInputTokens,
        long reservedOutputTokens,
        int reservedModelCalls,
        int reservedToolCalls) {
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
    }
}
