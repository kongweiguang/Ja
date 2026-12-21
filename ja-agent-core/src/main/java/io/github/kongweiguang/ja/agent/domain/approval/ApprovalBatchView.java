/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.approval;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Safe client-facing snapshot of one approval batch with immutable approval views.
 *
 * @author kongweiguang
 * @param batchId frozen batch identity
 * @param runId owning run identity
 * @param batchVersion optimistic-lock version incremented by decisions and claims
 * @param expectedSessionVersion session version expected by the frozen batch
 * @param approvals immutable approval views in original call order
 * @param serverTime server clock snapshot truncated to milliseconds
 */
public record ApprovalBatchView(
        String batchId,
        String runId,
        long batchVersion,
        long expectedSessionVersion,
        List<ApprovalView> approvals,
        Instant serverTime) {
    /** Takes a defensive approval list snapshot and validates identities and timestamps. */
    public ApprovalBatchView {
        batchId = ApprovalValidation.requireId(batchId, "batchId");
        runId = ApprovalValidation.requireId(runId, "runId");
        ApprovalValidation.requireNonNegative(batchVersion, "batchVersion");
        ApprovalValidation.requireNonNegative(expectedSessionVersion, "expectedSessionVersion");
        Objects.requireNonNull(approvals, "approvals");
        approvals = List.copyOf(approvals);
        serverTime = ApprovalValidation.toMillis(serverTime, "serverTime");
    }
}
