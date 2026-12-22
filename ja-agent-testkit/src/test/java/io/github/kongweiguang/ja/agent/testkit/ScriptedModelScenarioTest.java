/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.testkit;

import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.AgentSession;
import io.github.kongweiguang.ja.agent.event.AgentEvent;
import io.github.kongweiguang.ja.agent.run.AgentResult;
import io.github.kongweiguang.ja.agent.run.AgentRun;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.StopReason;
import io.github.kongweiguang.ja.ai.model.ToolCall;
import io.github.kongweiguang.ja.ai.model.Usage;
import io.github.kongweiguang.ja.ai.spi.ProviderRegistry;
import io.github.kongweiguang.ja.ai.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.stream.EventStream;
import io.github.kongweiguang.ja.ai.stream.SequencedEvent;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * Self-tests for {@link ScriptedModelScenario} standalone and integrated with {@link AgentRuntime}.
 *
 * @author kongweiguang
 */
final class ScriptedModelScenarioTest {
    private static final ModelRef MOCK_MODEL = ModelRef.mock("scripted-test");

    /** Verifies multi-turn tool call loop, request capture, and clean event closure in runtime. */
    @Test
    void drivesMultiTurnToolLoopAndRecordsRequests() throws Exception {
        ManualClock clock = ManualClock.atDefaultEpoch();
        AtomicInteger inspectedMessages = new AtomicInteger();
        RecordingTool lookupTool = RecordingTool.builder("lookup_order")
                .clock(clock)
                .returnsText("order:O-42:paid")
                .build();
        ScriptedModelScenario scenario = new ScriptedModelScenario()
                .respondToolCall("call-1", "lookup_order", JsonObject.builder().put("id", "O-42").build())
                .respondWith(
                        request -> inspectedMessages.set(request.messages().size()),
                        "Order O-42 ", "is paid.");

        List<AgentEvent> events;
        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(MOCK_MODEL)
                .providerRegistry(new ProviderRegistry(List.of(scenario)))
                .tool(lookupTool)
                .clock(clock)
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun<String> run = session.prompt("Check order O-42");
            AgentResult<String> result = run.result().toCompletableFuture().get(10L, TimeUnit.SECONDS);
            events = run.events().historySince(0L).stream()
                    .map(SequencedEvent::event)
                    .toList();

            Assertions.assertEquals(RunState.COMPLETED, result.state());
            Assertions.assertEquals("Order O-42 is paid.", result.finalMessage().text());
        }

        scenario.assertRequestCount(2);
        Assertions.assertEquals(2, scenario.requests().size());
        Assertions.assertTrue(inspectedMessages.get() >= 3);
        Assertions.assertEquals(1, lookupTool.invocationCount());
        Assertions.assertEquals("O-42", lookupTool.lastInvocation().arguments().getString("id"));
        Assertions.assertEquals(clock.instant(), lookupTool.lastInvocation().startedAt());

