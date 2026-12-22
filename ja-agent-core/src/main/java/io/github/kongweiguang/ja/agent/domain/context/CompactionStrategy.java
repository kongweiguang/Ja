/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.context;

import io.github.kongweiguang.ja.agent.domain.session.SessionTree;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;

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
}
