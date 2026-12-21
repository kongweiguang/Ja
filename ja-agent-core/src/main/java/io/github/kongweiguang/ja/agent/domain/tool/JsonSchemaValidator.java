/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.tool;

import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import java.util.List;

/**
 * Dependency-inversion port for JSON Schema validation against a tool definition.
 *
 * @author kongweiguang
 */
public interface JsonSchemaValidator {
    /**
     * Returns all validation messages in deterministic order; an empty list means valid arguments.
     *
     * @param schema tool parameter schema
     * @param arguments candidate arguments object
     */
    List<String> validate(JsonObject schema, JsonObject arguments);

    /** Returns whether the candidate has no schema violations. */
    default boolean isValid(JsonObject schema, JsonObject arguments) {
        return validate(schema, arguments).isEmpty();
    }
}
