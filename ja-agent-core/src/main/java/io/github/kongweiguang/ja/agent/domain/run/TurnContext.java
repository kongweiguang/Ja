/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.run;

import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import java.util.List;
import java.util.Objects;

/**
 * Immutable completed-turn snapshot supplied to {@code afterTurn} middleware.
 *
 * @author kongweiguang
 */
public record TurnContext(
        String sessionId,
        String runId,
        int turnIndex,
        ModelRef model,
        ThinkingLevel thinkingLevel,
        Usage usage,
        AssistantMessage assistantMessage,
        List<ToolResultMessage> toolResults) {
    /** Takes a defensive result snapshot and rejects incomplete turn data. */
    public TurnContext {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(thinkingLevel, "thinkingLevel");
        Objects.requireNonNull(usage, "usage");
        Objects.requireNonNull(assistantMessage, "assistantMessage");
        Objects.requireNonNull(toolResults, "toolResults");
        toolResults = List.copyOf(toolResults);
        if (turnIndex <= 0) {
            throw new IllegalArgumentException("Completed turnIndex must be positive");
        }
    }

    /** Returns the base run snapshot without completed-turn payloads. */
    public RunContext runContext() {
        return new RunContext(sessionId, runId, turnIndex, model, thinkingLevel, usage);
    }
}
