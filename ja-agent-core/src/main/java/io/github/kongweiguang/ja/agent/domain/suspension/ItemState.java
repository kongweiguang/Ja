/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.suspension;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import java.util.Objects;

/**
 * Lifecycle state of an individual {@link SuspensionItem}; only {@link #PENDING} remains open.
 *
 * @author kongweiguang
 */
public enum ItemState {
    /** Waiting for a human answer, runtime expiration, or child-run completion. */
    PENDING,
    /** Answered positively (approved, user input supplied, or child wait satisfied). */
    ANSWERED,
    /** Explicitly denied by the operator. */
    DENIED,
    /** Closed by the runtime clock before a timely response arrived. */
    EXPIRED,
    /** Closed because the owning batch or run was cancelled. */
    CANCELLED;

    /** Returns whether this item has reached a final resolved state. */
    public boolean isResolved() {
        return this != PENDING;
    }

    /** Returns whether transitioning to {@code target} is legal from this state. */
    public boolean canTransitionTo(ItemState target) {
        Objects.requireNonNull(target, "target");
        if (this == target) {
            return true;
        }
        return switch (this) {
            case PENDING -> target != PENDING;
            case ANSWERED, DENIED, EXPIRED, CANCELLED -> false;
            default -> false;
        };
    }

    /** Validates and returns the target state, rejecting illegal transitions from resolved items. */
    public ItemState transitionTo(ItemState target) {
        if (!canTransitionTo(target)) {
            throw JaException.internalError(
                    "Illegal suspension item state transition: " + this + " -> " + target, null);
        }
        return target;
    }
}
