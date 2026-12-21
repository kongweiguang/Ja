/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.approval;

import java.util.Objects;

/**
 * Lifecycle status of one approval request; only {@link #PENDING} remains open.
 *
 * @author kongweiguang
 */
public enum ApprovalStatus {
    /** Waiting for a human decision or server-side expiration. */
    PENDING,
    /** Approved for execution in the resumed frozen batch. */
    APPROVED,
    /** Denied by a human and converted into an explicit error tool result. */
    DENIED,
    /** Expired by the runtime clock and converted into an error tool result. */
    EXPIRED,
    /** Cancelled because the owning batch or session was aborted. */
    CANCELLED;

    /** Returns whether this status is final and can no longer receive a decision. */
    public boolean isTerminal() {
        return this != PENDING;
    }

    /** Maps a recorded decision to its corresponding terminal approval status. */
    public static ApprovalStatus fromDecision(ApprovalDecision decision) {
        Objects.requireNonNull(decision, "decision");
        return switch (decision) {
            case APPROVE -> APPROVED;
            case DENY -> DENIED;
            case EXPIRED -> EXPIRED;
        };
    }
}
