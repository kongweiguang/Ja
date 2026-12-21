/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.ai.infrastructure.provider.MockModelProvider;
import io.github.kongweiguang.ja.agent.domain.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunContext;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.QueueDrainMode;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.domain.tool.ToolFunction;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.domain.tool.Tools;
import io.github.kongweiguang.ja.agent.support.AgentTestSupport;
import io.github.kongweiguang.ja.agent.support.ScriptedMockProvider;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Verifies strict inner steering and outer follow-up timing plus both queue drain modes.
 *
 * @author kongweiguang
 */
class SteeringAndFollowUpTest {
    /** Injects steering after the current tool turn and before the next model request. */
    @Test
    void steeringInjectsImmediatelyAfterToolTurn() throws Exception {
        CountDownLatch toolStarted = new CountDownLatch(1);
        CountDownLatch allowTool = new CountDownLatch(1);
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueueToolCall("call-1", "echo", JsonObject.empty())
                .enqueueText("after-steer");
        AgentTool echo = tool("echo", (context, arguments, cancellation, updates) -> {
            toolStarted.countDown();
            await(allowTool);
            return CompletableFuture.completedFuture(ToolResult.text("tool-ok"));
        });
        List<CompletionRequest> requests = Collections.synchronizedList(new ArrayList<>());
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .tool(echo)
                .middleware(captureRequests(requests))
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun run = session.prompt("start");
            assertTrue(toolStarted.await(5, TimeUnit.SECONDS));
            session.steer("guide");
            allowTool.countDown();
            AgentResult result = AgentTestSupport.await(run);

            assertEquals(RunState.COMPLETED, result.state());
            assertEquals(2, result.turns());
            assertTrue(userTexts(requests.get(1)).contains("guide"));
            assertEquals(5, result.newMessages().size());
        } finally {
            allowTool.countDown();
        }
    }

    /** Proves follow-up is absent from tool continuation and appears only after a natural inner stop. */
    @Test
    void followUpWaitsForNaturalInnerStop() throws Exception {
        CountDownLatch toolStarted = new CountDownLatch(1);
        CountDownLatch allowTool = new CountDownLatch(1);
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueueToolCall("call-1", "echo", JsonObject.empty())
                .enqueueText("natural-end")
                .enqueueText("followup-answer");
        AgentTool echo = tool("echo", (context, arguments, cancellation, updates) -> {
            toolStarted.countDown();
            await(allowTool);
            return CompletableFuture.completedFuture(ToolResult.text("tool-ok"));
        });
        List<CompletionRequest> requests = Collections.synchronizedList(new ArrayList<>());
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .tool(echo)
                .middleware(captureRequests(requests))
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun run = session.prompt("start");
            assertTrue(toolStarted.await(5, TimeUnit.SECONDS));
            session.followUp("later");
            allowTool.countDown();
            AgentResult result = AgentTestSupport.await(run);

            assertEquals(RunState.COMPLETED, result.state());
            assertEquals(3, result.turns());
            assertEquals(3, requests.size());
            assertFalse(userTexts(requests.get(1)).contains("later"));
            assertTrue(userTexts(requests.get(2)).contains("later"));
            assertEquals("followup-answer", result.finalMessage().text());
        } finally {
            allowTool.countDown();
        }
    }

    /** Verifies ALL injects both steering messages together while ONE_AT_A_TIME consumes one per turn. */
    @Test
    void steeringSupportsAllAndOneAtATime() throws Exception {
        RunInspection all = runSteeringMode(QueueDrainMode.ALL);
        RunInspection one = runSteeringMode(QueueDrainMode.ONE_AT_A_TIME);

        assertEquals(2, all.result().turns());
        assertEquals(List.of("start", "steer-1", "steer-2"), userTexts(all.requests().get(1)));
        assertEquals(3, one.result().turns());
        assertEquals(List.of("start", "steer-1"), userTexts(one.requests().get(1)));
        assertEquals(List.of("start", "steer-1", "steer-2"), userTexts(one.requests().get(2)));
    }

    /** Verifies ALL drains outer follow-ups together while ONE_AT_A_TIME starts one outer round per message. */
    @Test
    void followUpSupportsAllAndOneAtATime() throws Exception {
        RunInspection all = runFollowUpMode(QueueDrainMode.ALL);
        RunInspection one = runFollowUpMode(QueueDrainMode.ONE_AT_A_TIME);

        assertEquals(2, all.result().turns());
        assertEquals(List.of("start", "follow-1", "follow-2"), userTexts(all.requests().get(1)));
        assertEquals(3, one.result().turns());
        assertEquals(List.of("start", "follow-1"), userTexts(one.requests().get(1)));
        assertEquals(List.of("start", "follow-1", "follow-2"), userTexts(one.requests().get(2)));
    }

    /** Runs one deterministic two-message steering scenario for a drain mode. */
    private static RunInspection runSteeringMode(QueueDrainMode mode) throws Exception {
        CountDownLatch toolStarted = new CountDownLatch(1);
        CountDownLatch allowTool = new CountDownLatch(1);
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueueToolCall("call-1", "echo", JsonObject.empty())
                .enqueueText("second")
                .enqueueText("third");
        AgentTool echo = tool("echo", (context, arguments, cancellation, updates) -> {
            toolStarted.countDown();
            await(allowTool);
            return CompletableFuture.completedFuture(ToolResult.text("tool-ok"));
        });
        List<CompletionRequest> requests = Collections.synchronizedList(new ArrayList<>());
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .tool(echo)
                .steeringMode(mode)
                .middleware(captureRequests(requests))
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun run = session.prompt("start");
            assertTrue(toolStarted.await(5, TimeUnit.SECONDS));
            session.steer("steer-1");
            session.steer("steer-2");
            allowTool.countDown();
            AgentResult result = AgentTestSupport.await(run);
            return new RunInspection(result, List.copyOf(requests));
        } finally {
            allowTool.countDown();
        }
    }

    /** Runs one deterministic two-message outer follow-up scenario for a drain mode. */
    private static RunInspection runFollowUpMode(QueueDrainMode mode) throws Exception {
        CountDownLatch firstRequest = new CountDownLatch(1);
        CountDownLatch allowResponse = new CountDownLatch(1);
        AtomicInteger requestIndex = new AtomicInteger();
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueueText("first")
                .enqueueText("second")
                .enqueueText("third");
        List<CompletionRequest> requests = Collections.synchronizedList(new ArrayList<>());
        AgentMiddleware middleware = new AgentMiddleware() {
            @Override
            public CompletionRequest prepareRequest(RunContext context, CompletionRequest request) {
                requests.add(request);
                if (requestIndex.incrementAndGet() == 1) {
                    firstRequest.countDown();
                    await(allowResponse);
                }
                return request;
            }
        };
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .followUpMode(mode)
                .middleware(middleware)
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun run = session.prompt("start");
            assertTrue(firstRequest.await(5, TimeUnit.SECONDS));
            session.followUp("follow-1");
            session.followUp("follow-2");
            allowResponse.countDown();
            AgentResult result = AgentTestSupport.await(run);
            return new RunInspection(result, List.copyOf(requests));
        } finally {
            allowResponse.countDown();
        }
    }

    /** Captures immutable requests without changing middleware behavior. */
    private static AgentMiddleware captureRequests(List<CompletionRequest> requests) {
        return new AgentMiddleware() {
            @Override
            public CompletionRequest prepareRequest(RunContext context, CompletionRequest request) {
                requests.add(request);
                return request;
            }
        };
    }

    /** Extracts user text in request order for exact queue-timing assertions. */
    private static List<String> userTexts(CompletionRequest request) {
        List<String> texts = new ArrayList<>();
        for (Message message : request.messages()) {
            if (message instanceof UserMessage user) {
                StringBuilder text = new StringBuilder();
                user.content().stream()
                        .filter(TextContent.class::isInstance)
                        .map(TextContent.class::cast)
                        .forEach(block -> text.append(block.text()));
                texts.add(text.toString());
            }
        }
        return texts;
    }

    /** Creates a permissive functional tool. */
    private static AgentTool tool(String name, ToolFunction function) {
        JsonObject schema = JsonObject.builder()
                .put("type", "object")
                .put("properties", JsonObject.empty())
                .put("additionalProperties", true)
                .build();
        return Tools.define(name, name, schema, ToolFlags.defaults(), function);
    }

    /** Waits for a latch and preserves interruption. */
    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted", error);
        }
    }

    /** Immutable result and request capture for mode comparisons. */
    private record RunInspection(AgentResult result, List<CompletionRequest> requests) {
    }
}
