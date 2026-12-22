/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.mcp.transport;

import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import java.time.Duration;
import java.util.Objects;

/**
 * MCP transport exception preserving {@link DispatchState} and rejection certainty alongside the
 * shared {@link JaException} error model.
 *
 * <p>Extending {@link JaException} keeps existing error-code, HTTP-status, and retryability
 * contracts intact while letting {@code McpToolAdapter} deterministically map ambiguous
 * post-dispatch failures to {@code ToolOutcomeUnknownException}.
 *
 * @author kongweiguang
 */
public final class McpTransportException extends JaException {
    private final DispatchState dispatchState;
    private final boolean definitiveRejection;

    /**
     * Creates a transport exception with explicit dispatch state and rejection certainty.
     *
     * @param errorCode stable shared error category
     * @param retryable whether retry policy may consider repeating the request safely
     * @param httpStatus upstream HTTP status when available
     * @param retryAfter server-requested retry delay when available
     * @param message redacted diagnostic message
     * @param cause underlying failure, if any
     * @param dispatchState whether the request may have reached the remote server
     * @param definitiveRejection whether the server explicitly rejected the request without executing it
     */
    public McpTransportException(
            JaErrorCode errorCode,
            boolean retryable,
            Integer httpStatus,
            Duration retryAfter,
            String message,
            Throwable cause,
            DispatchState dispatchState,
            boolean definitiveRejection) {
        super(errorCode, retryable, httpStatus, retryAfter, message, cause);
        this.dispatchState = Objects.requireNonNull(dispatchState, "dispatchState");
        this.definitiveRejection = definitiveRejection;
    }

    /** Returns whether the request may have reached the remote server before this failure. */
    public DispatchState dispatchState() {
        return dispatchState;
    }

    /** Returns whether the server explicitly rejected the request without executing side effects. */
    public boolean definitiveRejection() {
        return definitiveRejection;
    }

    /** Wraps a failure that definitively occurred before any request bytes were sent. */
    public static McpTransportException notSent(JaException error) {
        Objects.requireNonNull(error, "error");
        if (error instanceof McpTransportException existing
                && existing.dispatchState == DispatchState.NOT_SENT) {
            return existing;
        }
        return new McpTransportException(
                error.errorCode(),
                error.retryable(),
                error.httpStatus(),
                error.retryAfter(),
                error.getMessage(),
                causeOrSelf(error),
                DispatchState.NOT_SENT,
                true);
    }

    /** Wraps a failure whose remote execution outcome cannot be confirmed safely. */
    public static McpTransportException maybeSent(JaException error) {
        Objects.requireNonNull(error, "error");
        if (error instanceof McpTransportException existing
                && existing.dispatchState == DispatchState.MAY_HAVE_BEEN_SENT) {
            return existing;
        }
        return new McpTransportException(
                error.errorCode(),
                error.retryable(),
                error.httpStatus(),
                error.retryAfter(),
                error.getMessage(),
                causeOrSelf(error),
                DispatchState.MAY_HAVE_BEEN_SENT,
                false);
    }

    /** Wraps a failure derived from an explicit server response envelope or HTTP status. */
    public static McpTransportException responseReceived(
            JaException error, boolean definitiveRejection) {
        Objects.requireNonNull(error, "error");
        if (error instanceof McpTransportException existing
                && existing.dispatchState == DispatchState.RESPONSE_RECEIVED
                && existing.definitiveRejection == definitiveRejection) {
            return existing;
        }
        return new McpTransportException(
                error.errorCode(),
                error.retryable(),
                error.httpStatus(),
                error.retryAfter(),
                error.getMessage(),
                causeOrSelf(error),
                DispatchState.RESPONSE_RECEIVED,
                definitiveRejection);
    }

    /** Preserves the root cause when available without hiding the original exception stack. */
    private static Throwable causeOrSelf(JaException error) {
        return error.getCause() != null ? error.getCause() : error;
    }
}
