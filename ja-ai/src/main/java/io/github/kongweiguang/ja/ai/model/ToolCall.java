/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.model;

import io.github.kongweiguang.ja.ai.json.JsonObject;
import java.util.Objects;

/**
 * A model-requested tool call; malformed arguments remain explicit instead of being silently dropped.
 *
 * @author kongweiguang
 * @param id provider call identifier
 * @param name tool name
 * @param arguments parsed JSON object arguments
 * @param argumentsError safe parse error category, position, and length summary without raw JSON text
 * @param thoughtSignature optional opaque provider replay signature; never exposed in user-facing SSE payloads
 */
public record ToolCall(
        String id,
        String name,
        JsonObject arguments,
        String argumentsError,
        String thoughtSignature)
        implements ContentBlock {
    /**
     * Enforces the safety invariant that failed parses never expose partial arguments as valid,
     * and that provider correlation identities are never blank.
     *
     * <p>Blank {@code id} or {@code name} values would break tool-call/result correlation and
     * produce ambiguous provider wire payloads, so they are rejected at the domain boundary
     * rather than surfacing later as subtle protocol failures.
     */
    public ToolCall {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(arguments, "arguments");
        if (id.isBlank()) {
            throw new IllegalArgumentException("Tool call id must not be blank");
        }
        if (name.isBlank()) {
            throw new IllegalArgumentException("Tool call name must not be blank");
        }
        if (argumentsError != null) {
            arguments = JsonObject.empty();
        }
    }

    /** Creates a tool call without an opaque provider thought signature. */
    public ToolCall(String id, String name, JsonObject arguments, String argumentsError) {
        this(id, name, arguments, argumentsError, null);
    }

    /** Creates a valid tool call without a parse error. */
    public static ToolCall of(String id, String name, JsonObject arguments) {
        return new ToolCall(id, name, arguments, null, null);
    }

    /** Creates an invalid call whose arguments are guaranteed to be empty and whose error is safe diagnostics. */
    public static ToolCall invalid(String id, String name, String argumentsError) {
        return new ToolCall(id, name, JsonObject.empty(), argumentsError, null);
    }

    /** Returns a copy carrying the supplied opaque provider thought signature. */
    public ToolCall withThoughtSignature(String thoughtSignature) {
        return new ToolCall(id, name, arguments, argumentsError, thoughtSignature);
    }

    /** Returns whether this call must be rejected by tool validation before execution. */
    public boolean hasArgumentsError() {
        return argumentsError != null;
    }

    /** Redacts the opaque thought signature from diagnostics so replay tokens never leak into logs. */
    @Override
    public String toString() {
        return "ToolCall[id=" + id
                + ", name=" + name
                + ", arguments=" + arguments
                + ", argumentsError=" + argumentsError
                + ", thoughtSignature=" + (thoughtSignature == null ? "null" : "<redacted>")
                + "]";
    }
}
