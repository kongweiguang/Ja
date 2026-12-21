/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.observability;

import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.CREATED;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.RUN_ID;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.SESSION_ID;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.assistantMessage;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.batch;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.completedResult;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.error;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.feed;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.pendingView;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.resolvedView;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.approval.ApprovalDecision;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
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
 * Verifies absolute fault isolation when every MeterRegistry and ObservationRegistry call throws.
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
                assertDoesNotThrow(() -> middleware.observeRun(SessionKey.of(SESSION_ID), RUN_ID));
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
                .observeRun(SessionKey.of(SESSION_ID), RUN_ID)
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
        feed(
                subscriber,
                new AgentEvent.RunStarted(SESSION_ID, RUN_ID),
                new AgentEvent.TurnStarted(SESSION_ID, RUN_ID, 1),
                new AgentEvent.ModelCallStarted(
                        SESSION_ID, RUN_ID, 1, 1, "openai", "openai-completions", "gpt"),
                new AgentEvent.ModelCallEnded(
                        SESSION_ID,
                        RUN_ID,
                        1,
                        1,
                        new Usage(4, 2, 1, 1, 1, 6),
                        Duration.ofMillis(10),
                        "completed"),
                new AgentEvent.ToolExecutionStart(
                        SESSION_ID, RUN_ID, "call-1", "query_orders", JsonObject.empty()),
                new AgentEvent.ToolExecutionEnd(
                        SESSION_ID, RUN_ID, "call-1", "query_orders", ToolResult.text("ok")),
                new AgentEvent.ApprovalRequested(
                        SESSION_ID,
                        RUN_ID,
                        batch(
                                "batch-1",
                                List.of(pendingView("approval-1", "batch-1", "query_orders", CREATED)),
                                CREATED)),
                new AgentEvent.ApprovalResolved(
                        SESSION_ID,
                        RUN_ID,
                        resolvedView(
                                "approval-1",
                                "batch-1",
                                "query_orders",
                                CREATED,
                                ApprovalDecision.APPROVE,
                                CREATED.plusMillis(200)),
                        1L),
                new AgentEvent.RunSuspended(SESSION_ID, RUN_ID, "batch-1", 1),
                new AgentEvent.RunResumed(SESSION_ID, RUN_ID, "batch-1", 1),
                new AgentEvent.OutputCorrectionRequested(
                        SESSION_ID, RUN_ID, 1, 1, "tool_fallback", "json_syntax"),
                new AgentEvent.SubRunEnded(
                        SESSION_ID, RUN_ID, "child-session", "child-run", "completed"),
                new AgentEvent.TurnEnd(SESSION_ID, RUN_ID, 1, assistantMessage(), List.of()),
                new AgentEvent.RunCompleted(SESSION_ID, RUN_ID, completedResult()));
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