        AgentEventAssertions.assertThat(events)
                .assertCompleted()
                .assertNoDanglingToolCalls()
                .assertCompactionClosed()
                .assertOrder(
                        AgentEvent.RunStarted.class,
                        AgentEvent.ModelCallStarted.class,
                        AgentEvent.ToolExecutionEnd.class,
                        AgentEvent.RunCompleted.class);
    }

    /** Verifies LENGTH-truncated tool calls never execute and produce explicit closure results (G05). */
    @Test
    void truncatedTurnClosesVisibleToolCallsWithoutExecution() throws Exception {
        RecordingTool dangerousTool = RecordingTool.builder("charge_card")
                .returnsText("charged")
                .build();
        ToolCall truncatedCall = ToolCall.of(
                "call-trunc-1", "charge_card", JsonObject.builder().put("amount", 99L).build());
        ScriptedModelScenario scenario = new ScriptedModelScenario()
                .respondLengthTruncated("Partial output", truncatedCall);

        List<AgentEvent> events;
        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(MOCK_MODEL)
                .providerRegistry(new ProviderRegistry(List.of(scenario)))
                .tool(dangerousTool)
                .build()) {
            AgentRun<String> run = runtime.openSession().prompt("Charge my card");
            run.result().toCompletableFuture().get(10L, TimeUnit.SECONDS);
            events = run.events().historySince(0L).stream()
                    .map(SequencedEvent::event)
                    .toList();
        }

        Assertions.assertEquals(0, dangerousTool.invocationCount());
        AgentEventAssertions.assertThat(events)
                .assertNoDanglingToolCalls()
                .assertDoesNotContainEvent(AgentEvent.ToolExecutionStart.class);
    }

    /** Verifies scripted errors and exhausted scripts fail streams with typed exceptions. */
    @Test
    void emitsScriptedErrorAndHandlesExhaustedQueue() {
        ScriptedModelScenario scenario = new ScriptedModelScenario()
                .respondError(JaException.rateLimited("slow down", 429, null));
        CompletionRequest request = CompletionRequest.of(MOCK_MODEL, "hi");

        EventStream<?, AssistantMessage> first = scenario.stream(request, CancellationToken.none());
        ExecutionException firstFailure = Assertions.assertThrows(
                ExecutionException.class,
                () -> first.result().toCompletableFuture().get(5L, TimeUnit.SECONDS));
        Assertions.assertInstanceOf(JaException.class, firstFailure.getCause());
        Assertions.assertEquals(JaErrorCode.RATE_LIMITED, ((JaException) firstFailure.getCause()).errorCode());

        EventStream<?, AssistantMessage> exhausted = scenario.stream(request, CancellationToken.none());
        ExecutionException secondFailure = Assertions.assertThrows(
                ExecutionException.class,
                () -> exhausted.result().toCompletableFuture().get(5L, TimeUnit.SECONDS));
        Assertions.assertInstanceOf(JaException.class, secondFailure.getCause());
        scenario.assertRequestCount(2);
        Assertions.assertSame(request, scenario.lastRequest());
    }

    /** Verifies usage propagation on scripted text turns. */
    @Test
    void propagatesScriptedUsageAndStopReason() throws Exception {
        Usage expectedUsage = new Usage(10L, 5L, 2L, 1L, 0L, 15L);
        ScriptedModelScenario scenario = new ScriptedModelScenario()
                .respondText(expectedUsage, "hello", " world");

        AssistantMessage message = scenario.stream(
                        CompletionRequest.of(MOCK_MODEL, "greet"), CancellationToken.none())
                .result()
                .toCompletableFuture()
                .get(5L, TimeUnit.SECONDS);
        Assertions.assertEquals(StopReason.STOP, message.stopReason());
        Assertions.assertEquals("hello world", message.text());
        Assertions.assertEquals(expectedUsage, message.usage());
        Assertions.assertEquals(0, scenario.remainingSteps());
    }

    /**
     * Verifies 3-arg {@code stream(request, cancellation, sink)} delivers every event
     * synchronously before {@code result()} completes and stops cleanly if the sink throws.
     */
    @Test
    void deliversEventsSynchronouslyToModelEventSinkAndHandlesSinkFailure() throws Exception {
        ScriptedModelScenario scenario = new ScriptedModelScenario()
                .respondText("chunk-1", " chunk-2")
                .respondText("a", "b");
        CompletionRequest request = CompletionRequest.of(MOCK_MODEL, "sink-check");

        List<AssistantMessageEvent> delivered = new ArrayList<>();
        AssistantMessage message = scenario.stream(request, CancellationToken.none(), delivered::add)
                .result()
                .toCompletableFuture()
                .get(5L, TimeUnit.SECONDS);
        Assertions.assertEquals("chunk-1 chunk-2", message.text());
        Assertions.assertInstanceOf(AssistantMessageEvent.Start.class, delivered.getFirst());
        Assertions.assertInstanceOf(AssistantMessageEvent.Done.class, delivered.getLast());
        long deltas = delivered.stream()
                .filter(AssistantMessageEvent.TextDelta.class::isInstance)
                .count();
        Assertions.assertEquals(2L, deltas);

        AtomicInteger sinkCalls = new AtomicInteger();
        EventStream<AssistantMessageEvent, AssistantMessage> failed = scenario.stream(
                request,
                CancellationToken.none(),
                event -> {
                    if (sinkCalls.incrementAndGet() == 2) {
                        throw new IllegalStateException("sink boom");
                    }
                });
        ExecutionException failure = Assertions.assertThrows(
                ExecutionException.class,
                () -> failed.result().toCompletableFuture().get(5L, TimeUnit.SECONDS));
        Assertions.assertInstanceOf(JaException.class, failure.getCause());
        Assertions.assertEquals(2, sinkCalls.get());
    }
}
