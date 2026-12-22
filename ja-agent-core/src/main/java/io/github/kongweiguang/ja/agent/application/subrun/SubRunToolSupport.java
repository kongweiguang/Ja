/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application.subrun;

import io.github.kongweiguang.ja.agent.domain.run.RunKey;
import io.github.kongweiguang.ja.agent.domain.session.RunExecutionStore;
import io.github.kongweiguang.ja.agent.domain.session.StoredRun;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.ai.domain.error.SensitiveDataSanitizer;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import io.github.kongweiguang.ja.ai.infrastructure.json.JacksonJsonCodec;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Shared serialization, child ownership lookup, and safe error helpers for built-in sub-run tools.
 *
 * @author kongweiguang
 */
final class SubRunToolSupport {
    static final int MAX_SUMMARY_CHARS = 8_000;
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
        if (!(value instanceof JsonString string)) {
            return null;
        }
        String text = string.value();
        return text.isBlank() ? null : text;
    }

    /** Truncates visible child summary text to a bounded model-facing length. */
    static String boundSummary(String summary) {
        if (summary == null || summary.isEmpty()) {
            return "";
        }
        if (summary.length() <= MAX_SUMMARY_CHARS) {
            return summary;
        }
        return summary.substring(0, MAX_SUMMARY_CHARS - 3) + "...";
    }

    /**
     * Resolves a raw {@code childRunId} strictly inside {@code parentRun}'s durable children so
     * models can never probe or mutate runs belonging to other parents or tenants.
     */
    static Optional<RunKey> resolveOwnedChild(
            RunExecutionStore runStore, RunKey parentRun, String childRunId) {
        for (StoredRun child : runStore.findChildren(parentRun)) {
            if (childRunId.equals(child.runId())) {
                return Optional.of(child.key());
            }
        }
        return Optional.empty();
    }

    /** Converts any failure into a short sanitized diagnostic without leaking raw arguments. */
    static String safeMessage(Throwable error) {
        if (error == null) {
            return "Unknown failure";
        }
        String message = error.getMessage();
        return sanitize(message == null || message.isBlank()
                ? error.getClass().getSimpleName()
                : message);
    }

    /** Sanitizes a diagnostic message to a bounded safe length. */
    static String sanitize(String message) {
        if (message == null || message.isBlank()) {
            return "Unknown failure";
        }
        return SensitiveDataSanitizer.sanitizeDiagnostic(message, 512);
    }
}
