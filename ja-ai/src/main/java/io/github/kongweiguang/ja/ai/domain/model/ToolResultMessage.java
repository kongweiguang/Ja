/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.model;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Result correlated to a tool call, including explicit failure and execution duration.
 *
 * @author kongweiguang
 * @param toolCallId originating call identifier
 * @param toolName originating tool name
 * @param content result content blocks
 * @param isError whether tool execution failed
 * @param timestamp result creation time
 * @param duration tool execution duration
 */
public record ToolResultMessage(
        String toolCallId,
        String toolName,
        List<ContentBlock> content,
        boolean isError,
        Instant timestamp,
        Duration duration)
        implements Message {
    /** Takes defensive snapshots and rejects incomplete correlation data. */
    public ToolResultMessage {
        Objects.requireNonNull(toolCallId, "toolCallId");
        Objects.requireNonNull(toolName, "toolName");
        Objects.requireNonNull(content, "content");
        Objects.requireNonNull(timestamp, "timestamp");
        Objects.requireNonNull(duration, "duration");
        content = List.copyOf(content);
    }

    /** Creates a successful text result with zero measured duration. */
    public static ToolResultMessage text(String toolCallId, String toolName, String text) {
        return new ToolResultMessage(
                toolCallId,
                toolName,
                List.of(TextContent.of(text)),
                false,
                Instant.now(),
                Duration.ZERO);
    }

    /** Creates a failed text result with zero measured duration. */
    public static ToolResultMessage error(String toolCallId, String toolName, String error) {
        return new ToolResultMessage(
                toolCallId,
                toolName,
                List.of(TextContent.of(error)),
                true,
                Instant.now(),
                Duration.ZERO);
    }
}
