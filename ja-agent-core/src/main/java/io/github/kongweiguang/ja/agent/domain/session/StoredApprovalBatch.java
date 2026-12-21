/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.session;

import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalView;
import io.github.kongweiguang.ja.agent.domain.approval.SuspendedToolBatch;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;

/**
 * Durable approval-batch record pairing the frozen batch with its lifecycle state and client views.
 *
 * <p>The batch version is independent from the owning session version so recording one decision
 * only increments the batch version instead of invalidating other pending decisions.
 *
 * @author kongweiguang
 * @param batch immutable frozen tool batch
 * @param state current batch lifecycle state
 * @param batchVersion optimistic-lock version incremented by every batch mutation
 * @param approvals immutable approval views in original call order
 * @param claimId unique execution owner while the batch is executing, nullable otherwise
 * @param leaseExpiresAt durable renewable execution lease deadline, nullable outside execution
 */
public record StoredApprovalBatch(
        SuspendedToolBatch batch,
        ApprovalBatchStatus state,
        long batchVersion,
        List<ApprovalView> approvals,
        String claimId,
        Instant leaseExpiresAt) {
    /** Defensively copies approval views and validates required identity and version fields. */
    public StoredApprovalBatch {
        batch = Objects.requireNonNull(batch, "batch");
        state = Objects.requireNonNull(state, "state");
        if (batchVersion < 0) {
            throw new IllegalArgumentException("batchVersion cannot be negative");
        }
        approvals = List.copyOf(Objects.requireNonNull(approvals, "approvals"));
        if (claimId != null && claimId.isBlank()) {
            throw new IllegalArgumentException("claimId cannot be blank");
        }
        if (leaseExpiresAt != null) {
            leaseExpiresAt = leaseExpiresAt.truncatedTo(ChronoUnit.MILLIS);
        }
    }

    /** Retains the original constructor for legacy records without a renewable lease. */
    public StoredApprovalBatch(
            SuspendedToolBatch batch,
            ApprovalBatchStatus state,
            long batchVersion,
            List<ApprovalView> approvals,
            String claimId) {
        this(batch, state, batchVersion, approvals, claimId, null);
    }
}
