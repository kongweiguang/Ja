/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.approval;

import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import java.time.Instant;
import java.util.Objects;

/**
 * Immutable human approval request for one frozen tool call; argument summaries must already be
 * projected and sanitized before they enter this public domain object.
 *
 * @author kongweiguang
 * @param approvalId unique approval identity within the session
 * @param batchId owning frozen batch identity
 * @param sessionKey tenant-scoped session identity
 * @param runId owning run identity
 * @param turnIndex zero-based index of the assistant turn that requested the call
 * @param callIndex zero-based position of the call in the assistant tool-call batch
 * @param toolCallId provider tool-call identity
 * @param toolName declared tool name
 * @param argumentSummary safe projected argument summary, never raw secrets
 * @param reason explanation shown to the approver
 * @param expectedSessionVersion session version expected when the batch was frozen
 * @param expectedTipEntryId session tip expected when the batch was frozen
 * @param createdAt request creation time truncated to milliseconds
 * @param expiresAt fixed expiration time truncated to milliseconds
 */
public record ApprovalRequest(
        String approvalId,
        String batchId,
        SessionKey sessionKey,
        String runId,
        int turnIndex,
        int callIndex,
        String toolCallId,
        String toolName,
        JsonObject argumentSummary,
        String reason,
        long expectedSessionVersion,
        String expectedTipEntryId,
        Instant createdAt,
        Instant expiresAt) {
    /** Validates persistence-compatible identities, counters, timestamps, and required fields. */
    public ApprovalRequest {
        approvalId = ApprovalValidation.requireId(approvalId, "approvalId");
        batchId = ApprovalValidation.requireId(batchId, "batchId");
        ApprovalValidation.requireSessionKey(sessionKey);
        runId = ApprovalValidation.requireId(runId, "runId");
        if (turnIndex < 0) {
            throw new IllegalArgumentException("turnIndex cannot be negative");
        }
        if (callIndex < 0) {
            throw new IllegalArgumentException("callIndex cannot be negative");
        }
        toolCallId = ApprovalValidation.requireToolField(toolCallId, "toolCallId");
        toolName = ApprovalValidation.requireToolField(toolName, "toolName");
        Objects.requireNonNull(argumentSummary, "argumentSummary");
        reason = ApprovalValidation.requireReason(reason, "reason");
        ApprovalValidation.requireNonNegative(expectedSessionVersion, "expectedSessionVersion");
        expectedTipEntryId = ApprovalValidation.requireId(expectedTipEntryId, "expectedTipEntryId");
        Objects.requireNonNull(createdAt, "createdAt");
        Objects.requireNonNull(expiresAt, "expiresAt");
        if (expiresAt.isBefore(createdAt)) {
            throw new IllegalArgumentException("expiresAt cannot be before createdAt");
        }
        createdAt = ApprovalValidation.toMillis(createdAt, "createdAt");
        expiresAt = ApprovalValidation.toMillis(expiresAt, "expiresAt");
    }
}
