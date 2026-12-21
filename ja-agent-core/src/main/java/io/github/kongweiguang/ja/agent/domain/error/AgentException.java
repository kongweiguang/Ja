/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.error;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import java.util.Objects;

/**
 * Base core exception which retains a Ja category and a more specific five-character code.
 *
 * @author kongweiguang
 */
public abstract class AgentException extends JaException {
    private final String specificCode;

    /**
     * Keeps the broad Ja category for existing handlers while exposing a stable core-specific code.
     *
     * @param category broad Ja error category
     * @param specificCode five-character core error code
     * @param message safe diagnostic message
     * @param cause original cause, if any
     */
    protected AgentException(
            JaErrorCode category, String specificCode, String message, Throwable cause) {
        super(category, false, null, null, Objects.requireNonNull(message, "message"), cause);
        if (!Objects.requireNonNull(specificCode, "specificCode").matches("[ABC][0-9]{4}")) {
            throw new IllegalArgumentException("specificCode must contain five characters");
        }
        this.specificCode = specificCode;
    }

    /** Returns the specific core code rather than the broader inherited category code. */
    @Override
    public String code() {
        return specificCode;
    }
}
