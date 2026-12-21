/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.context;

/**
 * Token-window policy for automatic compaction and recent-turn retention.
 *
 * @author kongweiguang
 * @param contextWindowTokens total model context window
 * @param outputReserveTokens tokens reserved for the next assistant output
 * @param autoCompactThreshold fraction of the usable window which triggers compaction
 * @param keepRecentTurns minimum number of recent complete user turns to retain
 */
public record ContextBudget(
        int contextWindowTokens,
        int outputReserveTokens,
        double autoCompactThreshold,
        int keepRecentTurns) {
    /** Validates boundaries which could otherwise cause premature or impossible compaction. */
    public ContextBudget {
        if (contextWindowTokens <= 0) {
            throw new IllegalArgumentException("contextWindowTokens must be positive");
        }
        if (outputReserveTokens < 0 || outputReserveTokens >= contextWindowTokens) {
            throw new IllegalArgumentException("outputReserveTokens must be within the context window");
        }
        if (!Double.isFinite(autoCompactThreshold)
                || autoCompactThreshold <= 0.0
                || autoCompactThreshold > 1.0) {
            throw new IllegalArgumentException("autoCompactThreshold must be in (0, 1]");
        }
        if (keepRecentTurns <= 0) {
            throw new IllegalArgumentException("keepRecentTurns must be positive");
        }
    }

    /** Returns a 128K window with 4K output reserve, 80% threshold, and four retained turns. */
    public static ContextBudget defaults() {
        return new ContextBudget(128_000, 4_096, 0.80, 4);
    }

    /** Returns the usable input window after reserving output tokens. */
    public int usableInputTokens() {
        return contextWindowTokens - outputReserveTokens;
    }
}
