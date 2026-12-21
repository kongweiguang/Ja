/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.approval;

/**
 * Explicit approval disposition recorded for one frozen tool call.
 *
 * @author kongweiguang
 */
public enum ApprovalDecision {
    /** The human approved execution of the frozen call. */
    APPROVE,
    /** The human denied execution and supplied an optional reason. */
    DENY,
    /** The runtime clock expired the request before a human decision arrived. */
    EXPIRED
}
