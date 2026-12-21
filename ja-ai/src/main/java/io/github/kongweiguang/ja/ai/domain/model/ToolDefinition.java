/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.model;

import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import java.util.Objects;

/**
 * Tool name, description, and JSON Schema presented to a model.
 *
 * @author kongweiguang
 * @param name unique tool name
 * @param description model-facing description
 * @param parameters JSON Schema object
 */
public record ToolDefinition(String name, String description, JsonObject parameters) {
    /** Rejects incomplete tool schemas before any network request. */
    public ToolDefinition {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(description, "description");
        Objects.requireNonNull(parameters, "parameters");
    }
}
