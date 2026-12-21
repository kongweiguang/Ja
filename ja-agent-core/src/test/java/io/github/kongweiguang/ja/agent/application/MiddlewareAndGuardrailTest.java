/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.agent.domain.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.domain.middleware.GuardrailDecision;
import io.github.kongweiguang.ja.agent.domain.middleware.TurnDecision;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.RunContext;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.run.TurnContext;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.domain.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.domain.tool.ToolFunction;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.domain.tool.Tools;
import io.github.kongweiguang.ja.agent.support.AgentTestSupport;
import io.github.kongweiguang.ja.agent.support.ScriptedMockProvider;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Verifies the five middleware points and guardrail deny/transform safety semantics.
 *
 * @author kongweiguang
 */
class MiddlewareAndGuardrailTest {
    /** Verifies ascending order at every middleware point across both model turns. */
    @Test
    void middlewareChainRunsFivePointsInOrder() throws Exception {
        List<String> calls = Collections.synchronizedList(new ArrayList<>());
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueueToolCall("call-1", "echo", JsonObject.empty())
                .enqueueText("done");
        AgentTool echo = tool("echo", permissiveSchema(), (context, arguments, cancellation, updates) ->
                CompletableFuture.completedFuture(ToolResult.text("ok")));
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .tool(echo)
                .middleware(recordingMiddleware("m20", 20, calls))
                .middleware(recordingMiddleware("m10", 10, calls))
                .build()) {
            AgentResult result = AgentTestSupport.await(runtime.openSession().prompt("start"));

            assertEquals(RunState.COMPLETED, result.state());
            assertEquals(
                    List.of(
                            "m10:transform", "m20:transform",
                            "m10:prepare", "m20:prepare",
                            "m10:before", "m20:before",
                            "m10:after", "m20:after",
                            "m10:afterTurn", "m20:afterTurn",
                            "m10:transform", "m20:transform",
                            "m10:prepare", "m20:prepare",
                            "m10:afterTurn", "m20:afterTurn"),
                    calls);
        }
    }

    /** Verifies Deny skips execution and returns the reason as a tool result to the next model turn. */
    @Test
    void denyPreventsExecutionAndFeedsErrorBack() throws Exception {
        AtomicInteger executions = new AtomicInteger();
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueueToolCall("call-1", "danger", JsonObject.empty())
                .enqueueText("feedback-received");
        AgentTool danger = tool("danger", permissiveSchema(), (context, arguments, cancellation, updates) -> {
            executions.incrementAndGet();
            return CompletableFuture.completedFuture(ToolResult.text("must-not-run"));
        });
        List<CompletionRequest> requests = Collections.synchronizedList(new ArrayList<>());
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .tool(danger)
                .guardrail((context, tool, arguments) -> new GuardrailDecision.Deny("blocked by test", false))
                .middleware(captureRequests(requests))
                .build()) {
            AgentSession session = runtime.openSession();
            AgentResult result = AgentTestSupport.await(session.prompt("start"));

            assertEquals(RunState.COMPLETED, result.state());
            assertEquals(0, executions.get());
            assertEquals(2, result.turns());
            assertTrue(AgentTestSupport.text(AgentTestSupport.toolResults(session).getFirst())
                    .contains("blocked by test"));
            Message lastMessage = requests.get(1).messages().getLast();
            assertTrue(lastMessage instanceof ToolResultMessage);
            assertTrue(((ToolResultMessage) lastMessage).isError());
        }
    }

    /** Verifies a transformed value is rejected immediately when it violates the original Schema. */
    @Test
    void transformRevalidatesAndRejectsInvalidArguments() throws Exception {
        AtomicInteger executions = new AtomicInteger();
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueueToolCall("call-1", "number", JsonObject.builder().put("value", 1).build())
                .enqueueText("invalid-transform");
        AgentTool number = tool("number", integerSchema(), (context, arguments, cancellation, updates) -> {
            executions.incrementAndGet();
            return CompletableFuture.completedFuture(ToolResult.text("must-not-run"));
        });
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .tool(number)
                .guardrail((context, tool, arguments) -> new GuardrailDecision.Transform(
                        JsonObject.builder().put("value", "wrong").build()))
                .build()) {
            AgentSession session = runtime.openSession();
            AgentResult result = AgentTestSupport.await(session.prompt("start"));

            assertEquals(RunState.COMPLETED, result.state());
            assertEquals(0, executions.get());
            assertTrue(AgentTestSupport.text(AgentTestSupport.toolResults(session).getFirst())
                    .contains("Transformed tool arguments failed Schema validation"));
        }
    }

    /** Verifies a valid transformation is rebound to the actual tool invocation. */
    @Test
    void validTransformUsesUpdatedArguments() throws Exception {
        AtomicReference<Integer> received = new AtomicReference<>();
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueueToolCall("call-1", "number", JsonObject.builder().put("value", 1).build())
                .enqueueText("done");
        AgentTool number = tool("number", integerSchema(), (context, arguments, cancellation, updates) -> {
            received.set(arguments.getInt("value"));
            return CompletableFuture.completedFuture(ToolResult.text("updated"));
        });
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .tool(number)
                .guardrail((context, tool, arguments) -> new GuardrailDecision.Transform(
                        JsonObject.builder().put("value", 2).build()))
                .build()) {
            AgentSession session = runtime.openSession();
            AgentResult result = AgentTestSupport.await(session.prompt("start"));

            assertEquals(RunState.COMPLETED, result.state());
            assertEquals(2, received.get());
            assertEquals("updated", AgentTestSupport.text(AgentTestSupport.toolResults(session).getFirst()));
        }
    }

    /** Records all five points with a stable middleware order. */
    private static AgentMiddleware recordingMiddleware(String name, int order, List<String> calls) {
        return new AgentMiddleware() {
            @Override
            public int order() {
                return order;
            }

            @Override
            public List<Message> transformContext(RunContext context, List<Message> messages) {
                calls.add(name + ":transform");
                return messages;
            }

            @Override
            public CompletionRequest prepareRequest(RunContext context, CompletionRequest request) {
                calls.add(name + ":prepare");
                return request;
            }

            @Override
            public GuardrailDecision beforeToolCall(
                    ToolCallContext context, AgentTool tool, JsonObject arguments) {
                calls.add(name + ":before");
                return new GuardrailDecision.Allow();
            }

            @Override
            public ToolResult afterToolCall(
                    ToolCallContext context, AgentTool tool, JsonObject arguments, ToolResult result) {
                calls.add(name + ":after");
                return result;
            }

            @Override
            public Optional<TurnDecision> afterTurn(TurnContext context) {
                calls.add(name + ":afterTurn");
                return Optional.empty();
            }
        };
    }

    /** Captures requests for model-feedback assertions. */
    private static AgentMiddleware captureRequests(List<CompletionRequest> requests) {
        return new AgentMiddleware() {
            @Override
            public CompletionRequest prepareRequest(RunContext context, CompletionRequest request) {
                requests.add(request);
                return request;
            }
        };
    }

    /** Creates a functional tool around an explicit schema. */
    private static AgentTool tool(String name, JsonObject schema, ToolFunction function) {
        return Tools.define(name, name, schema, ToolFlags.defaults(), function);
    }

    /** Returns a permissive object schema. */
    private static JsonObject permissiveSchema() {
        return JsonObject.builder()
                .put("type", "object")
                .put("properties", JsonObject.empty())
                .put("additionalProperties", true)
                .build();
    }

    /** Returns a closed schema requiring one integer value. */
    private static JsonObject integerSchema() {
        return JsonObject.builder()
                .put("type", "object")
                .put("properties", JsonObject.builder()
                        .put("value", JsonObject.builder().put("type", "integer").build())
                        .build())
                .put("required", JsonArray.of(JsonValue.of("value")))
                .put("additionalProperties", false)
                .build();
    }
}
