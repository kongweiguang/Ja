/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.StopReason;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.infrastructure.provider.MockModelProvider;
import io.github.kongweiguang.ja.agent.domain.middleware.TurnDecision;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ToolExecutionMode;
import io.github.kongweiguang.ja.agent.domain.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.domain.tool.ToolFunction;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.domain.tool.Tools;
import io.github.kongweiguang.ja.agent.support.AgentTestSupport;
import io.github.kongweiguang.ja.agent.support.ScriptedMockProvider;
import io.github.kongweiguang.ja.agent.support.StopReasonMockProvider;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Regression tests for multi-turn execution and the core tool-batch safety invariants.
 *
 * @author kongweiguang
 */
class AgentLoopTest {
    /** Verifies a tool turn followed by a final assistant turn and closed persisted history. */
    @Test
    void multiTurnConversationClosesToolPair() throws Exception {
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueueToolCall("call-1", "echo", JsonObject.empty())
                .enqueueText("done");
        AgentTool echo = tool("echo", ToolFlags.defaults(), (context, arguments, cancellation, updates) ->
                CompletableFuture.completedFuture(ToolResult.text("tool-ok")));
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider).tool(echo).build()) {
            AgentSession session = runtime.openSession();
            AgentResult result = AgentTestSupport.await(session.prompt("start"));

            assertEquals(RunState.COMPLETED, result.state());
            assertEquals(2, result.turns());
            assertEquals("done", result.finalMessage().text());
            assertEquals(4, result.newMessages().size());
            List<ToolResultMessage> results = AgentTestSupport.toolResults(session);
            assertEquals(1, results.size());
            assertEquals("call-1", results.getFirst().toolCallId());
            assertEquals("tool-ok", AgentTestSupport.text(results.getFirst()));
            assertEquals(4, AgentTestSupport.messages(session).size());
        }
    }

    /** Forces the second call to finish while the first is blocked, then verifies original-order persistence. */
    @Test
    void parallelExecutionPersistsResultsInAssistantOrder() throws Exception {
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch secondStarted = new CountDownLatch(1);
        CountDownLatch allowFirst = new CountDownLatch(1);
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueue(new MockModelProvider()
                        .enqueueToolCall("call-1", "first", JsonObject.empty())
                        .enqueueToolCall("call-2", "second", JsonObject.empty()))
                .enqueueText("done");
        AgentTool first = tool("first", ToolFlags.defaults(), (context, arguments, cancellation, updates) -> {
            firstStarted.countDown();
            await(allowFirst);
            return CompletableFuture.completedFuture(ToolResult.text("first-result"));
        });
        AgentTool second = tool("second", ToolFlags.defaults(), (context, arguments, cancellation, updates) -> {
            secondStarted.countDown();
            return CompletableFuture.completedFuture(ToolResult.text("second-result"));
        });
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider).tool(first).tool(second).build()) {
            AgentSession session = runtime.openSession();
            AgentRun run = session.prompt("start");
            try {
                assertTrue(firstStarted.await(5, TimeUnit.SECONDS));
                assertTrue(secondStarted.await(5, TimeUnit.SECONDS));
            } finally {
                allowFirst.countDown();
            }
            AgentResult result = AgentTestSupport.await(run);

            assertEquals(RunState.COMPLETED, result.state());
            List<ToolResultMessage> results = AgentTestSupport.toolResults(session);
            assertEquals(List.of("call-1", "call-2"), results.stream().map(ToolResultMessage::toolCallId).toList());
            assertEquals(
                    List.of("first-result", "second-result"),
                    results.stream().map(AgentTestSupport::text).toList());
        }
    }

    /** Verifies one non-concurrency-safe call forces the whole batch to run sequentially. */
    @Test
    void concurrencySafeFalseForcesSequentialExecution() throws Exception {
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch secondStarted = new CountDownLatch(1);
        CountDownLatch allowFirst = new CountDownLatch(1);
        List<String> executionOrder = Collections.synchronizedList(new java.util.ArrayList<>());
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueue(new MockModelProvider()
                        .enqueueToolCall("call-1", "first", JsonObject.empty())
                        .enqueueToolCall("call-2", "second", JsonObject.empty()))
                .enqueueText("done");
        AgentTool first = tool(
                "first",
                ToolFlags.builder().concurrencySafe(false).build(),
                (context, arguments, cancellation, updates) -> {
                    executionOrder.add("first-start");
                    firstStarted.countDown();
                    await(allowFirst);
                    executionOrder.add("first-end");
                    return CompletableFuture.completedFuture(ToolResult.text("first"));
                });
        AgentTool second = tool("second", ToolFlags.defaults(), (context, arguments, cancellation, updates) -> {
            executionOrder.add("second");
            secondStarted.countDown();
            return CompletableFuture.completedFuture(ToolResult.text("second"));
        });
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider).tool(first).tool(second).build()) {
            AgentSession session = runtime.openSession();
            AgentRun run = session.prompt("start");
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS));
            assertFalse(secondStarted.await(150, TimeUnit.MILLISECONDS));
            allowFirst.countDown();
            AgentResult result = AgentTestSupport.await(run);

            assertEquals(RunState.COMPLETED, result.state());
            assertEquals(List.of("first-start", "first-end", "second"), executionOrder);
        } finally {
            allowFirst.countDown();
        }
    }

    /** Verifies LENGTH produces error results for every call and never invokes the tool. */
    @Test
    void lengthStopProhibitsToolExecution() throws Exception {
        AtomicInteger executions = new AtomicInteger();
        ScriptedMockProvider scripts = new ScriptedMockProvider()
                .enqueueToolCall("call-1", "danger", JsonObject.empty())
                .enqueueText("recovered");
        StopReasonMockProvider provider = new StopReasonMockProvider(scripts, StopReason.LENGTH);
        AgentTool danger = tool("danger", ToolFlags.defaults(), (context, arguments, cancellation, updates) -> {
            executions.incrementAndGet();
            return CompletableFuture.completedFuture(ToolResult.text("must-not-run"));
        });
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider).tool(danger).build()) {
            AgentSession session = runtime.openSession();
            AgentResult result = AgentTestSupport.await(session.prompt("start"));

            assertEquals(RunState.COMPLETED, result.state());
            assertEquals(0, executions.get());
            List<ToolResultMessage> results = AgentTestSupport.toolResults(session);
            assertEquals(1, results.size());
            assertTrue(results.getFirst().isError());
            assertTrue(AgentTestSupport.text(results.getFirst()).contains("output token limit"));
            assertEquals("recovered", result.finalMessage().text());
        }
    }

    /** Verifies abort is responsive even when user tool code blocks synchronously and ignores its token. */
    @Test
    void abortClosesRunningAndUnexecutedCalls() throws Exception {
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch allowFirst = new CountDownLatch(1);
        AtomicInteger secondExecutions = new AtomicInteger();
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueue(new MockModelProvider()
                        .enqueueToolCall("call-1", "first", JsonObject.empty())
                        .enqueueToolCall("call-2", "second", JsonObject.empty()));
        AgentTool first = tool("first", ToolFlags.defaults(), (context, arguments, cancellation, updates) -> {
            firstStarted.countDown();
            await(allowFirst);
            return CompletableFuture.completedFuture(ToolResult.text("late-result"));
        });
        AgentTool second = tool("second", ToolFlags.defaults(), (context, arguments, cancellation, updates) -> {
            secondExecutions.incrementAndGet();
            return CompletableFuture.completedFuture(ToolResult.text("second"));
        });
        AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .tool(first)
                .tool(second)
                .toolExecutionMode(ToolExecutionMode.SEQUENTIAL)
                .build();
        try {
            AgentSession session = runtime.openSession();
            AgentRun run = session.prompt("start");
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS));
            run.abort("test abort");
            AgentResult result = run.result().toCompletableFuture().get(2, TimeUnit.SECONDS);

            assertEquals(RunState.CANCELLED, result.state());
            assertEquals(1, allowFirst.getCount());
            assertEquals(0, secondExecutions.get());
            List<ToolResultMessage> results = AgentTestSupport.toolResults(session);
            assertEquals(2, results.size());
            assertEquals(List.of("call-1", "call-2"), results.stream().map(ToolResultMessage::toolCallId).toList());
            assertTrue(results.stream().allMatch(ToolResultMessage::isError));
            assertTrue(AgentTestSupport.text(results.get(0)).contains("outcome may be unknown"));
            assertEquals("Operation aborted", AgentTestSupport.text(results.get(1)));
        } finally {
            allowFirst.countDown();
            runtime.close();
        }
    }

    /** Verifies an explicit turn circuit breaker fails transparently instead of looping forever. */
    @Test
    void maxTurnsBreaksContinuousContinuation() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        ScriptedMockProvider provider = new ScriptedMockProvider().enqueueText("start");
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .maxTurns(3)
                .middleware(new io.github.kongweiguang.ja.agent.domain.middleware.AgentMiddleware() {
                    @Override
                    public io.github.kongweiguang.ja.ai.domain.model.CompletionRequest prepareRequest(
                            io.github.kongweiguang.ja.agent.domain.run.RunContext context,
                            io.github.kongweiguang.ja.ai.domain.model.CompletionRequest request) {
                        requests.incrementAndGet();
                        return request;
                    }

                    @Override
                    public Optional<TurnDecision> afterTurn(
                            io.github.kongweiguang.ja.agent.domain.run.TurnContext context) {
                        return Optional.of(new TurnDecision.Continue());
                    }
                })
                .build()) {
            AgentSession session = runtime.openSession();
            AgentResult result = AgentTestSupport.await(session.prompt("start"));

            assertEquals(RunState.FAILED, result.state());
            assertEquals(3, result.turns());
            assertEquals(3, requests.get());
            assertTrue(result.errorMessage().contains("maxTurns"));
        }
    }

    /** Creates a permissive empty-object schema around one functional tool. */
    private static AgentTool tool(String name, ToolFlags flags, ToolFunction function) {
        JsonObject schema = JsonObject.builder()
                .put("type", "object")
                .put("properties", JsonObject.empty())
                .put("additionalProperties", true)
                .build();
        return Tools.define(name, name, schema, flags, function);
    }

    /** Waits for a test latch and restores interruption if the runtime is closed early. */
    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted", error);
        }
    }
}
