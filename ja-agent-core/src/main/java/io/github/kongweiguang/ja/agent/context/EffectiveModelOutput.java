/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.context;

import io.github.kongweiguang.ja.ai.stream.AssistantMessageEvent;

/**
 * Shared classifier identifying assistant streaming events that count as effective model output
 * for TTFT watchdogs so empty deltas and keepalive/start frames cannot starve timeout enforcement.
 *
 * @author kongweiguang
 */
public final class EffectiveModelOutput {
    /** Prevents instantiation of this stateless classifier. */
    private EffectiveModelOutput() {
    }

    /**
     * Returns {@code true} only when {@code event} delivers non-empty text/thinking content, tool
     * call activity, or terminal completion/error signals.
     *
     * @param event streaming event emitted by a model provider (nullable)
     * @return {@code true} if the event satisfies TTFT first-output detection
     */
    public static boolean isEffectiveOutput(AssistantMessageEvent event) {
        if (event == null) {
            return false;
        }
        return switch (event) {
            case AssistantMessageEvent.TextDelta d -> d.delta() != null && !d.delta().isEmpty();
            case AssistantMessageEvent.ThinkingDelta d -> d.delta() != null && !d.delta().isEmpty();
            case AssistantMessageEvent.ToolCallStart ignored -> true;
            case AssistantMessageEvent.ToolCallDelta ignored -> true;
            case AssistantMessageEvent.ToolCallEnd ignored -> true;
            case AssistantMessageEvent.Done ignored -> true;
            case AssistantMessageEvent.Error ignored -> true;
            case AssistantMessageEvent.Start ignored -> false;
            default -> false;
        };
    }
}
