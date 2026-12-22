/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.run;

import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import java.util.Objects;

/**
 * Immutable run snapshot passed explicitly through planning, middleware, and tool execution.
 *
 * @author kongweiguang
 * @param sessionKey owning tenant-scoped session key
 * @param runKey owning tenant-scoped run key matching {@code sessionKey}
 * @param turnIndex zero before the first turn, then one-based turn index
 * @param model effective model route
 * @param thinkingLevel effective reasoning level
 * @param totalUsage accumulated run token usage snapshot
 * @param profileId optional active profile identifier
 */
public record RunContext(
        SessionKey sessionKey,
        RunKey runKey,
        int turnIndex,
        ModelRef model,
        ThinkingLevel thinkingLevel,
        Usage totalUsage,
        String profileId) {
    /** Validates key consistency, required metadata, and non-negative turn indexes. */
    public RunContext {
        Objects.requireNonNull(sessionKey, "sessionKey");
        Objects.requireNonNull(runKey, "runKey");
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(thinkingLevel, "thinkingLevel");
        Objects.requireNonNull(totalUsage, "totalUsage");
        if (!sessionKey.equals(runKey.sessionKey())) {
            throw new IllegalArgumentException("runKey.sessionKey() must match sessionKey");
        }
        if (turnIndex < 0) {
            throw new IllegalArgumentException("turnIndex cannot be negative");
        }
        if (profileId != null && profileId.isBlank()) {
            throw new IllegalArgumentException("profileId cannot be blank when provided");
        }
    }

    /** Returns the owning session identifier. */
    public String sessionId() {
        return sessionKey.sessionId();
    }

    /** Returns the owning run identifier. */
    public String runId() {
        return runKey.runId();
    }

    /** Returns a copy for the next turn without sharing mutable cursor state. */
    public RunContext withTurnIndex(int nextTurnIndex) {
        return new RunContext(
                sessionKey, runKey, nextTurnIndex, model, thinkingLevel, totalUsage, profileId);
    }

    /** Returns a copy with refreshed accumulated usage. */
    public RunContext withTotalUsage(Usage nextTotalUsage) {
        return new RunContext(
                sessionKey, runKey, turnIndex, model, thinkingLevel, nextTotalUsage, profileId);
    }
}
