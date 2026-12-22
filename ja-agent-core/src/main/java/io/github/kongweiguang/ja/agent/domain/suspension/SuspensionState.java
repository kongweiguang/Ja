/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.suspension;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;

/**
 * Lifecycle state of a persisted {@link SuspensionBatch}.
 *
 * @author kongweiguang
 */
public enum SuspensionState {
    /** At least one item is still pending and the run must remain suspended. */
    OPEN,
    /** All items are resolved and the batch is ready to be claimed and consumed by the run engine. */
    READY,
    /** The run engine has consumed the resolved batch and advanced past the suspension. */
    CONSUMED,
    /** The batch was aborted before consumption due to run cancellation or expiration closure. */
    CANCELLED;

    private static final Set<SuspensionState> TERMINAL = EnumSet.of(CONSUMED, CANCELLED);

    /** Returns whether this batch state is terminal and admits no further transitions. */
    public boolean isTerminal() {
        return TERMINAL.contains(this);
    }

    /**
     * Returns whether transitioning to {@code target} is valid from this state.
     *
     * <p>{@code READY -> CANCELLED} is permitted so a cancellation arriving after the final item
     * resolves but before the run engine claims the batch can abort cleanly.
     */
    public boolean canTransitionTo(SuspensionState target) {
        Objects.requireNonNull(target, "target");
        if (this == target) {
            return true;
        }
        return switch (this) {
            case OPEN -> target == READY || target == CANCELLED;
            case READY -> target == CONSUMED || target == CANCELLED;
            case CONSUMED, CANCELLED -> false;
            default -> false;
        };
    }

    /** Validates and returns the target state, failing fast on illegal lifecycle corruption. */
    public SuspensionState transitionTo(SuspensionState target) {
        if (!canTransitionTo(target)) {
            throw JaException.internalError(
                    "Illegal suspension state transition: " + this + " -> " + target, null);
        }
        return target;
    }
}
