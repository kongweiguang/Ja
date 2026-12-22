/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.observability;

import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.CREATED;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.EXPIRES;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.OPENAI_COMPLETIONS;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.RUN_KEY;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.accountingWithCost;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.assistantMessage;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.completedResult;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.feed;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.openBatch;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.pendingApprovalItem;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.resolvedApprovalItem;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.runKey;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.unlimitedBudget;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.context.CompactionOutcome;
import io.github.kongweiguang.ja.agent.domain.context.CompactionTrigger;
import io.github.kongweiguang.ja.agent.domain.context.ContextPolicy;
import io.github.kongweiguang.ja.agent.domain.context.ContextUsage;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.intent.OutcomeDisposition;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.suspension.ItemState;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.domain.stream.EventSubscriber;
import io.github.kongweiguang.ja.observability.application.ObservabilityMiddleware;
import io.github.kongweiguang.ja.observability.application.RunEventSubscriber;
import io.github.kongweiguang.ja.observability.infrastructure.MicrometerAgentMetrics;
import io.micrometer.core.instrument.Clock;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.FunctionTimer;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.LongTaskTimer;
import io.micrometer.core.instrument.Measurement;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.distribution.DistributionStatisticConfig;
import io.micrometer.core.instrument.distribution.pause.PauseDetector;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.ToDoubleFunction;
import java.util.function.ToLongFunction;
import org.junit.jupiter.api.Test;

/**
 * Verifies absolute fault isolation when every MeterRegistry and ObservationRegistry call throws
 * across all 27 Ja 1.0 {@link AgentEvent} types.
 *
 * @author kongweiguang
 */
class BrokenRegistryIsolationTest {

    /** Forces every registry operation to throw and proves the full event feed completes cleanly. */
    @Test
    void brokenRegistriesNeverThrowOutOfFactorySubscriberOrCallbacks() {
        JaObservabilityOptions options = new JaObservabilityOptions(
                true, true, true, Set.of("openai"), Set.of(), Set.of("query_orders"));

        ObservabilityMiddleware middleware = assertDoesNotThrow(
                () -> JaObservability.create(
                        new BrokenMeterRegistry(), new BrokenObservationRegistry(), options));

        Optional<EventSubscriber<AgentEvent>> observed =
                assertDoesNotThrow(() -> middleware.observeRun(RUN_KEY));
        assertTrue(observed.isPresent());
        RunEventSubscriber subscriber = (RunEventSubscriber) observed.orElseThrow();

        assertDoesNotThrow(() -> feedAllEvents(subscriber));
        assertEquals("TERMINAL", subscriber.lifecycleState());
        assertDoesNotThrow(subscriber::onComplete);
        assertDoesNotThrow(() -> subscriber.onError(new RuntimeException("secret prompt text")));
        assertDoesNotThrow(() -> feedAllEvents(subscriber));
        assertDoesNotThrow(() -> middleware.initializeWaitingRuns(4));
        assertEquals(4L, middleware.waitingRuns());
        assertDoesNotThrow(() -> middleware.initializeWaitingRuns(-1));
        assertEquals(0L, middleware.waitingRuns());
        assertEquals(0L, middleware.activeRuns());
    }

    /** Verifies throwing observation handlers do not prevent metric recording or state cleanup. */
    @Test
    void throwingObservationHandlersDoNotBreakMetricsOrSubscriber() {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        ObservationRegistry observationRegistry = ObservationRegistry.create();
        observationRegistry.observationConfig().observationHandler(new ObservationHandler<>() {
            @Override
            public void onStart(Observation.Context context) {
                throw new IllegalStateException("broken observation exporter onStart");
            }

            @Override
            public void onStop(Observation.Context context) {
                throw new IllegalStateException("broken observation exporter onStop");
            }

            @Override
            public boolean supportsContext(Observation.Context context) {
                return true;
            }
        });
        ObservabilityMiddleware middleware = JaObservability.create(
                meterRegistry,
                observationRegistry,
                JaObservabilityOptions.builder()
                        .metricsEnabled(true)
                        .tracingEnabled(true)
                        .allowedToolNames("query_orders")
                        .build());
        RunEventSubscriber subscriber = (RunEventSubscriber) middleware
                .observeRun(RUN_KEY)
                .orElseThrow();

        assertDoesNotThrow(() -> feedAllEvents(subscriber));
        assertEquals("TERMINAL", subscriber.lifecycleState());
        assertEquals(
                1.0,
                meterRegistry.get(MicrometerAgentMetrics.RUN)
                        .tag("outcome", "success")
                        .counter()
                        .count());
        assertEquals(
                1.0,
                meterRegistry.get(MicrometerAgentMetrics.TOOL_CALL)
                        .tags("tool", "query_orders", "outcome", "success")
                        .counter()
                        .count());
        assertEquals(0.0, meterRegistry.get(MicrometerAgentMetrics.RUN_ACTIVE).gauge().value());
        assertEquals(0.0, meterRegistry.get(MicrometerAgentMetrics.RUN_WAITING).gauge().value());
    }

