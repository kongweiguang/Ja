/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import io.github.kongweiguang.ja.agent.domain.approval.ApprovalRequest;
import io.github.kongweiguang.ja.agent.domain.approval.FrozenToolCall;
import io.github.kongweiguang.ja.agent.domain.approval.RunContinuation;
import io.github.kongweiguang.ja.agent.domain.approval.SuspendedToolBatch;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Immutable result of preflighting a complete assistant tool-call batch before any tool executes.
 *
 * @author kongweiguang
 * @param batchId identity shared by all approval requests created for this frozen batch
 * @param calls frozen per-call plans in original assistant order
 * @param approvals non-empty approval requests when at least one call requires human approval
 * @param policyRevision approval policy revision captured during preflight
 */
record PreparedToolBatch(
        String batchId,
        List<FrozenToolCall> calls,
        List<ApprovalRequest> approvals,
        String policyRevision) {
    /** Takes defensive snapshots so workers and persistence observe one immutable plan. */
    PreparedToolBatch {
        Objects.requireNonNull(batchId, "batchId");
        calls = List.copyOf(Objects.requireNonNull(calls, "calls"));
        approvals = List.copyOf(Objects.requireNonNull(approvals, "approvals"));
        Objects.requireNonNull(policyRevision, "policyRevision");
    }

    /** Returns whether the batch must suspend before executing any call. */
    boolean requiresApproval() {
        return !approvals.isEmpty();
    }

    /**
     * Binds this preflight result to the committed assistant recovery point, rebasing every approval
     * request onto the exact committed session version and tip so optimistic locks stay aligned.
     *
     * @param sessionKey owning tenant-scoped session identity
     * @param assistantEntryId committed assistant history entry identity
     * @param expectedSessionVersion committed session version after the assistant entry append
     * @param expectedTipEntryId committed session tip after the assistant entry append
     * @param continuation immutable run continuation checkpoint
     * @param createdAt suspension checkpoint creation time
     * @return durable frozen batch ready for transactional persistence
     */
    SuspendedToolBatch toSuspendedBatch(
            SessionKey sessionKey,
            String assistantEntryId,
            long expectedSessionVersion,
            String expectedTipEntryId,
            RunContinuation continuation,
            Instant createdAt) {
        List<ApprovalRequest> rebound = approvals.stream()
                .map(request -> new ApprovalRequest(
                        request.approvalId(),
                        request.batchId(),
                        request.sessionKey(),
                        request.runId(),
                        request.turnIndex(),
                        request.callIndex(),
                        request.toolCallId(),
                        request.toolName(),
                        request.argumentSummary(),
                        request.reason(),
                        expectedSessionVersion,
                        expectedTipEntryId,
                        request.createdAt(),
                        request.expiresAt()))
                .toList();
        return new SuspendedToolBatch(
                batchId,
                sessionKey,
                assistantEntryId,
                expectedSessionVersion,
                expectedTipEntryId,
                policyRevision,
                continuation,
                calls,
                rebound,
                createdAt);
    }
}
