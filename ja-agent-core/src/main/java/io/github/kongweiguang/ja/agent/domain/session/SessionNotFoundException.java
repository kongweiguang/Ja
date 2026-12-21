/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.session;

import io.github.kongweiguang.ja.agent.domain.error.AgentException;
import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;

/**
 * Reports a session identity which is not present in the configured store.
 *
 * @author kongweiguang
 */
public final class SessionNotFoundException extends AgentException {
    /** External missing-session code. */
    public static final String ERROR_CODE = "A0404";

    /** Creates a missing-session failure. */
    public SessionNotFoundException(String sessionId) {
        super(JaErrorCode.CLIENT_ERROR, ERROR_CODE, "Session not found: " + sessionId, null);
    }
}