    private static void feedAllEvents(EventSubscriber<AgentEvent> subscriber) {
        var assistant = assistantMessage();
        feed(
                subscriber,
                new AgentEvent.RunStarted(RUN_KEY, "default"),
                new AgentEvent.TurnStarted(RUN_KEY, 1, OPENAI_COMPLETIONS),
                new AgentEvent.ModelCallStarted(RUN_KEY, 1, "att-1", OPENAI_COMPLETIONS, "turn"),
                new AgentEvent.MessageStart(RUN_KEY, "att-1", assistant),
                new AgentEvent.MessageDelta(
                        RUN_KEY, "att-1", new AssistantMessageEvent.TextDelta(0, "hi", assistant)),
                new AgentEvent.MessageEnd(RUN_KEY, "att-1", assistant),
                new AgentEvent.DraftReset(RUN_KEY, "att-1", "att-2", "retry"),
                new AgentEvent.ModelCallEnded(
                        RUN_KEY,
                        1,
                        "att-2",
                        OPENAI_COMPLETIONS,
                        "turn",
                        new Usage(4, 2, 1, 1, 1, 6),
                        Duration.ofMillis(10),
                        "stop",
                        null),
                new AgentEvent.ToolExecutionStart(
                        RUN_KEY, "call-1", "query_orders", "exec-1", 0, JsonObject.empty()),
                new AgentEvent.ToolExecutionUpdate(
                        RUN_KEY, "call-1", "query_orders", ToolResult.text("partial")),
                new AgentEvent.ToolExecutionEnd(
                        RUN_KEY, "call-1", "query_orders", "exec-1", ToolResult.text("ok")),
                new AgentEvent.ToolOutcomeUnknown(
                        RUN_KEY, "batch-u", 0, "call-u", "query_orders", "exec-u", "timeout"),
                new AgentEvent.ToolOutcomeResolved(
                        RUN_KEY,
                        "batch-u",
                        0,
                        "call-u",
                        OutcomeDisposition.CONFIRM_SUCCEEDED,
                        "operator",
                        "verified"),
                new AgentEvent.ContextUsageUpdated(
                        RUN_KEY, ContextUsage.empty(ContextPolicy.defaults())),
                new AgentEvent.ContextCompactionStarted(
                        RUN_KEY, CompactionTrigger.THRESHOLD, 1000L),
                new AgentEvent.ContextCompactionEnded(
                        RUN_KEY,
                        CompactionTrigger.THRESHOLD,
                        CompactionOutcome.skipped(
                                CompactionOutcome.SkipReason.NO_TOKEN_GAIN,
                                new Usage(10, 5, 0, 0, 0, 15),
                                Duration.ofMillis(5))),
                new AgentEvent.SuspensionOpened(
                        RUN_KEY,
                        openBatch(
                                RUN_KEY,
                                "batch-1",
                                List.of(pendingApprovalItem("item-1", 0, "query_orders", EXPIRES)),
                                CREATED)),
                new AgentEvent.SuspensionItemResolved(
                        RUN_KEY,
                        "batch-1",
                        resolvedApprovalItem(
                                "item-1",
                                0,
                                "query_orders",
                                ItemState.ANSWERED,
                                true,
                                CREATED.plusMillis(200)),
                        2L),
                new AgentEvent.RunSuspended(RUN_KEY, "batch-1", 1),
                new AgentEvent.RunResumed(RUN_KEY, "batch-1", 1),
                new AgentEvent.BudgetUpdated(
                        RUN_KEY, accountingWithCost("0.01", false), unlimitedBudget()),
                new AgentEvent.LoopGuardTriggered(RUN_KEY, 1, "SELF_CORRECT", "duplicate"),
                new AgentEvent.OutputCorrectionRequested(
                        RUN_KEY, 1, 1, 2, "contract-1", "json_syntax"),
                new AgentEvent.SubRunEnded(
                        RUN_KEY,
                        runKey("child-session", "child-run"),
                        RunState.COMPLETED,
                        null),
                new AgentEvent.TurnEnd(RUN_KEY, 1, assistant, List.of()),
                new AgentEvent.RunCompleted(RUN_KEY, completedResult()));
    }

