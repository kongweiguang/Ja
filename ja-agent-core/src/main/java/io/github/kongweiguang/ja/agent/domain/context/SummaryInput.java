/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.context;

import io.github.kongweiguang.ja.ai.domain.model.Message;
import java.util.List;
import java.util.Objects;

/**
 * Structured input for rolling or split-turn context summarization.
 *
 * @author kongweiguang
 * @param previousSummary prior compaction summary text, or null when compacting for the first time
 * @param history completed messages scheduled for compaction
 * @param turnPrefix leading messages of an oversized split turn, empty when {@code splitTurn} is false
 * @param customInstructions optional caller guidance for summary focus
 * @param maxOutputTokens maximum output tokens allowed for the summary response
 * @param maxInputTokens maximum input token budget per summarization call
 * @param splitTurn whether {@code turnPrefix} represents the front half of a split turn
 */
public record SummaryInput(
        String previousSummary,
        List<Message> history,
        List<Message> turnPrefix,
        String customInstructions,
        int maxOutputTokens,
        int maxInputTokens,
        boolean splitTurn) {
    /** Copies message lists defensively and rejects non-positive summarization token budgets. */
    public SummaryInput {
        previousSummary = normalizeOptional(previousSummary);
        history = List.copyOf(Objects.requireNonNull(history, "history"));
        turnPrefix = List.copyOf(Objects.requireNonNull(turnPrefix, "turnPrefix"));
        customInstructions = normalizeOptional(customInstructions);
        if (maxOutputTokens <= 0) {
            throw new IllegalArgumentException("maxOutputTokens must be positive");
        }
        if (maxInputTokens <= 0) {
            throw new IllegalArgumentException("maxInputTokens must be positive");
        }
    }

    /** Creates a non-split summary request with no custom instructions. */
    public SummaryInput(
            String previousSummary, List<Message> history, int maxOutputTokens, int maxInputTokens) {
        this(previousSummary, history, List.of(), null, maxOutputTokens, maxInputTokens, false);
    }

    /** Treats blank optional text as absent. */
    private static String normalizeOptional(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }
}
