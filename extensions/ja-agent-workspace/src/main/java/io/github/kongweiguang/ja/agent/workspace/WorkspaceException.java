/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.workspace;

import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;

/**
 * Runtime failure raised by workspace policy, filesystem, and command execution adapters.
 *
 * <p>Kept {@code final} so constructor validation satisfies static-analysis safety checks while
 * mapping workspace failures onto Ja's existing {@link JaErrorCode} taxonomy.
 *
 * @author kongweiguang
 */
public final class WorkspaceException extends JaException {
    private WorkspaceException(JaErrorCode errorCode, String message, Throwable cause) {
        super(errorCode, false, null, null, requireMessage(message), cause);
    }

    /** Rejects malformed, escaping, or unsupported logical workspace paths. */
    public static WorkspaceException invalidPath(String message) {
        return new WorkspaceException(JaErrorCode.INVALID_ARGUMENT, message, null);
    }

    /** Rejects operations forbidden by workspace confinement or symlink policy. */
    public static WorkspaceException accessDenied(String message) {
        return new WorkspaceException(JaErrorCode.EXECUTION_REJECTED, message, null);
    }

    /** Reports a missing file or directory required by the requested operation. */
    public static WorkspaceException notFound(String message) {
        return new WorkspaceException(JaErrorCode.INVALID_ARGUMENT, message, null);
    }

    /** Reports a payload or directory size exceeding the configured {@link WorkspacePolicy}. */
    public static WorkspaceException limitExceeded(String message) {
        return new WorkspaceException(JaErrorCode.INVALID_ARGUMENT, message, null);
    }

    /** Reports an attempt to execute commands while disabled by {@link WorkspacePolicy}. */
    public static WorkspaceException commandDisabled(String message) {
        return new WorkspaceException(JaErrorCode.EXECUTION_REJECTED, message, null);
    }

    /** Wraps an underlying filesystem or process I/O failure with a safe diagnostic message. */
    public static WorkspaceException ioFailure(String message, Throwable cause) {
        return new WorkspaceException(JaErrorCode.INTERNAL_ERROR, message, cause);
    }

    /** Reports a command execution timeout with its underlying cause when available. */
    public static WorkspaceException commandTimeout(String message, Throwable cause) {
        return new WorkspaceException(JaErrorCode.TOOL_TIMEOUT, message, cause);
    }

    /** Ensures diagnostic text is always present for model-correctable error responses. */
    private static String requireMessage(String message) {
        if (message == null || message.isBlank()) {
            return "Workspace operation failed";
        }
        return message;
    }
}
