/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.model;

import java.util.Objects;

/**
 * Token accounting snapshot; OpenAI providers report cache and reasoning values as subsets of
 * input/output, whereas Anthropic currently preserves raw {@code input_tokens} excluding cache
 * tokens. Use {@link #promptTokensForApi(String)} when computing context-window size.
 *
 * @author kongweiguang
 * @param inputTokens input tokens
 * @param outputTokens output tokens, including reasoning when reported
 * @param cacheReadTokens cached input tokens read
 * @param cacheWriteTokens cached input tokens written
 * @param reasoningTokens reasoning subset of output tokens
 * @param totalTokens provider-reported total tokens
 */
public record Usage(
        long inputTokens,
        long outputTokens,
        long cacheReadTokens,
        long cacheWriteTokens,
        long reasoningTokens,
        long totalTokens) {
    /** Shared zero usage. */
    public static final Usage ZERO = new Usage(0, 0, 0, 0, 0, 0);

    /** Rejects negative accounting values which would corrupt aggregate reporting. */
    public Usage {
        if (inputTokens < 0
                || outputTokens < 0
                || cacheReadTokens < 0
                || cacheWriteTokens < 0
                || reasoningTokens < 0
                || totalTokens < 0) {
            throw new IllegalArgumentException("Token usage cannot be negative");
        }
    }

    /**
     * Adds two independent usage snapshots with overflow detection.
     *
     * @return combined usage
     */
    public Usage plus(Usage other) {
        Objects.requireNonNull(other, "other");
        return new Usage(
                Math.addExact(inputTokens, other.inputTokens),
                Math.addExact(outputTokens, other.outputTokens),
                Math.addExact(cacheReadTokens, other.cacheReadTokens),
                Math.addExact(cacheWriteTokens, other.cacheWriteTokens),
                Math.addExact(reasoningTokens, other.reasoningTokens),
                Math.addExact(totalTokens, other.totalTokens));
    }

    /**
     * Returns effective prompt tokens for context-window budgeting.
     *
     * <p>OpenAI protocols report cache tokens as subsets of {@link #inputTokens()}, whereas
     * Anthropic reports {@code cache_read_input_tokens} and {@code cache_creation_input_tokens}
     * outside {@code input_tokens}. Taking an explicit flag avoids magnitude heuristics that would
     * undercount Anthropic whenever uncached tail tokens exceed the cached prefix.
     *
     * @param cacheIncludedInInput whether {@link #inputTokens()} already includes cached tokens
     * @return total prompt token count with overflow detection
     */
    public long promptTokens(boolean cacheIncludedInInput) {
        if (cacheIncludedInInput) {
            return inputTokens;
        }
        return Math.addExact(inputTokens, Math.addExact(cacheReadTokens, cacheWriteTokens));
    }

    /**
     * Returns effective prompt tokens using the known accounting convention for {@code api}.
     *
     * @param api protocol identifier such as {@link ModelApi#ANTHROPIC_MESSAGES}
     * @return total prompt token count with overflow detection
     */
    public long promptTokensForApi(String api) {
        return promptTokens(!ModelApi.ANTHROPIC_MESSAGES.equals(api));
    }
}
