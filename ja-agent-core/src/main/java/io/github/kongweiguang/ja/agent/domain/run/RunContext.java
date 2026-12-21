/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.run;

import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import java.util.Objects;

/**
 * Immutable run and current-turn snapshot passed explicitly through middleware and tool execution.
 *
 * @author kongweiguang
 * @param sessionId owning session
 * @param runId owning run
 * @param turnIndex zero before the first turn, then one-based turn index
 * @param model effective model route
 * @param thinkingLevel effective reasoning level
 * @param usage accumulated usage snapshot
 */
public record RunContext(
        String sessionId,
        String runId,
        int turnIndex,
        ModelRef model,
        ThinkingLevel thinkingLevel,
        Usage usage) {
    /** Rejects incomplete context and negative turn indexes. */
    public RunContext {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(thinkingLevel, "thinkingLevel");
        Objects.requireNonNull(usage, "usage");
        if (turnIndex < 0) {
            throw new IllegalArgumentException("turnIndex cannot be negative");
        }
    }

    /** Returns a copy for the next turn without sharing mutable cursor state. */
    public RunContext withTurnIndex(int nextTurnIndex) {
        return new RunContext(sessionId, runId, nextTurnIndex, model, thinkingLevel, usage);
    }

    /** Returns a copy with refreshed accumulated usage. */
    public RunContext withUsage(Usage nextUsage) {
        return new RunContext(sessionId, runId, turnIndex, model, thinkingLevel, nextUsage);
    }
}
