/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.phase9;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.application.AgentRuntime;
import io.github.kongweiguang.ja.agent.application.AgentSession;
import io.github.kongweiguang.ja.agent.application.OutputContracts;
import io.github.kongweiguang.ja.agent.domain.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.domain.middleware.GuardrailDecision;
import io.github.kongweiguang.ja.agent.domain.middleware.TurnDecision;
import io.github.kongweiguang.ja.agent.domain.output.OutputContract;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunRequest;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.run.TurnContext;
import io.github.kongweiguang.ja.agent.domain.session.SessionBusyException;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ReplayPolicy;
import io.github.kongweiguang.ja.agent.domain.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.domain.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.StopReason;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Covers Ja 1.0 lifecycle gates {@code RT01-RT03}: session serialization vs cross-session
 * parallelism, tool-batch preflight and original-order closure, {@code StopReason.LENGTH}
 * non-execution, {@code returnDirect} + {@code afterTurn} + structured output, steering vs
 * follow-up dual loop, and {@code operationKey} idempotency.
 *
 * @author kongweiguang
 */
class RunEngineLifecycleTest {
    /** RT01: rejects overlapping runs inside one session while executing distinct sessions in parallel. */
    @Test
    void singleSessionSerialAndCrossSessionParallel() throws Exception {
        CountDownLatch s1Started = new CountDownLatch(1);
        CountDownLatch s2Started = new CountDownLatch(1);
        CountDownLatch releaseBoth = new CountDownLatch(1);

        Phase9TestFixtures.SessionRoutingProvider router =
                new Phase9TestFixtures.SessionRoutingProvider();
        router.register("s-1", new Phase9TestFixtures.ScriptedProvider().enqueue((req, cancel) -> {
            s1Started.countDown();
            awaitLatch(releaseBoth);
            return Phase9TestFixtures.ScriptedProvider.emitAssistant(
                    Phase9TestFixtures.assistantMessage(
                            List.of(io.github.kongweiguang.ja.ai.domain.model.TextContent.of("one")),
                            StopReason.STOP,
                            null,
                            req.model()),
                    List.of("one"),
                    null);
        }));
        router.register("s-2", new Phase9TestFixtures.ScriptedProvider().enqueue((req, cancel) -> {
            s2Started.countDown();
            awaitLatch(releaseBoth);
            return Phase9TestFixtures.ScriptedProvider.emitAssistant(
                    Phase9TestFixtures.assistantMessage(
                            List.of(io.github.kongweiguang.ja.ai.domain.model.TextContent.of("two")),
                            StopReason.STOP,
                            null,
                            req.model()),
                    List.of("two"),
                    null);
        }));

        try (AgentRuntime runtime = Phase9TestFixtures.runtime(router).build()) {
            AgentSession s1 = runtime.openSession(SessionKey.of("s-1"));
            AgentSession s2 = runtime.openSession(SessionKey.of("s-2"));

            AgentRun<String> run1 = s1.prompt("first");
            assertTrue(s1Started.await(5L, TimeUnit.SECONDS));
            assertThrows(SessionBusyException.class, () -> s1.prompt("overlapping"));

            AgentRun<String> run2 = s2.prompt("parallel");
            assertTrue(s2Started.await(5L, TimeUnit.SECONDS));

            releaseBoth.countDown();
            AgentResult<String> r1 = Phase9TestFixtures.await(run1);
            AgentResult<String> r2 = Phase9TestFixtures.await(run2);
            assertEquals("one", r1.finalMessage().text());
            assertEquals("two", r2.finalMessage().text());
        }
    }

