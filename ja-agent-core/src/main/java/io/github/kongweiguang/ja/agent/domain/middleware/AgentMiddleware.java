/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.middleware;

import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.run.RunKey;
import io.github.kongweiguang.ja.agent.domain.run.TurnContext;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.stream.EventSubscriber;
import java.util.List;
import java.util.Optional;

/**
 * Ordered Chain-of-Responsibility middleware contract with no-op defaults.
 *
 * <p>Post-assembly request mutation was intentionally removed in Ja 1.0 in favor of
 * {@link TurnPlanner} and {@link ContextContributor}, ensuring a single authoritative
 * {@code PlannedRequest} for routing, permissions, prompt caching, and budget accounting.
 *
 * @author kongweiguang
 */
public interface AgentMiddleware {
    /** Returns the ascending chain order; equal orders retain registration order. */
    default int order() {
        return 0;
    }

    /** Transforms projected messages before request assembly for the given turn. */
    default List<Message> transformContext(TurnContext context, List<Message> messages) {
        return messages;
    }

    /** Evaluates preflight policy and may deny, suspend, or transform arguments for revalidation. */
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

    /** Returns an optional per-run lifecycle subscriber registered before run start events fire. */
    default Optional<EventSubscriber<AgentEvent>> observeRun(RunKey runKey) {
        return Optional.empty();
    }
}
