/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application.subrun;

import io.github.kongweiguang.ja.ai.domain.error.SensitiveDataSanitizer;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.ai.infrastructure.json.JacksonJsonCodec;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Shared serialization and safe error helpers for built-in sub-run delegation tools.
 *
 * @author kongweiguang
 */
final class SubRunToolSupport {
    private static final JacksonJsonCodec JSON = new JacksonJsonCodec();

    /** Prevents instantiation. */
    private SubRunToolSupport() {
    }

    /** Serializes one deterministic JSON object for model-facing tool output. */
    static String json(JsonObject object) {
        return JSON.toJson(Objects.requireNonNull(object, "object"));
    }

    /** Returns a completed error result whose text is bounded and sanitized. */
    static CompletionStage<ToolResult> error(String message) {
        return CompletableFuture.completedFuture(ToolResult.error(sanitize(message)));
    }

    /** Returns a completed successful text result. */
    static CompletionStage<ToolResult> text(String text) {
        return CompletableFuture.completedFuture(ToolResult.text(text));
    }

    /** Returns the first argument field outside the allowed server-defined schema, or null. */
    static String firstUnknownField(JsonObject arguments, Set<String> allowedFields) {
        for (String field : arguments.fields().keySet()) {
            if (!allowedFields.contains(field)) {
                return field;
            }
        }
        return null;
    }

    /** Extracts a required non-blank string field or returns null when the value is invalid. */
    static String requiredNonBlankString(JsonObject arguments, String field) {
        JsonValue value = arguments.get(field);
        if (!(value instanceof io.github.kongweiguang.ja.ai.domain.json.JsonString string)) {
            return null;
        }
        String text = string.value();
        return text.isBlank() ? null : text;
    }

    /** Converts any failure into a short sanitized diagnostic without leaking raw arguments. */
    static String safeMessage(Throwable error) {
        if (error == null) {
            return "Unknown failure";
        }
        return sanitize(error.getMessage() == null || error.getMessage().isBlank()
                ? error.getClass().getSimpleName()
                : error.getMessage());
    }

    /** Sanitizes a diagnostic message to a bounded safe length. */
    static String sanitize(String message) {
        if (message == null || message.isBlank()) {
            return "Unknown failure";
        }
        return SensitiveDataSanitizer.sanitizeDiagnostic(message, 512);
    }
}
