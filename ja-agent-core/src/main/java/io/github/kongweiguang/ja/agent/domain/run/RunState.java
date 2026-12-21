/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.run;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;

/**
 * Explicit run lifecycle with legal transitions encoded in the domain entity itself.
 *
 * @author kongweiguang
 */
public enum RunState {
    /** Input has been accepted and persisted but execution has not started. */
    ACCEPTED,
    /** A model or tool turn is actively executing. */
    RUNNING,
    /** A safe compaction boundary is being generated and appended. */
    COMPACTING,
    /** A frozen tool batch is persisted and awaiting human approval; execution resources are released. */
    WAITING_APPROVAL,
    /** Cancellation has been requested and open tool calls are being closed. */
    CANCEL_REQUESTED,
    /** The run reached a natural completed state. */
    COMPLETED,
    /** Cancellation completed after all visible tool calls were closed. */
    CANCELLED,
    /** An unexpected failure stopped automatic advancement. */
    FAILED;

    private static final Set<RunState> TERMINAL = EnumSet.of(COMPLETED, CANCELLED, FAILED);

    /** Returns whether this is a terminal state with no further transitions. */
    public boolean isTerminal() {
        return TERMINAL.contains(this);
    }

    /** Returns whether the requested transition is legal from this state. */
    public boolean canTransitionTo(RunState target) {
        Objects.requireNonNull(target, "target");
        if (this == target) {
            return true;
        }
        return switch (this) {
            case ACCEPTED -> target == RUNNING || target == CANCEL_REQUESTED
                    || target == CANCELLED || target == FAILED;
            case RUNNING -> target == COMPACTING || target == WAITING_APPROVAL
                    || target == CANCEL_REQUESTED || target == COMPLETED || target == FAILED;
            case COMPACTING -> target == RUNNING || target == CANCEL_REQUESTED || target == FAILED;
            case WAITING_APPROVAL -> target == RUNNING || target == CANCEL_REQUESTED || target == FAILED;
            case CANCEL_REQUESTED -> target == CANCELLED || target == FAILED;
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
