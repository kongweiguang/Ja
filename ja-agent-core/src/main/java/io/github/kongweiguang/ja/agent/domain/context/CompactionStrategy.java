/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.context;

import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.agent.domain.session.CompactionPayload;
import io.github.kongweiguang.ja.agent.domain.session.SessionTree;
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
}
