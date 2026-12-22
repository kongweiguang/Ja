/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.intent;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;

/**
 * Lifecycle state of a single persisted tool execution intent across preflight, execution, crash
 * recovery, and manual outcome resolution.
 *
 * @author kongweiguang
 */
public enum ToolIntentState {
    /** Preflight passed and the intent is frozen before any side effect may run. */
    PREPARED,
    /** Execution ownership has been recorded under a stable execution key. */
    RUNNING,
    /** The tool call completed and its result is durably confirmed. */
    SUCCEEDED,
    /** The tool call failed and its failure outcome is durably confirmed. */
    FAILED,
    /** Preflight or approval rejected the call before execution began. */
    REJECTED,
    /** The call was cancelled before execution began. */
    CANCELLED,
    /** Execution started but its side-effect outcome could not be confirmed automatically. */
    OUTCOME_UNKNOWN;

    private static final Set<ToolIntentState> TERMINAL =
            EnumSet.of(SUCCEEDED, FAILED, REJECTED, CANCELLED);

    /** Returns whether this state is terminal and admits no further transitions. */
    public boolean isTerminal() {
        return TERMINAL.contains(this);
    }

    /**
     * Returns whether transitioning from this state to {@code target} is legal.
     *
     * <p>Self-transitions are allowed so idempotent persistence steps can re-assert the current
     * state, while terminal states reject every transition to prevent silently overwriting
     * committed tool outcomes.
     */
    public boolean canTransitionTo(ToolIntentState target) {
        Objects.requireNonNull(target, "target");
        if (this == target) {
            return true;
        }
        return switch (this) {
            case PREPARED -> target == RUNNING
                    || target == REJECTED
                    || target == CANCELLED
                    || target == FAILED;
            case RUNNING -> target == SUCCEEDED
                    || target == FAILED
                    || target == OUTCOME_UNKNOWN;
            case OUTCOME_UNKNOWN -> target == SUCCEEDED
                    || target == FAILED
                    || target == PREPARED;
            case SUCCEEDED, FAILED, REJECTED, CANCELLED -> false;
            default -> false;
        };
    }

    /** Validates and returns {@code target}, failing fast on illegal lifecycle transitions. */
    public ToolIntentState transitionTo(ToolIntentState target) {
        if (!canTransitionTo(target)) {
            throw JaException.internalError(
                    "Illegal tool intent state transition: " + this + " -> " + target, null);
        }
        return target;
    }
}
