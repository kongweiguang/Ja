/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.tool;

import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import io.github.kongweiguang.ja.ai.domain.model.ContentBlock;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * Immutable tool outcome with model content, optional audit details, and batch-control hints.
 *
 * @author kongweiguang
 * @param content ordered model-facing content
 * @param details optional UI and audit payload
 * @param isError whether the call failed
 * @param terminate whether a complete batch should stop requesting model turns
 * @param duration monotonic measured execution time
 */
public record ToolResult(
        List<ContentBlock> content,
        JsonValue details,
        boolean isError,
        boolean terminate,
        Duration duration) {
    /** Takes defensive snapshots and rejects negative durations. */
    public ToolResult {
        Objects.requireNonNull(content, "content");
        Objects.requireNonNull(duration, "duration");
        content = List.copyOf(content);
        if (duration.isNegative()) {
            throw new IllegalArgumentException("duration cannot be negative");
        }
    }

    /** Creates a successful text result with no batch termination hint. */
    public static ToolResult text(String text) {
        return of(List.of(TextContent.of(Objects.requireNonNull(text, "text"))), null, false);
    }

    /** Creates a failed text result which does not by itself terminate the batch. */
    public static ToolResult error(String error) {
        return of(List.of(TextContent.of(Objects.requireNonNull(error, "error"))), null, true);
    }

    /** Creates a result with zero duration and no termination hint. */
    public static ToolResult of(List<ContentBlock> content, JsonValue details, boolean isError) {
        return new ToolResult(content, details, isError, false, Duration.ZERO);
    }

    /** Creates a fully described result. */
    public static ToolResult of(
            List<ContentBlock> content,
            JsonValue details,
            boolean isError,
            boolean terminate,
            Duration duration) {
        return new ToolResult(content, details, isError, terminate, duration);
    }

    /** Returns a copy carrying the executor's monotonic measured duration. */
    public ToolResult withDuration(Duration measuredDuration) {
        return new ToolResult(content, details, isError, terminate, measuredDuration);
    }

    /** Returns a copy carrying a batch termination hint. */
    public ToolResult withTerminate(boolean shouldTerminate) {
        return new ToolResult(content, details, isError, shouldTerminate, duration);
    }

    /** Concatenates visible text blocks for adapters which only support text output. */
    public String text() {
        StringBuilder text = new StringBuilder();
        content.stream()
                .filter(TextContent.class::isInstance)
                .map(TextContent.class::cast)
                .forEach(block -> text.append(block.text()));
        return text.toString();
    }
}
