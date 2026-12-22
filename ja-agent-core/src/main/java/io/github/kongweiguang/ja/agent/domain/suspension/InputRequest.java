/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.suspension;

import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import java.util.Objects;

/**
 * Interactive user-input payload carrying a constrained JSON Schema validated before rendering and
 * submission.
 *
 * @author kongweiguang
 * @param title short prompt title shown to the user
 * @param description optional longer guidance normalized to an empty string when absent
 * @param schema JSON Schema object defining accepted input fields
 */
public record InputRequest(
        String title,
        String description,
        JsonObject schema) implements SuspensionRequest {
    /** Validates the title, bounded optional description, and non-null schema object. */
    public InputRequest {
        title = SuspensionValidation.requireToolField(title, "title");
        description = SuspensionValidation.normalizeOptionalText(
                description, "description", SuspensionValidation.MAX_DESCRIPTION_LENGTH);
        Objects.requireNonNull(schema, "schema");
    }

    /** Returns {@link SuspensionKind#USER_INPUT}. */
    @Override
    public SuspensionKind kind() {
        return SuspensionKind.USER_INPUT;
    }
}
