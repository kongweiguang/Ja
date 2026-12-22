/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.run;

import io.github.kongweiguang.ja.ai.error.JaException;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;

/**
 * Explicit run lifecycle with legal transitions encoded in the domain entity itself.
 *
 * <p>Compaction is modeled as an in-turn activity rather than a top-level run state, and all
 * durable wait reasons (approval, user input, child wait) converge into {@link #SUSPENDED}.
 *
 * @author kongweiguang
 */
public enum RunState {
    /** Input has been accepted and persisted but execution has not started. */
    ACCEPTED,
    /** A model or tool phase is actively executing under an execution fence. */
    RUNNING,
    /** A suspension batch is open and awaiting external resolution; thread and lease are released. */
    SUSPENDED,
    /** A side effect outcome could not be confirmed; automatic advancement is blocked. */
    OUTCOME_UNKNOWN,
    /** Cancellation has been requested and open side effects or tool calls are being closed. */
    CANCEL_REQUESTED,
    /** The run reached a natural completed terminal state. */
    COMPLETED,
    /** Cancellation completed after all visible tool calls were safely closed. */
    CANCELLED,
    /** A failure or operator termination ended automatic advancement. */
    FAILED;

    private static final Set<RunState> TERMINAL = EnumSet.of(COMPLETED, CANCELLED, FAILED);
    private static final Set<RunState> BLOCKED = EnumSet.of(SUSPENDED, OUTCOME_UNKNOWN);

    /** Returns whether this is a terminal state with no further outgoing transitions. */
    public boolean isTerminal() {
        return TERMINAL.contains(this);
    }

    /** Returns whether this non-terminal state blocks automatic execution until resolved. */
    public boolean isBlocked() {
        return BLOCKED.contains(this);
    }

    /** Returns whether the requested transition is legal from this state. */
    public boolean canTransitionTo(RunState target) {
        Objects.requireNonNull(target, "target");
        if (this == target) {
            return true;
        }
        return switch (this) {
            case ACCEPTED -> target == RUNNING
                    || target == CANCEL_REQUESTED
                    || target == CANCELLED
                    || target == FAILED;
            case RUNNING -> target == SUSPENDED
                    || target == OUTCOME_UNKNOWN
                    || target == CANCEL_REQUESTED
                    || target == COMPLETED
                    || target == FAILED;
            case SUSPENDED -> target == RUNNING
                    || target == CANCEL_REQUESTED
                    || target == CANCELLED
                    || target == FAILED;
            case OUTCOME_UNKNOWN -> target == RUNNING
                    || target == CANCEL_REQUESTED
                    || target == FAILED;
            case CANCEL_REQUESTED -> target == CANCELLED
                    || target == OUTCOME_UNKNOWN
                    || target == FAILED;
            case COMPLETED, CANCELLED, FAILED -> false;
            default -> false;
        };
    }

    /** Validates and returns the target state, rejecting silent lifecycle corruption. */
    public RunState transitionTo(RunState target) {
        if (!canTransitionTo(target)) {
            throw JaException.internalError(
                    "Illegal run state transition: " + this + " -> " + target, null);
        }
        return target;
    }
}
