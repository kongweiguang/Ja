/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.approval;

import java.time.Instant;
import java.util.Objects;

/**
 * Immutable recorded outcome of one approval request with the authenticated decision owner.
 *
 * @author kongweiguang
 * @param approvalId answered approval request identity
 * @param decision final recorded decision
 * @param decidedBy authenticated business identity or trusted runtime authority
 * @param reason optional decision explanation normalized to an empty string when absent
 * @param decidedAt decision time truncated to milliseconds
 */
public record ApprovalResolution(
        String approvalId,
        ApprovalDecision decision,
        String decidedBy,
        String reason,
        Instant decidedAt) {
    /** Validates identity, decision ownership, reason normalization, and timestamp precision. */
    public ApprovalResolution {
        approvalId = ApprovalValidation.requireId(approvalId, "approvalId");
        decision = Objects.requireNonNull(decision, "decision");
        decidedBy = ApprovalValidation.requireId(decidedBy, "decidedBy");
        reason = ApprovalValidation.normalizeReason(reason);
        decidedAt = ApprovalValidation.toMillis(decidedAt, "decidedAt");
    }
}
