/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.suspension;

/**
 * Closed hierarchy of typed answers paired with {@link SuspensionRequest}.
 *
 * @author kongweiguang
 */
public sealed interface SuspensionAnswer
        permits ApprovalAnswer, InputSubmission, ChildWaitResult {
    /** Returns the discriminator that must match the answered {@link SuspensionRequest#kind()}. */
    SuspensionKind kind();
}
