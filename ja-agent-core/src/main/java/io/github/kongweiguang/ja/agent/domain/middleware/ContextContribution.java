/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.middleware;

import java.util.Objects;

/**
 * Bounded dynamic context fragment contributed once per turn and reused across compaction replans.
 *
 * @author kongweiguang
 * @param source non-blank logical contributor identifier for diagnostics and attribution
 * @param content non-null text payload to append to the dynamic suffix
 * @param priority ordering priority defined by the request planner
 * @param maxTokens token budget ceiling ({@code >= 0}) applied to this contribution
 * @param scope optional logical scope tag; may be {@code null} when unscoped
 */
public record ContextContribution(
        String source,
        String content,
        int priority,
        int maxTokens,
        String scope) {
    /**
     * Enforces non-blank attribution, non-null content, and a non-negative token cap so request
     * planning can deterministically budget and attribute dynamic context.
     */
    public ContextContribution {
        Objects.requireNonNull(source, "source");
        if (source.isBlank()) {
            throw new IllegalArgumentException("source cannot be blank");
        }
        Objects.requireNonNull(content, "content");
        if (maxTokens < 0) {
            throw new IllegalArgumentException("maxTokens cannot be negative");
        }
    }
}
