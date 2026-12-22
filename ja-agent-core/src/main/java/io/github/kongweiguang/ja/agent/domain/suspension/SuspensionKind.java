/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.suspension;

/**
 * Discriminator tying each {@link SuspensionRequest} to its matching {@link SuspensionAnswer}.
 *
 * @author kongweiguang
 */
public enum SuspensionKind {
    /** Human approval required before executing a frozen tool call. */
    APPROVAL,
    /** Structured interactive input requested from the user. */
    USER_INPUT,
    /** System-managed wait until one or more child runs reach a terminal state or timeout. */
    CHILD_WAIT
}
