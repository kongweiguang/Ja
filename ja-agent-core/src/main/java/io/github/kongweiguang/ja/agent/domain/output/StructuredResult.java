/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.output;

import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.ai.domain.error.JaException;

/**
 * Terminal structured-output outcome pairing the run result with its validated value.
 *
 * <p>Only completed runs may carry a value and strategy provenance; failed and cancelled runs keep
 * {@code value == null} so callers cannot mistake partial or invalid output for an accepted answer.
 *
 * @author kongweiguang
 * @param agentResult underlying terminal run result
 * @param value validated value, present only for completed runs
 * @param correctionAttempts number of correction attempts consumed
 * @param strategyUsed strategy that produced the accepted value, present for completed runs
 * @param <T> validated result type
 */
public record StructuredResult<T>(
        AgentResult<?> agentResult,
        T value,
        int correctionAttempts,
        OutputStrategyMode strategyUsed) {
    /** Enforces the completed/non-completed value and strategy invariants at construction. */
    public StructuredResult {
        if (agentResult == null) {
            throw JaException.invalidArgument("structured result agentResult is required");
        }
        if (correctionAttempts < 0) {
            throw JaException.invalidArgument("correctionAttempts must not be negative");
        }
        if (agentResult.state() == RunState.COMPLETED) {
            if (value == null) {
                throw JaException.invalidArgument(
                        "completed structured result requires a non-null value");
            }
            if (strategyUsed == null) {
                throw JaException.invalidArgument(
                        "completed structured result requires strategyUsed");
            }
        } else if (value != null) {
            throw JaException.invalidArgument(
                    "non-completed structured result must not carry a value");
        }
    }

    /**
     * Returns the validated value or throws a stable domain error explaining why none exists.
     *
     * @return validated structured value
     */
    public T requireValue() {
        if (value != null) {
            return value;
        }
        if (agentResult.state() == RunState.CANCELLED) {
            String reason = agentResult.failure() != null
                    ? agentResult.failure().getMessage()
                    : agentResult.terminationReason();
            throw JaException.cancelled(
                    reason == null || reason.isBlank()
                            ? "Structured run was cancelled"
                            : reason);
        }
        String detail = agentResult.failure() != null
                ? agentResult.failure().getMessage()
                : agentResult.terminationReason();
        throw JaException.outputValidationFailed(
                detail == null || detail.isBlank()
                        ? "Structured run did not produce a valid value"
                        : "Structured run did not produce a valid value: " + detail);
    }
}
