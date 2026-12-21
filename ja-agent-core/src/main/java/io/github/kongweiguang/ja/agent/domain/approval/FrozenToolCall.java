/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.approval;

import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import java.util.Objects;

/**
 * Immutable frozen execution plan for one assistant tool call, preserving original order and
 * effective post-transform arguments without retaining live tools or runtime objects.
 *
 * @author kongweiguang
 * @param callIndex zero-based original assistant order index
 * @param originalCall original persisted tool call identity and name
 * @param effectiveArguments final arguments after guardrail transforms
 * @param disposition preflight outcome deciding execution, approval, or immediate failure
 * @param approvalId approval request identity when {@code REQUIRE_APPROVAL}, otherwise nullable
 * @param immediateResult explicit error result when {@code IMMEDIATE_ERROR}, otherwise nullable
 * @param toolDefinitionFingerprint fingerprint of the frozen tool definition, nullable if absent
 * @param toolRevision tool revision marker, nullable if absent
 */
public record FrozenToolCall(
        int callIndex,
        ToolCall originalCall,
        JsonObject effectiveArguments,
        FrozenCallDisposition disposition,
        String approvalId,
        ToolResult immediateResult,
        String toolDefinitionFingerprint,
        String toolRevision) {
    /** Validates ordering, required payloads, and disposition-specific identity invariants. */
    public FrozenToolCall {
        if (callIndex < 0) {
            throw new IllegalArgumentException("callIndex cannot be negative");
        }
        originalCall = Objects.requireNonNull(originalCall, "originalCall");
        effectiveArguments = Objects.requireNonNull(effectiveArguments, "effectiveArguments");
        disposition = Objects.requireNonNull(disposition, "disposition");
        if (disposition == FrozenCallDisposition.REQUIRE_APPROVAL) {
            ApprovalValidation.requireId(approvalId, "approvalId");
        } else if (approvalId != null && approvalId.length() > ApprovalValidation.MAX_ID_LENGTH) {
            throw new IllegalArgumentException(
                    "approvalId exceeds maximum length of " + ApprovalValidation.MAX_ID_LENGTH);
        }
        if (disposition == FrozenCallDisposition.IMMEDIATE_ERROR) {
            Objects.requireNonNull(immediateResult, "immediateResult");
        }
    }
}
