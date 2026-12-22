/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.subrun;

import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.store.RunExecutionStore;
import io.github.kongweiguang.ja.agent.store.StoredRun;
import io.github.kongweiguang.ja.agent.suspension.ChildOutcomeSummary;
import io.github.kongweiguang.ja.agent.suspension.ChildWaitResult;
import io.github.kongweiguang.ja.agent.tool.ToolResult;
import io.github.kongweiguang.ja.ai.error.SensitiveDataSanitizer;
import io.github.kongweiguang.ja.ai.json.JacksonJsonCodec;
import io.github.kongweiguang.ja.ai.json.JsonArray;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.json.JsonString;
import io.github.kongweiguang.ja.ai.json.JsonValue;
import java.util.ArrayList;
import java.util.List;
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
public final class SubRunToolSupport {
    static final int MAX_SUMMARY_CHARS = 8_000;
    private static final JacksonJsonCodec JSON = new JacksonJsonCodec();

    /** Prevents instantiation. */
    private SubRunToolSupport() {
    }

    /**
     * Encodes a {@link ChildWaitResult} into the canonical bounded JSON schema shared by both
     * synchronous {@code wait_subtasks} tool calls and resumed {@code CHILD_WAIT} suspensions.
     *
     * <p>Summary truncation and diagnostic sanitization protect parent context windows and keep
     * raw failure details from leaking across parent/child boundaries.
     */
    public static JsonObject encodeChildWaitResult(ChildWaitResult result) {
        Objects.requireNonNull(result, "result");
        List<JsonValue> outcomeJson = new ArrayList<>(result.outcomes().size());
        for (ChildOutcomeSummary summary : result.outcomes()) {
            JsonObject.Builder item = JsonObject.builder()
                    .put("childSessionId", summary.childKey().sessionId())
                    .put("childRunId", summary.childKey().runId())
                    .put("state", summary.state().name())
                    .put("summary", boundSummary(summary.summaryText()));
            if (summary.structuredValue() == null) {
                item.putNull("structuredValue");
            } else {
                item.put("structuredValue", summary.structuredValue());
            }
            if (summary.errorMessage() == null) {
                item.putNull("errorMessage");
            } else {
                item.put("errorMessage", sanitize(summary.errorMessage()));
            }
            outcomeJson.add(item.build());
        }
        return JsonObject.builder()
                .put("timedOut", result.timedOut())
                .put("outcomes", JsonArray.of(outcomeJson))
                .build();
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
