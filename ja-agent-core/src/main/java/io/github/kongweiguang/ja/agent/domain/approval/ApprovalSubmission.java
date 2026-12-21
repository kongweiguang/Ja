/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.approval;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import java.util.Objects;

/**
 * One caller-submitted approval decision carrying the optimistic-lock session version observed by
 * the caller; server-side expiration is intentionally rejected for human submissions.
 *
 * @author kongweiguang
 * @param approvalId approval request identity being answered
 * @param expectedSessionVersion session version expected by the submitter
 * @param decision requested final decision
 * @param reason optional human explanation normalized to an empty string when absent or blank
 */
public record ApprovalSubmission(
        String approvalId,
        long expectedSessionVersion,
        ApprovalDecision decision,
        String reason) {
    /** Validates the request identity, version, decision, and bounded optional reason. */
    public ApprovalSubmission {
        approvalId = ApprovalValidation.requireId(approvalId, "approvalId");
        ApprovalValidation.requireNonNegative(expectedSessionVersion, "expectedSessionVersion");
        decision = Objects.requireNonNull(decision, "decision");
        reason = ApprovalValidation.normalizeReason(reason);
    }

    /**
     * Rejects runtime-only {@code EXPIRED} decisions from untrusted human callers.
     *
     * @throws JaException when the submission attempts to set an expiration decision
     */
    public void validateUserDecision() {
        if (decision == ApprovalDecision.EXPIRED) {
            throw JaException.invalidArgument(
                    "Human approval submissions may only use APPROVE or DENY");
        }
    }
}
