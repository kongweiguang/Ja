/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.approval;

import java.time.Duration;
import java.util.Objects;

/**
 * Immutable approval runtime policy controlling request lifetime, argument projection, and revision
 * identity used to invalidate stale approvals after policy changes.
 *
 * @author kongweiguang
 * @param timeout positive lifetime applied to newly created approval requests
 * @param argumentProjector projector producing safe argument summaries
 * @param policyRevision persisted policy revision used in frozen-batch validation
 */
public record ApprovalPolicy(
        Duration timeout,
        ApprovalArgumentProjector argumentProjector,
        String policyRevision) {
    /** Validates a positive timeout, projector port, and bounded revision identity. */
    public ApprovalPolicy {
        Objects.requireNonNull(timeout, "timeout");
        if (timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("timeout must be positive");
        }
        Objects.requireNonNull(argumentProjector, "argumentProjector");
        policyRevision = ApprovalValidation.requireId(policyRevision, "policyRevision");
    }

    /** Returns the default 24-hour policy using the strict metadata-only argument projector. */
    public static ApprovalPolicy defaults() {
        return new ApprovalPolicy(
                Duration.ofHours(24),
                DefaultApprovalArgumentProjector.strictDefault(),
                "v1");
    }
}
