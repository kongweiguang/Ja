/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.session;

import io.github.kongweiguang.ja.agent.domain.error.AgentException;
import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;

/**
 * Rejects concurrent mutation of one session while another run owns its serial execution boundary.
 *
 * @author kongweiguang
 */
public final class SessionBusyException extends AgentException {
    /** External busy code aligned with the existing user-operation vocabulary. */
    public static final String ERROR_CODE = "A0503";

    private final String sessionId;

    /** Creates a busy failure for the supplied session. */
    public SessionBusyException(String sessionId) {
        super(
                JaErrorCode.CLIENT_ERROR,
                ERROR_CODE,
                "Session '" + sessionId + "' already has an active run",
                null);
        this.sessionId = sessionId;
    }

    /** Returns the busy session identity. */
    public String sessionId() {
        return sessionId;
    }
}
