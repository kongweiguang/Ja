/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.session;

import io.github.kongweiguang.ja.agent.domain.error.AgentException;
import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;

/**
 * Wraps a durable-store I/O or format failure without exposing storage APIs to the domain.
 *
 * @author kongweiguang
 */
public final class SessionStorageException extends AgentException {
    /** External storage-access code aligned with the Java error-code vocabulary. */
    public static final String ERROR_CODE = "B0321";

    /** Creates a storage failure with the original cause. */
    public SessionStorageException(String message, Throwable cause) {
        super(JaErrorCode.INTERNAL_ERROR, ERROR_CODE, message, cause);
    }
}
