/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.execution.intent;

/**
 * Operator disposition for resolving a {@link ToolIntent} stuck in
 * {@link ToolIntentState#OUTCOME_UNKNOWN}.
 *
 * @author kongweiguang
 */
public enum OutcomeDisposition {
    /** Confirm that the external side effect succeeded and record its verified result. */
    CONFIRM_SUCCEEDED,
    /** Confirm that the external call failed and record its failure result. */
    CONFIRM_FAILED,
    /**
     * Authorize moving the intent back to {@link ToolIntentState#PREPARED} for retry after the
     * operator confirms no prior side effect occurred or the operation is idempotent.
     */
    AUTHORIZE_RETRY,
    /** Abort recovery and terminate the owning run explicitly. */
    TERMINATE_RUN
}
