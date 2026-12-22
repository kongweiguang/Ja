/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.tool;

import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.model.TextContent;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Shared fail-closed helper for projecting tool results before they enter model context or wire
 * payloads, without ever corrupting the durable raw business receipt or echoing raw exception
 * messages into model-facing content.
 *
 * @author kongweiguang
 */
public final class ToolResultProjections {
    private static final Logger LOGGER = LoggerFactory.getLogger(ToolResultProjections.class);
    private static final String PROCESSING_ERROR_MESSAGE = "Output projection failed";

    /**
     * Pairs the durable raw business receipt with the safe model- and wire-facing projected result.
     *
     * @param rawResult authoritative raw tool result returned by execution or operator resolution
     * @param projectedResult safe projected tool result suitable for model context and wire replay
     */
    public record ProjectedOutcome(ToolResult rawResult, ToolResult projectedResult) {
        /** Rejects null raw or projected result references. */
        public ProjectedOutcome {
            Objects.requireNonNull(rawResult, "rawResult");
            Objects.requireNonNull(projectedResult, "projectedResult");
        }
    }

    /** Prevents instantiation of this stateless helper. */
    private ToolResultProjections() {
    }

    /**
     * Projects {@code rawResult} safely via {@code projector}, guaranteeing that null projections,
     * missing call/tool context, or runtime projector failures fall back to a fixed bounded
     * diagnostic JSON without leaking raw receipt text or exception messages to the model.
     *
     * @param projector optional output projector; when {@code null}, {@code rawResult} is reused
     * @param context tool call context required by {@link ToolOutputProjector#project}
     * @param tool resolved tool instance required by {@link ToolOutputProjector#project}
     * @param toolName tool name used strictly for warning diagnostics
     * @param executionKey stable idempotency key included in fallback diagnostic payloads
     * @param rawResult authoritative non-null raw business tool result
     * @return pair containing the unchanged raw receipt and the safe projected outcome
     */
    public static ProjectedOutcome projectSafely(
            ToolOutputProjector projector,
            ToolCallContext context,
            AgentTool tool,
            String toolName,
            String executionKey,
            ToolResult rawResult) {
        Objects.requireNonNull(rawResult, "rawResult");
        if (projector == null) {
            return new ProjectedOutcome(rawResult, rawResult);
        }
        String safeKey = executionKey == null ? "" : executionKey;
        String safeToolName = resolveToolName(toolName, tool);
        if (context == null || tool == null) {
            LOGGER.warn(
                    "Tool output projection skipped for tool '{}' (executionKey={}): missing context or tool",
                    safeToolName,
                    safeKey);
            return new ProjectedOutcome(
                    rawResult,
                    safeDiagnosticResult(
                            safeKey, rawResult.isError(), rawResult.terminate(), rawResult.duration()));
        }
        try {
            ToolResult projected = projector.project(context, tool, rawResult);
            if (projected == null) {
                LOGGER.warn(
                        "Tool output projector returned null for tool '{}' (executionKey={})",
                        safeToolName,
                        safeKey);
                return new ProjectedOutcome(
                        rawResult,
                        safeDiagnosticResult(
                                safeKey,
                                rawResult.isError(),
                                rawResult.terminate(),
                                rawResult.duration()));
            }
            if (projected.duration().isZero() && !rawResult.duration().isZero()) {
                projected = projected.withDuration(rawResult.duration());
            }
            return new ProjectedOutcome(rawResult, projected);
        } catch (RuntimeException error) {
            // Omit error.getMessage() so sensitive receipt fragments never leak into logs or model output.
            LOGGER.warn(
                    "Tool output projection failed for tool '{}' (executionKey={}, errorType={})",
                    safeToolName,
                    safeKey,
                    error.getClass().getSimpleName());
            return new ProjectedOutcome(
                    rawResult,
                    safeDiagnosticResult(
                            safeKey, rawResult.isError(), rawResult.terminate(), rawResult.duration()));
        }
    }

    /**
     * Builds a fixed, safe, bounded JSON diagnostic result preserving business error and duration
     * metadata with {@code terminate = false}.
     */
    public static ToolResult safeDiagnosticResult(
            String executionKey, boolean isError, Duration duration) {
        return safeDiagnosticResult(executionKey, isError, false, duration);
    }

    /**
     * Builds a fixed, safe, bounded JSON diagnostic result preserving business error, termination
     * hint, and duration metadata without echoing any projector exception message.
     */
    public static ToolResult safeDiagnosticResult(
            String executionKey, boolean isError, boolean terminate, Duration duration) {
        String safeKey = executionKey == null ? "" : executionKey;
        Duration safeDuration = duration == null ? Duration.ZERO : duration;
        String businessOutcome = isError ? "FAILED" : "SUCCEEDED";
        String jsonText = "{\"executionKey\":\"" + escapeJson(safeKey)
                + "\",\"businessOutcome\":\"" + businessOutcome
                + "\",\"processingError\":\"" + PROCESSING_ERROR_MESSAGE + "\"}";
        JsonObject diagnostic = JsonObject.builder()
                .put("executionKey", safeKey)
                .put("businessOutcome", businessOutcome)
                .put("processingError", PROCESSING_ERROR_MESSAGE)
                .build();
        return ToolResult.of(
                List.of(TextContent.of(jsonText)),
                diagnostic,
                isError,
                terminate,
                safeDuration);
    }

    /** Resolves a safe tool name label for warning logs without assuming non-null definitions. */
    private static String resolveToolName(String toolName, AgentTool tool) {
        if (toolName != null && !toolName.isBlank()) {
            return toolName;
        }
        if (tool != null && tool.definition() != null && tool.definition().name() != null) {
            return tool.definition().name();
        }
        return "unknown";
    }

    /** Escapes JSON string characters so fallback diagnostic content is always valid JSON. */
    private static String escapeJson(String value) {
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.toString();
    }
}
