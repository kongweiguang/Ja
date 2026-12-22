/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.execution;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import java.util.Objects;

/**
 * Six-phase durable progression executed by the unified {@code RunEngine.advance()} state machine.
 *
 * <p>Transitions are encoded on the enum itself so callers cannot silently skip
 * {@link #FINALIZE_TURN} or re-enter execution after {@link #FINALIZE_RUN}. Self-transitions are
 * permitted to support idempotent checkpoint writes within an active phase.
 *
 * @author kongweiguang
 */
public enum ExecutionPhase {
    /** Drains eligible queues, plans the turn request, reserves budget, and compacts if needed. */
    PREPARE_TURN,
    /** Dispatches the planned model request and atomically persists the resulting assistant entry. */
    CALL_MODEL,
    /** Runs full-batch preflight checks and freezes tool intents and any suspension batch. */
    PREPARE_TOOLS,
    /** Executes tool intents under stable execution keys and commits results in original order. */
    EXECUTE_TOOLS,
    /** Evaluates hooks, return-direct tools, output validation, corrections, and queue drains. */
    FINALIZE_TURN,
    /** Commits the terminal run outcome, settles resources, and releases the session slot. */
    FINALIZE_RUN;

    /**
     * Returns whether advancing from this phase to {@code target} is legal.
     *
     * <p>Self-transitions are allowed because retries or incremental updates inside a phase may
     * rewrite the current checkpoint without changing phase.
     *
     * @param target destination phase
     * @return {@code true} if the transition is permitted
     */
    public boolean canTransitionTo(ExecutionPhase target) {
        Objects.requireNonNull(target, "target");
        if (this == target) {
            return true;
        }
        return switch (this) {
            case PREPARE_TURN -> target == CALL_MODEL || target == FINALIZE_RUN;
            case CALL_MODEL -> target == PREPARE_TOOLS
                    || target == FINALIZE_TURN
                    || target == PREPARE_TURN
                    || target == FINALIZE_RUN;
            case PREPARE_TOOLS -> target == EXECUTE_TOOLS
                    || target == FINALIZE_TURN
                    || target == FINALIZE_RUN;
            case EXECUTE_TOOLS -> target == FINALIZE_TURN || target == FINALIZE_RUN;
            case FINALIZE_TURN -> target == PREPARE_TURN || target == FINALIZE_RUN;
            case FINALIZE_RUN -> false;
            default -> false;
        };
    }

    /**
     * Validates and returns {@code target}, failing fast on illegal phase progression.
     *
     * @param target destination phase
     * @return validated target phase
     */
    public ExecutionPhase transitionTo(ExecutionPhase target) {
        if (!canTransitionTo(target)) {
            throw JaException.internalError(
                    "Illegal execution phase transition: " + this + " -> " + target, null);
        }
        return target;
    }
}
