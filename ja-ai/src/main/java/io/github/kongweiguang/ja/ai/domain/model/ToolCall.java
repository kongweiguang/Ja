/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.model;

import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import java.util.Objects;

/**
 * A model-requested tool call; malformed arguments remain explicit instead of being silently dropped.
 *
 * @author kongweiguang
 * @param id provider call identifier
 * @param name tool name
 * @param arguments parsed JSON object arguments
 * @param argumentsError safe parse error category, position, and length summary without raw JSON text
 */
public record ToolCall(String id, String name, JsonObject arguments, String argumentsError)
        implements ContentBlock {
    /** Enforces the safety invariant that failed parses never expose partial arguments as valid. */
    public ToolCall {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(arguments, "arguments");
        if (argumentsError != null) {
            arguments = JsonObject.empty();
        }
    }

    /** Creates a valid tool call without a parse error. */
    public static ToolCall of(String id, String name, JsonObject arguments) {
        return new ToolCall(id, name, arguments, null);
    }

    /** Creates an invalid call whose arguments are guaranteed to be empty and whose error is safe diagnostics. */
    public static ToolCall invalid(String id, String name, String argumentsError) {
        return new ToolCall(id, name, JsonObject.empty(), argumentsError);
    }

    /** Returns whether this call must be rejected by tool validation before execution. */
    public boolean hasArgumentsError() {
        return argumentsError != null;
    }
}
