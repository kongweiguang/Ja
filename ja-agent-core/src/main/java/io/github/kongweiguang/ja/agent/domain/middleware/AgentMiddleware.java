/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.middleware;

import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.run.RunContext;
import io.github.kongweiguang.ja.agent.domain.run.TurnContext;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.ai.domain.stream.EventSubscriber;
import java.util.List;
import java.util.Optional;

/**
 * Five-point Chain-of-Responsibility contract with no-op defaults and deterministic ordering.
 *
 * @author kongweiguang
 */
public interface AgentMiddleware {
    /** Returns the ascending chain order; equal orders retain registration order. */
    default int order() {
        return 0;
    }

    /** Transforms projected messages before request assembly. */
    default List<Message> transformContext(RunContext context, List<Message> messages) {
        return messages;
    }

    /** Transforms the fully assembled request immediately before provider invocation. */
    default CompletionRequest prepareRequest(RunContext context, CompletionRequest request) {
        return request;
    }

    /** Evaluates preflight policy and may transform arguments, which are then revalidated. */
    default GuardrailDecision beforeToolCall(
            ToolCallContext context, AgentTool tool, JsonObject arguments) {
        return new GuardrailDecision.Allow();
    }

    /** Transforms one final tool result before output projection and persistence. */
    default ToolResult afterToolCall(
            ToolCallContext context,
            AgentTool tool,
            JsonObject arguments,
            ToolResult result) {
        return result;
    }

    /** Returns an optional continuation decision after a complete turn. */
    default Optional<TurnDecision> afterTurn(TurnContext context) {
        return Optional.empty();
    }

    /** Returns an optional per-run lifecycle subscriber registered before RunStarted is emitted. */
    default Optional<EventSubscriber<AgentEvent>> observeRun(SessionKey key, String runId) {
        return Optional.empty();
    }
}
