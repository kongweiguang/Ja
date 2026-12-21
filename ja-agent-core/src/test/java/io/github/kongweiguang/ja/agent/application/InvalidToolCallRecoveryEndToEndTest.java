/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.domain.tool.Tools;
import io.github.kongweiguang.ja.agent.support.AgentTestSupport;
import io.github.kongweiguang.ja.agent.support.ScriptedMockProvider;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

/**
 * P1-01 end-to-end regression: a model emitting malformed tool-call JSON must not permanently
 * poison subsequent conversations. The framework persists the invalid call plus a corrective
 * error {@link ToolResultMessage}; on the next turn {@link io.github.kongweiguang.ja.agent.domain.context.ContextProjection}
 * projects a protocol-valid empty-argument call so every provider serializer accepts the history
 * and the model receives the corrective error.
 *
 * @author kongweiguang
 */
class InvalidToolCallRecoveryEndToEndTest {

    /**
     * Turn 1 emits an invalid tool call; the framework persists it with an error result.
     * Turn 2 (same run) and a follow-up {@code session.prompt} on the same session both
     * succeed because the projection sanitizes the historical invalid call.
     */
    @Test
    void malformedToolCallDoesNotPoisonSubsequentTurnsOrPrompts() throws Exception {
        ScriptedMockProvider provider = new ScriptedMockProvider()
                // Turn 1: model emits malformed tool-call JSON.
                .enqueueInvalidToolCall("call-bad", "echo", "Malformed JSON object (raw length=17)")
                // Turn 2: model receives the corrective error and recovers with a valid call.
                .enqueueToolCall("call-good", "echo", JsonObject.builder().put("msg", "hi").build())
                // Turn 3: model produces the final answer.
                .enqueueText("recovered")
                // Follow-up prompt turn 1: another valid tool call.
                .enqueueToolCall("call-followup", "echo", JsonObject.builder().put("msg", "again").build())
                // Follow-up prompt turn 2: final answer.
                .enqueueText("follow-up done");

        AgentTool echo = Tools.define(
                "echo",
                "Echo",
                JsonObject.builder()
                        .put("type", "object")
                        .put("properties", JsonObject.empty())
                        .put("additionalProperties", true)
                        .build(),
                ToolFlags.defaults(),
                (context, arguments, cancellation, updates) ->
                        CompletableFuture.completedFuture(ToolResult.text("echoed")));

        try (AgentRuntime runtime = AgentTestSupport.runtime(provider).tool(echo).build()) {
            AgentSession session = runtime.openSession();

            // First run: invalid call -> error result -> recovery -> completion.
            AgentRun run = session.prompt("start");
            AgentResult result = AgentTestSupport.await(run);
            assertEquals(RunState.COMPLETED, result.state(),
                    "Run must complete despite the initial malformed tool call");

            // Verify the durable history retains the invalid call for audit fidelity.
            List<ToolResultMessage> results = AgentTestSupport.toolResults(session);
            assertFalse(results.isEmpty(), "Tool results must be persisted");
            assertTrue(results.get(0).isError(),
                    "The first tool result must be the corrective error for the invalid call");

            // Verify the model-visible projection contains zero invalid tool calls.
            List<Message> projected = AgentTestSupport.messages(session);
            long invalidCount = projected.stream()
                    .filter(AssistantMessage.class::isInstance)
                    .map(AssistantMessage.class::cast)
                    .flatMap(a -> a.toolCalls().stream())
                    .filter(ToolCall::hasArgumentsError)
                    .count();
            assertEquals(0, invalidCount,
                    "Projected history must contain zero invalid tool calls after sanitization");

            // Follow-up prompt on the SAME session must also succeed cleanly.
            AgentRun followUp = session.prompt("next question");
            AgentResult followUpResult = AgentTestSupport.await(followUp);
            assertEquals(RunState.COMPLETED, followUpResult.state(),
                    "Follow-up prompt on the same session must succeed without "
                            + "'Cannot replay invalid tool call arguments'");

            // The projection after the follow-up must still be clean.
            List<Message> projectedAfter = AgentTestSupport.messages(session);
            long invalidAfter = projectedAfter.stream()
                    .filter(AssistantMessage.class::isInstance)
                    .map(AssistantMessage.class::cast)
                    .flatMap(a -> a.toolCalls().stream())
                    .filter(ToolCall::hasArgumentsError)
                    .count();
            assertEquals(0, invalidAfter,
                    "Projection after follow-up prompt must still contain zero invalid calls");
        }
    }
}
