/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.suspension;

import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import java.util.Objects;

/**
 * Human approval payload for one frozen tool call; {@code argumentSummary} must already be
 * projected and sanitized before entering this domain record.
 *
 * @author kongweiguang
 * @param toolCallId provider tool-call identity
 * @param toolName declared tool name
 * @param argumentSummary safe projected argument summary, never raw secrets
 * @param reason optional explanation shown to the approver
 */
public record ApprovalRequest(
        String toolCallId,
        String toolName,
        JsonObject argumentSummary,
        String reason) implements SuspensionRequest {
    /** Validates tool identity bounds, non-null summary, and bounded optional reason. */
    public ApprovalRequest {
        toolCallId = SuspensionValidation.requireToolField(toolCallId, "toolCallId");
        toolName = SuspensionValidation.requireToolField(toolName, "toolName");
        Objects.requireNonNull(argumentSummary, "argumentSummary");
        reason = SuspensionValidation.normalizeReason(reason);
    }

    /** Returns {@link SuspensionKind#APPROVAL}. */
    @Override
    public SuspensionKind kind() {
        return SuspensionKind.APPROVAL;
    }
}
