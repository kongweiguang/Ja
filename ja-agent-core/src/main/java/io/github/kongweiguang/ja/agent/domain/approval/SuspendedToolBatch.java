/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.approval;

import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Immutable durable recovery checkpoint for one suspended tool batch; all approvals belong to the
 * same batch and session and the continuation carries no live runtime objects.
 *
 * @author kongweiguang
 * @param batchId unique batch identity within the session
 * @param sessionKey tenant-scoped session identity owning the batch
 * @param assistantEntryId original assistant message history entry identity
 * @param expectedSessionVersion session version frozen when the assistant entry was committed
 * @param expectedTipEntryId session tip frozen when the assistant entry was committed
 * @param policyRevision approval policy revision used for this frozen batch
 * @param continuation immutable run continuation checkpoint
 * @param calls immutable frozen tool call plans in original assistant order
 * @param approvals immutable non-empty approval requests for this batch
 * @param createdAt checkpoint creation time truncated to milliseconds
 */
public record SuspendedToolBatch(
        String batchId,
        SessionKey sessionKey,
        String assistantEntryId,
        long expectedSessionVersion,
        String expectedTipEntryId,
        String policyRevision,
        RunContinuation continuation,
        List<FrozenToolCall> calls,
        List<ApprovalRequest> approvals,
        Instant createdAt) {
    /** Defensively copies plans, enforces ownership consistency, and requires at least one approval. */
    public SuspendedToolBatch {
        batchId = ApprovalValidation.requireId(batchId, "batchId");
        ApprovalValidation.requireSessionKey(sessionKey);
        assistantEntryId = ApprovalValidation.requireId(assistantEntryId, "assistantEntryId");
        ApprovalValidation.requireNonNegative(expectedSessionVersion, "expectedSessionVersion");
        expectedTipEntryId = ApprovalValidation.requireId(expectedTipEntryId, "expectedTipEntryId");
        policyRevision = ApprovalValidation.requireId(policyRevision, "policyRevision");
        continuation = Objects.requireNonNull(continuation, "continuation");
        Objects.requireNonNull(calls, "calls");
        calls = List.copyOf(calls);
        Objects.requireNonNull(approvals, "approvals");
        approvals = List.copyOf(approvals);
        if (approvals.isEmpty()) {
            throw new IllegalArgumentException("approvals cannot be empty");
        }
        for (ApprovalRequest approval : approvals) {
            if (!batchId.equals(approval.batchId())) {
                throw new IllegalArgumentException("approval batchId must match batchId");
            }
            if (!sessionKey.equals(approval.sessionKey())) {
                throw new IllegalArgumentException("approval sessionKey must match sessionKey");
            }
        }
        createdAt = ApprovalValidation.toMillis(createdAt, "createdAt");
    }
}
