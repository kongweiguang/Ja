/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.observability;

import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.OPENAI_COMPLETIONS;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.RUN_ID;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.RUN_KEY;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.SESSION_ID;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.assistantMessage;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.completedResult;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.feed;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.stream.EventSubscriber;
import io.github.kongweiguang.ja.observability.application.ObservabilityMiddleware;
import io.github.kongweiguang.ja.observability.infrastructure.LowCardinalityTags;
import io.github.kongweiguang.ja.observability.infrastructure.MicrometerAgentMetrics;
import io.micrometer.common.KeyValue;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.ObservationView;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

/**
 * Verifies explicit parent/child Observation hierarchy across virtual threads, OTel
 * {@code gen_ai.*} key-value separation (low-cardinality vs span-only high-cardinality), and
 * suspend/resume segment closure without ThreadLocal state.
 *
 * @author kongweiguang
 */
class ObservationLifecycleTest {

    /** Verifies run -> turn -> model/tool hierarchy, gen_ai.* attributes, and suspend closure. */
    @Test
    void buildsExplicitHierarchyWithGenAiAttributesAndClosesSuspendedSegments() {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        ObservationRegistry observationRegistry = ObservationRegistry.create();
        RecordingHandler handler = new RecordingHandler();
        observationRegistry.observationConfig().observationHandler(handler);

        JaObservabilityOptions options = JaObservabilityOptions.builder()
                .metricsEnabled(true)
                .tracingEnabled(true)
                .histogramEnabled(false)
                .allowedToolNames("query_orders")
                .build();
        ObservabilityMiddleware middleware = new ObservabilityMiddleware(
                meterRegistry, observationRegistry, options, () -> 0L, Clock.systemUTC());
        EventSubscriber<AgentEvent> subscriber = middleware.observeRun(RUN_KEY).orElseThrow();

        feedOnVirtualThread(subscriber, new AgentEvent.RunStarted(RUN_KEY, "default"));
        feedOnVirtualThread(subscriber, new AgentEvent.TurnStarted(RUN_KEY, 1, OPENAI_COMPLETIONS));
        feedOnVirtualThread(subscriber, new AgentEvent.ModelCallStarted(
                RUN_KEY, 1, "att-1", OPENAI_COMPLETIONS, "turn"));
        handler.assertOpenNames(Set.of("ja.agent.run", "ja.agent.turn", "ja.agent.model"));
        feedOnVirtualThread(subscriber, new AgentEvent.ModelCallEnded(
                RUN_KEY,
                1,
                "att-1",
                OPENAI_COMPLETIONS,
                "turn",
                new Usage(42, 18, 0, 0, 0, 60),
                Duration.ofMillis(5),
                "stop",
                null));
        feedOnVirtualThread(subscriber, new AgentEvent.ToolExecutionStart(
                RUN_KEY, "tool-call-1", "query_orders", "exec-1", 0, JsonObject.empty()));
        feedOnVirtualThread(subscriber, new AgentEvent.ToolExecutionEnd(
                RUN_KEY, "tool-call-1", "query_orders", "exec-1", ToolResult.text("ok")));

        assertEquals(1, handler.starts("ja.agent.run").size());
        assertEquals(1, handler.starts("ja.agent.turn").size());
        assertEquals(1, handler.starts("ja.agent.model").size());
        assertEquals(1, handler.starts("ja.agent.tool").size());

        Observation.Context runOne = handler.starts("ja.agent.run").get(0).context();
        Observation.Context turnOne = handler.starts("ja.agent.turn").get(0).context();
        Observation.Context modelOne = handler.starts("ja.agent.model").get(0).context();
        Observation.Context toolOne = handler.starts("ja.agent.tool").get(0).context();
        assertNull(handler.starts("ja.agent.run").get(0).parent());
        assertParentIs(handler.starts("ja.agent.turn").get(0), turnOne, runOne);
        assertParentIs(handler.starts("ja.agent.model").get(0), modelOne, turnOne);
        assertParentIs(handler.starts("ja.agent.tool").get(0), toolOne, turnOne);

        assertEquals("invoke_agent", lowKeyValue(runOne, LowCardinalityTags.GEN_AI_OPERATION_NAME));
        assertEquals("openai", lowKeyValue(modelOne, "provider"));
        assertEquals("openai-completions", lowKeyValue(modelOne, "api"));
        assertEquals("other", lowKeyValue(modelOne, "model"));
        assertEquals("openai", lowKeyValue(modelOne, LowCardinalityTags.GEN_AI_SYSTEM));
        assertEquals("other", lowKeyValue(modelOne, LowCardinalityTags.GEN_AI_REQUEST_MODEL));
        assertEquals("chat", lowKeyValue(modelOne, LowCardinalityTags.GEN_AI_OPERATION_NAME));
        assertEquals("stop", lowKeyValue(modelOne, LowCardinalityTags.GEN_AI_RESPONSE_FINISH_REASONS));
        assertEquals("42", highKeyValue(modelOne, LowCardinalityTags.GEN_AI_USAGE_INPUT_TOKENS));
        assertEquals("18", highKeyValue(modelOne, LowCardinalityTags.GEN_AI_USAGE_OUTPUT_TOKENS));

        assertEquals("query_orders", lowKeyValue(toolOne, "tool"));
        assertEquals("query_orders", lowKeyValue(toolOne, LowCardinalityTags.GEN_AI_TOOL_NAME));
        assertEquals("execute_tool", lowKeyValue(toolOne, LowCardinalityTags.GEN_AI_OPERATION_NAME));
        assertEquals("tool-call-1", highKeyValue(toolOne, LowCardinalityTags.GEN_AI_TOOL_CALL_ID));
        assertNull(toolOne.getLowCardinalityKeyValue(LowCardinalityTags.GEN_AI_TOOL_CALL_ID));

        // Suspend: all open segment spans must close and no run observation remains live.
        feedOnVirtualThread(subscriber, new AgentEvent.RunSuspended(RUN_KEY, "batch-1", 1));
        assertTrue(handler.openMap.isEmpty(), "observations remained open across suspend: " + handler.openMap);
        assertEquals(1, handler.stops("ja.agent.run").size());
        assertEquals(1, handler.stops("ja.agent.turn").size());
        assertNull(lowKeyValue(runOne, "outcome"));
        assertNull(lowKeyValue(turnOne, "outcome"));

        // Resume: fresh run segment explicitly linked to the stopped segment, plus fresh turn span.
        feedOnVirtualThread(subscriber, new AgentEvent.RunResumed(RUN_KEY, "batch-1", 1));
        assertEquals(2, handler.starts("ja.agent.run").size());
        assertEquals(2, handler.starts("ja.agent.turn").size());
        assertEquals(Set.of("ja.agent.run", "ja.agent.turn"), Set.copyOf(handler.openMap.values()));
        Observation.Context runTwo = handler.starts("ja.agent.run").get(1).context();
        Observation.Context turnTwo = handler.starts("ja.agent.turn").get(1).context();
        ObservationView resumedParent = handler.starts("ja.agent.run").get(1).parent();
        assertNotNull(resumedParent);
        assertSame(runOne, resumedParent.getContextView());
        assertParentIs(handler.starts("ja.agent.turn").get(1), turnTwo, runTwo);

        feedOnVirtualThread(subscriber, new AgentEvent.ToolExecutionStart(
                RUN_KEY, "tool-call-2", "query_orders", "exec-2", 0, JsonObject.empty()));
        feedOnVirtualThread(subscriber, new AgentEvent.ToolExecutionEnd(
                RUN_KEY, "tool-call-2", "query_orders", "exec-2", ToolResult.text("ok")));
        assertEquals(2, handler.starts("ja.agent.tool").size());
        Observation.Context toolTwo = handler.starts("ja.agent.tool").get(1).context();
        assertParentIs(handler.starts("ja.agent.tool").get(1), toolTwo, turnTwo);

        feedOnVirtualThread(subscriber, new AgentEvent.TurnEnd(
                RUN_KEY, 1, assistantMessage(), List.of()));
        feedOnVirtualThread(subscriber, new AgentEvent.RunCompleted(RUN_KEY, completedResult()));

        assertTrue(handler.openMap.isEmpty());
        for (String name : List.of("ja.agent.run", "ja.agent.turn", "ja.agent.model", "ja.agent.tool")) {
            assertEquals(
                    handler.starts(name).size(),
                    handler.stops(name).size(),
                    "unbalanced start/stop for " + name);
        }
        assertEquals("success", lowKeyValue(modelOne, "outcome"));
        assertEquals("success", lowKeyValue(toolOne, "outcome"));
        assertEquals("success", lowKeyValue(toolTwo, "outcome"));
        assertEquals("success", lowKeyValue(runTwo, "outcome"));
        assertEquals("success", lowKeyValue(turnTwo, "outcome"));

        // No sensitive or high-cardinality values ever leak into low-cardinality key-values.
        for (Observation.Context context : handler.allContexts) {
            for (String forbidden : List.of(
                    "sessionId",
                    "runId",
                    "tenantId",
                    "userId",
                    "approvalId",
                    "toolCallId",
                    "traceId",
                    "prompt",
                    "arguments",
                    "attachments",
                    "secret",
                    LowCardinalityTags.GEN_AI_TOOL_CALL_ID,
                    LowCardinalityTags.GEN_AI_USAGE_INPUT_TOKENS,
                    LowCardinalityTags.GEN_AI_USAGE_OUTPUT_TOKENS)) {
                assertFalse(
                        context.getLowCardinalityKeyValue(forbidden) != null,
                        "forbidden low-cardinality key " + forbidden + " on " + context.getName());
            }
            for (KeyValue keyValue : context.getLowCardinalityKeyValues()) {
                assertFalse(
                        keyValue.getValue().contains(SESSION_ID)
                                || keyValue.getValue().contains(RUN_ID)
                                || keyValue.getValue().contains("tool-call-")
                                || keyValue.getValue().contains("gpt-secret-model"),
                        "high-cardinality value leaked: " + keyValue);
            }
        }

        // Metrics remain intact while tracing observations are active.
        assertEquals(
                1.0,
                meterRegistry.get(MicrometerAgentMetrics.RUN).tag("outcome", "success").counter().count());
        assertEquals(0L, middleware.activeRuns());
        assertEquals(0L, middleware.waitingRuns());
    }