    /** RT02: preflights every call before side effects and writes results in original assistant order. */
    @Test
    void toolBatchPreflightAndOriginalOrderPreserved() throws Exception {
        AtomicInteger sideEffects = new AtomicInteger();
        List<String> preflightSeen = new CopyOnWriteArrayList<>();

        AgentTool slowFirst = Phase9TestFixtures.readOnlyTool("slow_first", args -> {
            sideEffects.incrementAndGet();
            try {
                Thread.sleep(60L);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
            }
            return "result-1";
        });
        AgentTool fastSecond = Phase9TestFixtures.readOnlyTool("fast_second", args -> {
            sideEffects.incrementAndGet();
            return "result-2";
        });
        AgentMiddleware preflightRecorder = new AgentMiddleware() {
            @Override
            public GuardrailDecision beforeToolCall(
                    ToolCallContext context, AgentTool tool, JsonObject arguments) {
                preflightSeen.add(tool.definition().name() + ":" + sideEffects.get());
                return new GuardrailDecision.Allow();
            }
        };

        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueToolCalls(
                        StopReason.TOOL_USE,
                        ToolCall.of("call-1", "slow_first", JsonObject.empty()),
                        ToolCall.of("call-2", "fast_second", JsonObject.empty()))
                .enqueueText("done");

        try (AgentRuntime runtime = Phase9TestFixtures.runtime(provider)
                .tool(slowFirst)
                .tool(fastSecond)
                .middleware(preflightRecorder)
                .build()) {
            AgentSession session = runtime.openSession();
            AgentResult<String> result = Phase9TestFixtures.await(session.prompt("run both"));
            assertEquals(RunState.COMPLETED, result.state());
            assertEquals(List.of("slow_first:0", "fast_second:0"), preflightSeen);

            List<ToolResultMessage> results = Phase9TestFixtures.toolResults(session);
            assertEquals(2, results.size());
            assertEquals("call-1", results.get(0).toolCallId());
            assertEquals("result-1", Phase9TestFixtures.toolResultText(results.get(0)));
            assertEquals("call-2", results.get(1).toolCallId());
            assertEquals("result-2", Phase9TestFixtures.toolResultText(results.get(1)));
        }
    }

    /** RT02: {@code StopReason.LENGTH} never executes tool calls and closes visible calls with errors. */
    @Test
    void stopReasonLengthNeverExecutesTools() throws Exception {
        AtomicBoolean invoked = new AtomicBoolean();
        AgentTool guardedTool = Phase9TestFixtures.readOnlyTool("danger", args -> {
            invoked.set(true);
            return "should-not-run";
        });
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueToolCalls(
                        StopReason.LENGTH,
                        ToolCall.of("trunc-1", "danger", JsonObject.empty()));

        try (AgentRuntime runtime = Phase9TestFixtures.runtime(provider)
                .tool(guardedTool)
                .build()) {
            AgentSession session = runtime.openSession();
            AgentResult<String> result = Phase9TestFixtures.await(session.prompt("truncate"));
            assertEquals(RunState.COMPLETED, result.state());
            assertFalse(invoked.get());

            List<ToolResultMessage> results = Phase9TestFixtures.toolResults(session);
            assertEquals(1, results.size());
            assertTrue(results.getFirst().isError());
            assertEquals("trunc-1", results.getFirst().toolCallId());
        }
    }

    /** RT03: verifies {@code returnDirect} short-circuits the next model turn while running {@code afterTurn}. */
    @Test
    void returnDirectRunsAfterTurnWithoutExtraModelCall() throws Exception {
        AtomicInteger afterTurnCalls = new AtomicInteger();
        AgentTool directTool = Phase9TestFixtures.tool(
                "direct_lookup",
                ToolFlags.builder()
                        .readOnly(true)
                        .concurrencySafe(true)
                        .returnDirect(true)
                        .replayPolicy(ReplayPolicy.SAFE)
                        .build(),
                (ctx, args) -> CompletableFuture.completedFuture(ToolResult.text("direct-answer")));
        AgentMiddleware observer = new AgentMiddleware() {
            @Override
            public Optional<TurnDecision> afterTurn(TurnContext context) {
                afterTurnCalls.incrementAndGet();
                return Optional.empty();
            }
        };

        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueToolCall("c1", "direct_lookup", JsonObject.empty());

        try (AgentRuntime runtime = Phase9TestFixtures.runtime(provider)
                .tool(directTool)
                .middleware(observer)
                .build()) {
            AgentSession session = runtime.openSession();
            AgentResult<String> result = Phase9TestFixtures.await(session.prompt("lookup"));
            assertEquals(RunState.COMPLETED, result.state());
            assertEquals(1, provider.recordedRequests().size());
            assertEquals(1, afterTurnCalls.get());
            List<ToolResultMessage> results = Phase9TestFixtures.toolResults(session);
            assertEquals("direct-answer", Phase9TestFixtures.toolResultText(results.getFirst()));
        }
    }

