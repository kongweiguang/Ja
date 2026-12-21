/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.session;

import io.github.kongweiguang.ja.agent.domain.approval.ApprovalResolution;
import io.github.kongweiguang.ja.agent.domain.approval.SuspendedToolBatch;
import java.util.List;
import java.util.Objects;

/**
 * Exclusive execution claim returned only to the single winner of a ready-batch claim.
 *
 * <p>Resolutions are ordered like the frozen batch approvals so tool execution can map every call
 * to its terminal human or runtime decision without re-reading mutable runtime state.
 *
 * @author kongweiguang
 * @param batchId claimed batch identity
 * @param claimId unique execution owner identity
 * @param batchVersion batch version after the claim transition
 * @param batch immutable frozen batch
 * @param resolutions immutable terminal resolutions in original approval order
 * @param executionOwnership durable run fencing token acquired with this claim, nullable for legacy claims
 */
public record ApprovalClaim(
        String batchId,
        String claimId,
        long batchVersion,
        SuspendedToolBatch batch,
        List<ApprovalResolution> resolutions,
        RunOwnership executionOwnership) {
    /** Validates claim ownership, version, and required frozen batch data. */
    public ApprovalClaim {
        batchId = requireText(batchId, "batchId");
        claimId = requireText(claimId, "claimId");
        if (batchVersion < 0) {
            throw new IllegalArgumentException("batchVersion cannot be negative");
        }
        batch = Objects.requireNonNull(batch, "batch");
        resolutions = List.copyOf(Objects.requireNonNull(resolutions, "resolutions"));
    }

    /** Retains the original constructor for synthetic legacy claims without run fencing. */
    public ApprovalClaim(
            String batchId,
            String claimId,
            long batchVersion,
            SuspendedToolBatch batch,
            List<ApprovalResolution> resolutions) {
        this(batchId, claimId, batchVersion, batch, resolutions, null);
    }

    /** Rejects missing or blank identity text. */
    private static String requireText(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isBlank()) {
            throw new IllegalArgumentException(name + " cannot be blank");
        }
        return value;
    }
}
