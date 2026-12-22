/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.suspension;

/**
 * Closed hierarchy of typed suspension payloads carried by a {@link SuspensionItem}.
 *
 * @author kongweiguang
 */
public sealed interface SuspensionRequest
        permits ApprovalRequest, InputRequest, ChildWaitRequest {
    /** Returns the discriminator matching the required {@link SuspensionAnswer} subtype. */
    SuspensionKind kind();
}