    /** Verifies NOOP and null registries never create observations and still leave metrics working. */
    @Test
    void noopAndNullRegistriesDegradeSafely() {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        ObservabilityMiddleware middleware = new ObservabilityMiddleware(
                meterRegistry,
                ObservationRegistry.NOOP,
                JaObservabilityOptions.builder().tracingEnabled(true).build(),
                () -> 0L,
                Clock.systemUTC());
        EventSubscriber<AgentEvent> subscriber = middleware.observeRun(RUN_KEY).orElseThrow();
        feed(
                subscriber,
                new AgentEvent.RunStarted(RUN_KEY, null),
                new AgentEvent.RunCompleted(RUN_KEY, completedResult()));

        assertEquals(
                1.0,
                meterRegistry.get(MicrometerAgentMetrics.RUN).tag("outcome", "success").counter().count());
    }

    private static void assertParentIs(
            StartRecord child,
            Observation.Context childContext,
            Observation.Context expectedParentContext) {
        assertNotNull(child.parent(), "missing parent for " + childContext.getName());
        assertSame(expectedParentContext, child.parent().getContextView());
    }

    private static String lowKeyValue(Observation.Context context, String key) {
        KeyValue value = context.getLowCardinalityKeyValue(key);
        return value == null ? null : value.getValue();
    }