    /** Custom registry whose every meter operation throws, including public factory methods. */
    private static final class BrokenMeterRegistry extends MeterRegistry {
        BrokenMeterRegistry() {
            super(Clock.SYSTEM);
        }

        private static RuntimeException broken(String operation) {
            return new IllegalStateException("broken meter registry: " + operation);
        }

        @Override
        protected <T> Gauge newGauge(
                Meter.Id id,
                T object,
                ToDoubleFunction<T> valueFunction) {
            throw broken("newGauge");
        }

        @Override
        protected Counter newCounter(Meter.Id id) {
            throw broken("newCounter");
        }

        @Override
        protected Timer newTimer(
                Meter.Id id,
                DistributionStatisticConfig distributionStatisticConfig,
                PauseDetector pauseDetector) {
            throw broken("newTimer");
        }

        @Override
        protected DistributionSummary newDistributionSummary(
                Meter.Id id,
                DistributionStatisticConfig distributionStatisticConfig,
                double scale) {
            throw broken("newDistributionSummary");
        }

        @Override
        protected Meter newMeter(
                Meter.Id id,
                Meter.Type type,
                Iterable<Measurement> measurements) {
            throw broken("newMeter");
        }

        @Override
        protected <T> FunctionTimer newFunctionTimer(
                Meter.Id id,
                T object,
                ToLongFunction<T> countFunction,
                ToDoubleFunction<T> totalTimeFunction,
                TimeUnit totalTimeFunctionUnit) {
            throw broken("newFunctionTimer");
        }

        @Override
        protected <T> FunctionCounter newFunctionCounter(
                Meter.Id id,
                T object,
                ToDoubleFunction<T> countFunction) {
            throw broken("newFunctionCounter");
        }

        @Override
        protected LongTaskTimer newLongTaskTimer(Meter.Id id) {
            throw broken("newLongTaskTimer");
        }

        @Override
        protected LongTaskTimer newLongTaskTimer(
                Meter.Id id,
                DistributionStatisticConfig distributionStatisticConfig) {
            throw broken("newLongTaskTimer");
        }

        @Override
        protected TimeUnit getBaseTimeUnit() {
            return TimeUnit.SECONDS;
        }

        @Override
        protected DistributionStatisticConfig defaultHistogramConfig() {
            throw broken("defaultHistogramConfig");
        }

        @Override
        public Counter counter(String name, Iterable<Tag> tags) {
            throw broken("counter");
        }

        @Override
        public Timer timer(String name, Iterable<Tag> tags) {
            throw broken("timer");
        }

        @Override
        public <T> T gauge(
                String name,
                Iterable<Tag> tags,
                T stateObject,
                ToDoubleFunction<T> valueFunction) {
            throw broken("gauge");
        }

        @Override
        public List<Meter> getMeters() {
            throw broken("getMeters");
        }

        @Override
        public void clear() {
            throw broken("clear");
        }

        @Override
        public void close() {
            throw broken("close");
        }
    }

    /** Custom observation registry whose every operation throws. */
    private static final class BrokenObservationRegistry implements ObservationRegistry {
        private static RuntimeException broken(String operation) {
            return new IllegalStateException("broken observation registry: " + operation);
        }

        @Override
        public Observation getCurrentObservation() {
            throw broken("getCurrentObservation");
        }

        @Override
        public Observation.Scope getCurrentObservationScope() {
            throw broken("getCurrentObservationScope");
        }

        @Override
        public void setCurrentObservationScope(Observation.Scope scope) {
            throw broken("setCurrentObservationScope");
        }

        @Override
        public ObservationConfig observationConfig() {
            throw broken("observationConfig");
        }

        @Override
        public boolean isNoop() {
            throw broken("isNoop");
        }
    }
}