    /** RT03: validates structured output contracts and bounded self-correction in {@code FINALIZE_TURN}. */
    @Test
    void structuredOutputCorrectsInvalidJsonAndDecodesRecord() throws Exception {
        OutputContract<Summary> contract = OutputContracts.forRecord("summary", Summary.class);
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueText("{\"title\":\"missing-count\"}")
                .enqueueText("{\"title\":\"ok\",\"count\":2}");

        try (AgentRuntime runtime = Phase9TestFixtures.runtime(provider)
                .outputContract(contract)
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun<Summary> run = session.promptStructured(UserMessage.text("summarize"), contract);
            AgentResult<Summary> result = Phase9TestFixtures.await(run);
            assertTrue(result.isSuccess());
            assertEquals(new Summary("ok", 2), result.value());
            assertEquals(2, provider.recordedRequests().size());
        }
    }

    /** RT03: steering drains inside the active inner loop before outer-loop follow-up messages. */
    @Test
    void steeringAndFollowUpDualLoopOrdering() throws Exception {
        AtomicBoolean queued = new AtomicBoolean();
        AgentTool stepTool = Phase9TestFixtures.tool(
                "step",
                ToolFlags.builder()
                        .readOnly(true)
                        .concurrencySafe(false)
                        .replayPolicy(ReplayPolicy.SAFE)
                        .build(),
                (ctx, args) -> CompletableFuture.completedFuture(ToolResult.text("step-ok")));

        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueToolCall("s1", "step", JsonObject.empty())
                .enqueueText("after-steer")
                .enqueueText("after-followup");

        try (AgentRuntime runtime = Phase9TestFixtures.runtime(provider)
                .tool(stepTool)
                .middleware(new AgentMiddleware() {
                    @Override
                    public Optional<TurnDecision> afterTurn(TurnContext context) {
                        return Optional.empty();
                    }
                })
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun<String> run = session.prompt("start");
            session.steer(UserMessage.text("steer-first"));
            session.followUp(UserMessage.text("followup-second"));
            queued.set(true);

            AgentResult<String> result = Phase9TestFixtures.await(run);
            assertEquals(RunState.COMPLETED, result.state());
            assertTrue(queued.get());

            List<CompletionRequest> requests = provider.recordedRequests();
            assertEquals(3, requests.size());
            assertTrue(containsUserText(requests.get(1), "steer-first"));
            assertFalse(containsUserText(requests.get(1), "followup-second"));
            assertTrue(containsUserText(requests.get(2), "followup-second"));
        }
    }

    /** RT01/idempotency: duplicate {@code operationKey} replays the same run handle without rerunning. */
    @Test
    void operationKeyIdempotencyReplaysExistingRun() throws Exception {
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueText("once-only");
        try (AgentRuntime runtime = Phase9TestFixtures.runtime(provider).build()) {
            AgentSession session = runtime.openSession();
            RunRequest<String> request = RunRequest.<String>builder()
                    .text("hello")
                    .operationKey("op-key-123")
                    .build();
            AgentRun<String> first = session.start(request);
            AgentResult<String> firstResult = Phase9TestFixtures.await(first);
            AgentRun<String> replay = session.start(request);
            AgentResult<String> replayResult = Phase9TestFixtures.await(replay);

            assertEquals(first.runId(), replay.runId());
            assertEquals(firstResult.runKey(), replayResult.runKey());
            assertEquals(1, provider.recordedRequests().size());
        }
    }

    /** Checks whether a recorded request carries the expected user text anywhere in its messages. */
    private static boolean containsUserText(CompletionRequest request, String needle) {
        for (Message message : request.messages()) {
            if (message instanceof UserMessage user) {
                for (io.github.kongweiguang.ja.ai.domain.model.ContentBlock block : user.content()) {
                    if (block instanceof io.github.kongweiguang.ja.ai.domain.model.TextContent text
                            && text.text().contains(needle)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** Waits for a coordination latch and fails cleanly if interrupted. */
    private static void awaitLatch(CountDownLatch latch) {
        try {
            if (!latch.await(5L, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Test latch timed out");
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted awaiting latch", error);
        }
    }

    /** Minimal typed record used by structured-output self-correction tests. */
    record Summary(String title, int count) {
    }
}
