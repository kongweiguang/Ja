/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.model;

import java.util.Objects;

/**
 * Token accounting where cache and reasoning values are subsets rather than extra billable tokens.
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
}
