/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.suspension;

import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import java.util.Objects;

/**
 * Structured user response answering an {@link InputRequest}.
 *
 * @author kongweiguang
 * @param values validated JSON object containing the submitted form values
 */
public record InputSubmission(JsonObject values) implements SuspensionAnswer {
    /** Rejects a missing submission payload. */
    public InputSubmission {
        Objects.requireNonNull(values, "values");
    }

    /** Returns {@link SuspensionKind#USER_INPUT}. */
    @Override
    public SuspensionKind kind() {
        return SuspensionKind.USER_INPUT;
    }
}
