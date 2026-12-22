/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.tool;

import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;

/**
 * Thrown by remote or external-environment tools when a side-effecting request was dispatched but
 * disconnection, crash, or timeout leaves its final outcome unconfirmed.
 *
 * <p>{@code ToolBatchExecutor} maps this exception directly to {@code ToolIntentState.OUTCOME_UNKNOWN}
 * rather than {@code ToolResult.error(...)} so the runtime never falsely treats an uncertain
 * external effect as safely failed or eligible for automatic replay.
 *
 * @author kongweiguang
 */
public final class ToolOutcomeUnknownException extends JaException {
    /** Creates an unknown-outcome failure with a safe diagnostic message. */
    public ToolOutcomeUnknownException(String message) {
        this(message, null);
    }

    /** Creates an unknown-outcome failure preserving the underlying transport or process cause. */
    public ToolOutcomeUnknownException(String message, Throwable cause) {
        super(JaErrorCode.RUN_OUTCOME_UNKNOWN, false, null, null, requireMessage(message), cause);
    }

    /** Ensures unknown-outcome diagnostics always explain why reconciliation is required. */
    private static String requireMessage(String message) {
        if (message == null || message.isBlank()) {
            return "External tool outcome could not be confirmed";
        }
        return message;
    }
}
