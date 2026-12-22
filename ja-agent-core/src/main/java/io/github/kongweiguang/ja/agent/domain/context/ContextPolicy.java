/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.context;

import java.util.Objects;

/**
 * Unified context-management policy derived from or extending a {@link ContextBudget}.
 *
 * @author kongweiguang
 * @param budget base model window and threshold budget
 * @param autoEnabled whether automatic threshold compaction runs before provider calls
 * @param safetyMarginTokens tokens subtracted from usable input to absorb estimator drift
 * @param keepRecentTokens target token budget of recent history retained verbatim
 * @param targetUtilization fraction of {@link #inputLimitTokens()} targeted after compaction
 * @param protectedToolTokens token budget protecting recent tool observations from pruning
 * @param maxSummaryTokens maximum output tokens requested for each summarization call
 * @param maxSummaryCalls maximum summarization calls permitted during a single compaction
 * @param observationPruningEnabled whether stale large tool observations may be pruned before summarizing
 * @param overflowRecoveryEnabled whether reactive compaction is attempted on provider overflow
 * @param maxOverflowRecoveryAttempts maximum reactive overflow recovery attempts per request
 */
public record ContextPolicy(
        ContextBudget budget,
        boolean autoEnabled,
        int safetyMarginTokens,
        int keepRecentTokens,
        double targetUtilization,
        int protectedToolTokens,
        int maxSummaryTokens,
        int maxSummaryCalls,
        boolean observationPruningEnabled,
        boolean overflowRecoveryEnabled,
        int maxOverflowRecoveryAttempts) {
    private static final int MAX_SAFETY_MARGIN_TOKENS = 2_048;
    private static final int MAX_KEEP_RECENT_TOKENS = 16_384;
    private static final double DEFAULT_TARGET_UTILIZATION = 0.55;
    private static final int MAX_PROTECTED_TOOL_TOKENS = 8_192;
    private static final int MIN_DEFAULT_SUMMARY_TOKENS = 256;
    private static final int MAX_DEFAULT_SUMMARY_TOKENS = 3_072;
    private static final int DEFAULT_MAX_SUMMARY_CALLS = 4;
    private static final int DEFAULT_MAX_OVERFLOW_RECOVERY_ATTEMPTS = 1;

    /** Rejects invalid token bounds and utilization fractions that would break compaction math. */
    public ContextPolicy {
        Objects.requireNonNull(budget, "budget");
        if (safetyMarginTokens < 0) {
            throw new IllegalArgumentException("safetyMarginTokens cannot be negative");
        }
        if (keepRecentTokens < 0) {
            throw new IllegalArgumentException("keepRecentTokens cannot be negative");
        }
        if (!Double.isFinite(targetUtilization) || targetUtilization <= 0.0 || targetUtilization > 1.0) {
            throw new IllegalArgumentException("targetUtilization must be in (0, 1]");
        }
        if (protectedToolTokens < 0) {
            throw new IllegalArgumentException("protectedToolTokens cannot be negative");
        }
        if (maxSummaryTokens <= 0) {
            throw new IllegalArgumentException("maxSummaryTokens must be positive");
        }
        if (maxSummaryCalls < 1) {
            throw new IllegalArgumentException("maxSummaryCalls must be at least 1");
        }
        if (maxOverflowRecoveryAttempts < 0) {
            throw new IllegalArgumentException("maxOverflowRecoveryAttempts cannot be negative");
        }
    }

    /** Returns the default policy derived from {@link ContextBudget#defaults()}. */
    public static ContextPolicy defaults() {
        return fromBudget(ContextBudget.defaults());
    }

    /**
     * Derives safe defaults from any valid {@link ContextBudget}, clamping token reserves so tiny
     * unit-test budgets never fail validation.
     *
     * <p>{@code targetUtilization} is clamped to {@code autoCompactThreshold} so compaction never
     * aims above its own trigger threshold.
     */
    public static ContextPolicy fromBudget(ContextBudget budget) {
        Objects.requireNonNull(budget, "budget");
        int usable = budget.usableInputTokens();
        int safetyMargin = Math.min(MAX_SAFETY_MARGIN_TOKENS, usable / 10);
        int keepRecent = Math.max(1, Math.min(MAX_KEEP_RECENT_TOKENS, usable / 2));
        double targetUtil = Math.min(DEFAULT_TARGET_UTILIZATION, budget.autoCompactThreshold());
        int protectedTools = Math.min(MAX_PROTECTED_TOOL_TOKENS, usable / 4);
        int maxSummary = Math.max(
                1,
                Math.min(
                        MAX_DEFAULT_SUMMARY_TOKENS,
                        Math.max(MIN_DEFAULT_SUMMARY_TOKENS, budget.outputReserveTokens())));
        return new ContextPolicy(
                budget,
                true,
                safetyMargin,
                keepRecent,
                targetUtil,
                protectedTools,
                maxSummary,
                DEFAULT_MAX_SUMMARY_CALLS,
                true,
                true,
                DEFAULT_MAX_OVERFLOW_RECOVERY_ATTEMPTS);
    }

    /** Returns the effective input limit after deducting the estimator safety margin. */
    public long inputLimitTokens() {
        return Math.max(1L, (long) budget.usableInputTokens() - safetyMarginTokens);
    }

    /** Returns the effective input token threshold that triggers automatic compaction. */
    public long triggerTokens() {
        return Math.max(1L, (long) Math.floor(inputLimitTokens() * budget.autoCompactThreshold()));
    }

    /** Returns the effective input token target aimed for after compaction completes. */
    public long targetTokens() {
        return Math.max(1L, (long) Math.floor(inputLimitTokens() * targetUtilization));
    }
}
