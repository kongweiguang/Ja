/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.model;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Immutable assistant response snapshot with provider provenance, usage, and terminal state.
 *
 * @author kongweiguang
 * @param content ordered text, thinking, and tool-call blocks
 * @param api protocol identifier
 * @param provider provider identifier
 * @param model requested upstream model
 * @param responseId upstream response identifier, if any
 * @param usage token usage
 * @param stopReason normalized terminal reason
 * @param errorMessage safe error description, if any
 * @param timestamp request start time
 * @param duration elapsed request duration
 */
public record AssistantMessage(
        List<ContentBlock> content,
        String api,
        String provider,
        String model,
        String responseId,
        Usage usage,
        StopReason stopReason,
        String errorMessage,
        Instant timestamp,
        Duration duration)
        implements Message {
    /** Copies content and rejects incomplete required metadata. */
    public AssistantMessage {
        Objects.requireNonNull(content, "content");
        Objects.requireNonNull(api, "api");
        Objects.requireNonNull(provider, "provider");
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(usage, "usage");
        Objects.requireNonNull(stopReason, "stopReason");
        Objects.requireNonNull(timestamp, "timestamp");
        Objects.requireNonNull(duration, "duration");
        content = List.copyOf(content);
    }

    /** Concatenates all visible text blocks in encounter order. */
    public String text() {
        StringBuilder text = new StringBuilder();
        content.stream()
                .filter(TextContent.class::isInstance)
                .map(TextContent.class::cast)
                .forEach(block -> text.append(block.text()));
        return text.toString();
    }

    /** Concatenates all reasoning blocks in encounter order. */
    public String thinking() {
        StringBuilder thinking = new StringBuilder();
        content.stream()
                .filter(ThinkingContent.class::isInstance)
                .map(ThinkingContent.class::cast)
                .forEach(block -> thinking.append(block.thinking()));
        return thinking.toString();
    }

    /** Returns only tool calls as an immutable list. */
    public List<ToolCall> toolCalls() {
        return content.stream()
                .filter(ToolCall.class::isInstance)
                .map(ToolCall.class::cast)
                .toList();
    }

    /** Returns whether at least one tool call is present, including invalid calls. */
    public boolean hasToolCalls() {
        return content.stream().anyMatch(ToolCall.class::isInstance);
    }
}