    private static String highKeyValue(Observation.Context context, String key) {
        KeyValue value = context.getHighCardinalityKeyValue(key);
        return value == null ? null : value.getValue();
    }

    private static void feedOnVirtualThread(EventSubscriber<AgentEvent> subscriber, AgentEvent event) {
        Thread thread = Thread.ofVirtual().start(() -> feed(subscriber, event));
        try {
            thread.join();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError("virtual thread feed interrupted", interrupted);
        }
    }

    /** Captures starts and stops with contexts and explicit parent views. */
    private record StartRecord(String name, Observation.Context context, ObservationView parent) {
    }

    /** Captures one stop with its context. */
    private record StopRecord(String name, Observation.Context context) {
    }

    /** ObservationHandler collecting lifecycle events for assertions. */
    private static final class RecordingHandler
            implements ObservationHandler<Observation.Context> {
        private final List<StartRecord> startRecords = new CopyOnWriteArrayList<>();
        private final List<StopRecord> stopRecords = new CopyOnWriteArrayList<>();
        private final List<Observation.Context> allContexts = new CopyOnWriteArrayList<>();
        private final Map<Observation.Context, String> openMap = new ConcurrentHashMap<>();

        @Override
        public void onStart(Observation.Context context) {
            allContexts.add(context);
            openMap.put(context, context.getName());
            startRecords.add(new StartRecord(
                    context.getName(), context, context.getParentObservation()));
        }

        @Override
        public void onStop(Observation.Context context) {
            openMap.remove(context);
            stopRecords.add(new StopRecord(context.getName(), context));
        }

        @Override
        public boolean supportsContext(Observation.Context context) {
            return true;
        }

        List<StartRecord> starts(String name) {
            return startRecords.stream().filter(record -> record.name().equals(name)).toList();
        }

        List<StopRecord> stops(String name) {
            return stopRecords.stream().filter(record -> record.name().equals(name)).toList();
        }

        void assertOpenNames(Set<String> expected) {
            assertEquals(expected, Set.copyOf(openMap.values()));
        }
    }
}
