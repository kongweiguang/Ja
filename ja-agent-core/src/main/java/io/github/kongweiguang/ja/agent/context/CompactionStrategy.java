/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.context;

import io.github.kongweiguang.ja.agent.profile.BudgetReserver;
import io.github.kongweiguang.ja.agent.session.SessionTree;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.time.Duration;
import java.time.Instant;

/**
 * Open compaction policy which returns an explicit {@link CompactionOutcome} rather than mutating
 * historical session entries.
 *
 * @author kongweiguang
 */
public interface CompactionStrategy {
    /**
     * Executes policy-driven compaction returning an outcome covering applied, skipped, failed, and
     * cancelled paths while preserving any summary token usage already consumed.
     */
    CompactionOutcome compact(
            SessionTree tree,
            ContextPolicy policy,
            CompactionRequest request,
            long fixedRequestTokens,
            long currentEffectiveTokens,
            EstimateSource estimateSource,
            CancellationToken cancellation);

    /**
     * Executes policy-driven compaction with optional model-aware budget reservation forwarded to
     * the underlying {@link SummaryGenerator}.
     *
     * <p>When {@code budgetReserver} is a {@code BudgetTracker}, model-backed summarizers reserve
     * and settle each summary chunk call directly against the summary model's {@code ModelRef}, so
     * callers must not re-charge {@link CompactionOutcome#summaryUsage()} against the primary model.
     */
    default CompactionOutcome compact(
            SessionTree tree,
            ContextPolicy policy,
            CompactionRequest request,
            long fixedRequestTokens,
            long currentEffectiveTokens,
            EstimateSource estimateSource,
            BudgetReserver budgetReserver,
            CancellationToken cancellation) {
        return compact(
                tree,
                policy,
                request,
                fixedRequestTokens,
                currentEffectiveTokens,
                estimateSource,
                cancellation);
    }

    /**
     * Executes policy-driven compaction forwarding optional budget reservation, absolute request
     * deadline, and per-attempt TTFT timeout into the underlying {@link SummaryGenerator}.
     *
     * <p>Defaults to the 8-argument overload so custom strategies stay source-compatible.
     */
    default CompactionOutcome compact(
            SessionTree tree,
            ContextPolicy policy,
            CompactionRequest request,
            long fixedRequestTokens,
            long currentEffectiveTokens,
            EstimateSource estimateSource,
            BudgetReserver budgetReserver,
            Instant deadline,
            Duration ttftTimeout,
            CancellationToken cancellation) {
        return compact(
                tree,
                policy,
                request,
                fixedRequestTokens,
                currentEffectiveTokens,
                estimateSource,
                budgetReserver,
                cancellation);
    }
}
