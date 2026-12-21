/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.approval;

import java.util.Objects;

/**
 * Safe approval view pairing one request with its current status and optional final resolution.
 *
 * <p>Pending and cancelled requests may have no resolution; approved, denied, and expired requests
 * must carry the resolution that produced their terminal status.
 *
 * @author kongweiguang
 * @param request immutable approval request
 * @param status current lifecycle status
 * @param resolution recorded resolution, nullable only for pending or cancelled requests
 */
public record ApprovalView(
        ApprovalRequest request,
        ApprovalStatus status,
        ApprovalResolution resolution) {
    /** Validates status ownership and the mandatory resolution invariant for decided requests. */
    public ApprovalView {
        request = Objects.requireNonNull(request, "request");
        status = Objects.requireNonNull(status, "status");
        if (status != ApprovalStatus.PENDING && status != ApprovalStatus.CANCELLED) {
            Objects.requireNonNull(resolution, "resolution");
        }
        if (resolution != null) {
            if (!resolution.approvalId().equals(request.approvalId())) {
                throw new IllegalArgumentException(
                        "resolution approvalId must match request approvalId");
            }
            if (status != ApprovalStatus.PENDING
                    && status != ApprovalStatus.CANCELLED
                    && status != ApprovalStatus.fromDecision(resolution.decision())) {
                throw new IllegalArgumentException(
                        "resolution decision does not match approval status");
            }
        }
    }
}
