/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.session;

import io.github.kongweiguang.ja.agent.domain.error.AgentException;
import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;

/**
 * Optimistic-lock conflict caused by a stale version, tip, or idempotency operation.
 *
 * @author kongweiguang
 */
public final class SessionConflictException extends AgentException {
    /** External conflict code requested by the session contract. */
    public static final String ERROR_CODE = "A0409";

    private final String sessionId;
    private final long expectedVersion;
    private final long actualVersion;

    /** Creates a version conflict with explicit expected and actual revisions. */
    public SessionConflictException(String sessionId, long expectedVersion, long actualVersion) {
        this(
                sessionId,
                expectedVersion,
                actualVersion,
                "Session '" + sessionId + "' version conflict: expected " + expectedVersion
                        + " but actual is " + actualVersion,
                null);
    }

    /** Creates a conflict with additional safe diagnostic context. */
    public SessionConflictException(
            String sessionId,
            long expectedVersion,
            long actualVersion,
            String message,
            Throwable cause) {
        super(JaErrorCode.CLIENT_ERROR, ERROR_CODE, message, cause);
        this.sessionId = sessionId;
        this.expectedVersion = expectedVersion;
        this.actualVersion = actualVersion;
    }

    /** Creates a non-version conflict such as an idempotency-key mismatch. */
    public SessionConflictException(String sessionId, String message) {
        this(sessionId, -1L, -1L, message, null);
    }

    /** Returns the conflicting session identity. */
    public String sessionId() {
        return sessionId;
    }

    /** Returns the caller's expected version, or {@code -1} for a non-version conflict. */
    public long expectedVersion() {
        return expectedVersion;
    }

    /** Returns the actual version, or {@code -1} for a non-version conflict. */
    public long actualVersion() {
        return actualVersion;
    }
}
