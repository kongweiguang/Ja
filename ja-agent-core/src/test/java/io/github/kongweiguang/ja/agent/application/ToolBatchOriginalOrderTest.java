/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.ContentBlock;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.StopReason;
import io.github.kongweiguang.ja.ai.domain.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalPolicy;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.run.RunContext;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.domain.tool.Tools;
import io.github.kongweiguang.ja.agent.support.AgentTestSupport;
import io.github.kongweiguang.ja.agent.support.ScriptedMockProvider;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Verifies parallel tool execution still produces messages, results, and end events in exact
 * original assistant call order even when completion times are fully reversed.
 *
 * @author kongweiguang
 */
class ToolBatchOriginalOrderTest {
    private static final int CALL_COUNT = 5;
    private static final SessionKey SESSION = SessionKey.of("session-order");
    private static final Instant NOW = Instant.parse("2026-05-06T07:08:09.000Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    /** Reverses tool completion order and asserts original order for all result surfaces. */
    @Test
    void parallelReversedCompletionsStillFinalizeInOriginalCallOrder() throws Exception {
        CountDownLatch[] started = new CountDownLatch[CALL_COUNT];
        CountDownLatch[] release = new CountDownLatch[CALL_COUNT];
        CountDownLatch[] finished = new CountDownLatch[CALL_COUNT];
        AtomicInteger[] executions = new AtomicInteger[CALL_COUNT];
        List<Integer> completionOrder = Collections.synchronizedList(new ArrayList<>());
        AgentRuntime.Builder builder = AgentTestSupport.runtime(new ScriptedMockProvider());
        for (int index = 0; index < CALL_COUNT; index++) {
            started[index] = new CountDownLatch(1);
            release[index] = new CountDownLatch(1);
            finished[index] = new CountDownLatch(1);
            executions[index] = new AtomicInteger();
            int toolIndex = index;
            AgentTool tool = Tools.define(
                    "tool-" + toolIndex,
                    "Tool " + toolIndex,
                    permissiveSchema(),
                    ToolFlags.defaults(),
                    (context, arguments, cancellation, updates) -> {
                        executions[toolIndex].incrementAndGet();
                        started[toolIndex].countDown();
                        awaitQuietly(release[toolIndex]);
                        completionOrder.add(toolIndex);
                        finished[toolIndex].countDown();
                        return CompletableFuture.completedFuture(ToolResult.text("result-" + toolIndex));
                    });
            builder.tool(tool);
        }
        List<ToolCall> calls = new ArrayList<>();
        for (int index = 0; index < CALL_COUNT; index++) {
            calls.add(ToolCall.of("call-" + index, "tool-" + index, JsonObject.empty()));
        }
        try (AgentRuntime runtime = builder.build()) {
            ToolBatchPreflight preflight = new ToolBatchPreflight(runtime, ApprovalPolicy.defaults(), CLOCK);
            PreparedToolBatch prepared = preflight.prepare(
                    SESSION, context(), assistant(calls), 1L, "tip-1", CancellationToken.none());
            AgentSession session = runtime.openSession(SESSION);
            DefaultAgentRun run = runtime.loop().createRun(session, "run-1", List.of(), ignored -> {});
            ToolBatchExecutor executor = new ToolBatchExecutor(runtime, ApprovalPolicy.defaults(), CLOCK);
            CompletableFuture<ToolBatchExecutor.BatchResult> resultFuture = new CompletableFuture<>();
            Thread.ofVirtual().start(() -> {
                try {
                    resultFuture.complete(executor.executePrepared(
                            run, session.key(), context(), prepared, CancellationToken.none()));
                } catch (Throwable error) {
                    resultFuture.completeExceptionally(error);
                }
            });
            try {
                for (int index = 0; index < CALL_COUNT; index++) {
                    assertTrue(started[index].await(5, TimeUnit.SECONDS), "tool " + index + " did not start");
                }
                for (int index = CALL_COUNT - 1; index >= 0; index--) {
                    release[index].countDown();
                    assertTrue(
                            finished[index].await(5, TimeUnit.SECONDS),
                            "tool " + index + " did not finish");
                }
                ToolBatchExecutor.BatchResult batch = resultFuture.get(5, TimeUnit.SECONDS);

                assertEquals(List.of(4, 3, 2, 1, 0), List.copyOf(completionOrder));
                assertEquals(CALL_COUNT, batch.messages().size());
                assertEquals(
                        List.of("call-0", "call-1", "call-2", "call-3", "call-4"),
                        batch.messages().stream().map(ToolResultMessage::toolCallId).toList());
                assertEquals(
                        List.of("result-0", "result-1", "result-2", "result-3", "result-4"),
                        batch.messages().stream().map(AgentTestSupport::text).toList());
                assertEquals(
                        List.of("result-0", "result-1", "result-2", "result-3", "result-4"),
                        batch.results().stream().map(ToolResult::text).toList());
                for (int index = 0; index < CALL_COUNT; index++) {
                    assertEquals(1, executions[index].get());
                }

                List<AgentEvent.ToolExecutionEnd> ends = run.events().historySince(0).stream()
                        .map(sequenced -> sequenced.event())
                        .filter(AgentEvent.ToolExecutionEnd.class::isInstance)
                        .map(AgentEvent.ToolExecutionEnd.class::cast)
                        .toList();
                assertEquals(
                        List.of("call-0", "call-1", "call-2", "call-3", "call-4"),
                        ends.stream().map(AgentEvent.ToolExecutionEnd::toolCallId).toList());
            } finally {
                for (CountDownLatch latch : release) {
                    latch.countDown();
                }
            }
        }
    }

    /** Creates a runtime context aligned with the fixed order-test session. */
    private static RunContext context() {
        return new RunContext(
                SESSION.sessionId(),
                "run-1",
                1,
                ModelRef.mock("test-model"),
                ThinkingLevel.OFF,
                Usage.ZERO);
    }

    /** Builds a TOOL_USE assistant message containing the supplied calls in order. */
    private static AssistantMessage assistant(List<ToolCall> calls) {
        List<ContentBlock> content = new ArrayList<>(calls);
        return new AssistantMessage(
                content,
                "mock",
                "mock",
                "test-model",
                "resp-1",
                Usage.ZERO,
                StopReason.TOOL_USE,
                null,
                Instant.parse("2026-01-01T00:00:00Z"),
                Duration.ofMillis(10));
    }

    /** Waits for a test latch and preserves interruption as a failure. */
    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while awaiting test release", error);
        }
    }

    /** Returns a permissive object schema accepting arbitrary arguments. */
    private static JsonObject permissiveSchema() {
        return JsonObject.builder()
                .put("type", "object")
                .put("properties", JsonObject.empty())
                .put("additionalProperties", true)
                .build();
    }
}
