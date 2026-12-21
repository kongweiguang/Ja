/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.approval;

/**
 * Durable lifecycle of a frozen tool batch that may be suspended for approval.
 *
 * @author kongweiguang
 */
public enum ApprovalBatchStatus {
    /** At least one approval request is still pending and no resume is allowed. */
    WAITING,
    /** Every approval request is terminal and the batch may be claimed for execution. */
    READY,
    /** Exactly one owner has claimed the batch and is executing its frozen calls. */
    EXECUTING,
    /** All frozen tool results have been committed in original call order. */
    COMPLETED,
    /** The waiting batch was aborted and its open calls were closed with cancellation results. */
    CANCELLED,
    /** Execution started but the process stopped before the outcome was durably confirmed. */
    OUTCOME_UNKNOWN
}
