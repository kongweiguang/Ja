/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.context;

import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.agent.domain.session.CompactionPayload;
import io.github.kongweiguang.ja.agent.domain.session.SessionTree;
import java.util.Objects;
import java.util.Optional;

/**
 * Open compaction policy which returns a boundary to append rather than mutating historical entries.
 *
 * @author kongweiguang
 */
public interface CompactionStrategy {
    /** Returns a compaction boundary when the budget threshold and safe-cut rules are satisfied. */
    Optional<CompactionPayload> compact(SessionTree tree, ContextBudget budget);

    /** Requests a manual compaction; implementations may ignore the automatic threshold but not safety rules. */
    default Optional<CompactionPayload> compactNow(SessionTree tree, ContextBudget budget) {
        return compact(tree, budget);
    }

    /** Compacts with explicit cancellation for model-backed summary generators. */
    default Optional<CompactionPayload> compact(
            SessionTree tree, ContextBudget budget, CancellationToken cancellation) {
        return compact(tree, budget);
    }

    /** Manually compacts with explicit cancellation for model-backed summary generators. */
    default Optional<CompactionPayload> compactNow(
            SessionTree tree, ContextBudget budget, CancellationToken cancellation) {
        return compactNow(tree, budget);
    }

    /**
     * Executes policy-driven compaction returning an explicit applied boundary or skip reason.
     *
     * <p>The default delegates to legacy budget overloads so existing custom strategies continue to
     * compile while {@link DefaultCompactionStrategy} supplies full planning and metadata.
     */
    default CompactionResult compact(
            SessionTree tree,
            ContextPolicy policy,
            CompactionRequest request,
            long fixedRequestTokens,
            long currentEffectiveTokens,
            EstimateSource estimateSource,
            CancellationToken cancellation) {
        Objects.requireNonNull(tree, "tree");
        Objects.requireNonNull(policy, "policy");
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(estimateSource, "estimateSource");
        Objects.requireNonNull(cancellation, "cancellation");
        if (request.trigger() == CompactionTrigger.THRESHOLD && !policy.autoEnabled()) {
            return new CompactionResult.Skipped(
                    CompactionResult.SkipReason.DISABLED, ContextUsage.empty(policy));
        }
        Optional<CompactionPayload> payload = request.trigger() == CompactionTrigger.THRESHOLD
                ? compact(tree, policy.budget(), cancellation)
                : compactNow(tree, policy.budget(), cancellation);
        if (payload.isPresent()) {
            return new CompactionResult.Applied(
                    payload.get().firstKeptEntryId(), payload.get(), request.trigger());
        }
        return new CompactionResult.Skipped(
                CompactionResult.SkipReason.NOTHING_TO_COMPACT, ContextUsage.empty(policy));
    }
}
