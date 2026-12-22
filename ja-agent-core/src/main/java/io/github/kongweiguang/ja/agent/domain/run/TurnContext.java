/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.run;

import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import java.util.List;
import java.util.Objects;

/**
 * Immutable per-turn context supplied to planners, context contributors, and {@code afterTurn} hooks.
 *
 * <p>{@code assistantMessage} is {@code null} during pre-call planning phases and populated once the
 * assistant message completes; {@code toolResults} defaults to an immutable empty list when absent.
 *
 * @author kongweiguang
 * @param sessionKey owning tenant-scoped session key
 * @param runKey owning tenant-scoped run key matching {@code sessionKey}
 * @param turnIndex zero-based or one-based non-negative turn index
 * @param model effective model route for this turn
 * @param thinkingLevel effective reasoning level for this turn
 * @param turnUsage usage attributed to this turn
 * @param totalUsage accumulated run usage including prior turns
 * @param profileId optional active profile identifier
 * @param assistantMessage completed assistant message when available, otherwise {@code null}
 * @param toolResults original-order tool results produced in this turn
 */
public record TurnContext(
        SessionKey sessionKey,
        RunKey runKey,
        int turnIndex,
        ModelRef model,
        ThinkingLevel thinkingLevel,
        Usage turnUsage,
        Usage totalUsage,
        String profileId,
        AssistantMessage assistantMessage,
        List<ToolResultMessage> toolResults) {
    /** Validates key consistency, required metadata, and snapshots non-null tool results. */
    public TurnContext {
        Objects.requireNonNull(sessionKey, "sessionKey");
        Objects.requireNonNull(runKey, "runKey");
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(thinkingLevel, "thinkingLevel");
        Objects.requireNonNull(turnUsage, "turnUsage");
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
        toolResults = toolResults == null ? List.of() : List.copyOf(toolResults);
    }

    /** Returns the owning session identifier. */
    public String sessionId() {
        return sessionKey.sessionId();
    }

    /** Returns the owning run identifier. */
    public String runId() {
        return runKey.runId();
    }

    /** Returns the base run snapshot without per-turn payloads. */
    public RunContext runContext() {
        return new RunContext(
                sessionKey, runKey, turnIndex, model, thinkingLevel, totalUsage, profileId);
    }
}
