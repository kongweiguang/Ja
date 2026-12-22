/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.suspension;

/**
 * Human or runtime decision answering an {@link ApprovalRequest}.
 *
 * @author kongweiguang
 * @param approved whether the frozen tool call is approved for execution
 * @param reason optional explanation normalized to an empty string when absent or blank
 */
public record ApprovalAnswer(
        boolean approved,
        String reason) implements SuspensionAnswer {
    /** Normalizes optional reasons while enforcing the persisted length bound. */
    public ApprovalAnswer {
        reason = SuspensionValidation.normalizeReason(reason);
    }

    /** Returns {@link SuspensionKind#APPROVAL}. */
    @Override
    public SuspensionKind kind() {
        return SuspensionKind.APPROVAL;
    }
}
