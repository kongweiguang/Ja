/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.observability;

import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.RUN_ID;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.SESSION_ID;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.completedResult;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.error;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.feed;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.stream.EventSubscriber;
import io.github.kongweiguang.ja.observability.application.ObservabilityMiddleware;
import io.github.kongweiguang.ja.observability.infrastructure.MicrometerAgentMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Verifies the public factory, default options, defensive copies, disabled feature flags, and
 * end-to-end event flow through {@link AgentMiddleware#observeRun}.
 *
 * @author kongweiguang
 */
class ObservabilityMiddlewareTest {

    /** Verifies default options and builder defaults match the frozen blueprint values. */
    @Test
    void defaultsAndBuilderProduceFrozenValues() {
        JaObservabilityOptions defaults = JaObservabilityOptions.defaults();
        assertTrue(defaults.metricsEnabled());
        assertFalse(defaults.tracingEnabled());
        assertFalse(defaults.histogramEnabled());
        assertEquals(Set.of("openai", "anthropic", "mock"), defaults.allowedProviders());
        assertEquals(Set.of(), defaults.allowedModels());
        assertEquals(Set.of(), defaults.allowedToolNames());

        JaObservabilityOptions built = JaObservabilityOptions.builder().build();
        assertEquals(defaults, built);

        JaObservabilityOptions configured = JaObservabilityOptions.builder()
                .metricsEnabled(false)
                .tracingEnabled(true)
                .histogramEnabled(true)
                .allowedProviders(" Azure ")
                .allowedModels(" GPT-5 ")
                .allowedToolNames(" query_orders ")
                .build();
        assertFalse(configured.metricsEnabled());
        assertTrue(configured.tracingEnabled());
        assertTrue(configured.histogramEnabled());
        assertEquals(Set.of("azure"), configured.allowedProviders());
        assertEquals(Set.of("gpt-5"), configured.allowedModels());
        assertEquals(Set.of("query_orders"), configured.allowedToolNames());
    }

    /** Verifies allowlists are defensively copied, trimmed, lowercased, filtered, and immutable. */
    @Test
    void optionsDefensivelyCopyAndNormalizeAllowlists() {
        HashSet<String> providers = new HashSet<>();
        providers.add(" OpenAI ");
        providers.add("ANTHROPIC");
        providers.add(" ");
        providers.add(null);
        HashSet<String> models = new HashSet<>(List.of(" GPT-5 ", "gpt-5"));
        HashSet<String> tools = new HashSet<>(List.of(" Query_Orders ", "QUERY_ORDERS"));

        JaObservabilityOptions options = new JaObservabilityOptions(
                true,
                false,
                false,
                providers,
                models,
                tools);

        providers.clear();
        models.clear();
        tools.clear();

        assertEquals(Set.of("openai", "anthropic"), options.allowedProviders());
        assertEquals(Set.of("gpt-5"), options.allowedModels());
        assertEquals(Set.of("query_orders"), options.allowedToolNames());
        assertThrows(
                UnsupportedOperationException.class,
                () -> options.allowedProviders().add("first"));
        assertThrows(
                UnsupportedOperationException.class,
                () -> options.allowedModels().add("first"));
        assertThrows(
                UnsupportedOperationException.class,
                () -> options.allowedToolNames().add("first"));
    }

    /** Exercises the full event feed through AgentMiddleware.observeRun with default metrics-only options. */
    @Test
    void middlewareObserveRunFeedsMetricsEndToEnd() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        AgentMiddleware middleware = JaObservability.middleware(registry);
        assertInstanceOf(ObservabilityMiddleware.class, middleware);
        ObservabilityMiddleware concrete = (ObservabilityMiddleware) middleware;

        EventSubscriber<AgentEvent> subscriber = middleware
                .observeRun(SessionKey.of(SESSION_ID), RUN_ID)
                .orElseThrow();
        feed(
                subscriber,
                new AgentEvent.RunStarted(SESSION_ID, RUN_ID),
                new AgentEvent.TurnStarted(SESSION_ID, RUN_ID, 1),
                new AgentEvent.ModelCallStarted(
                        SESSION_ID, RUN_ID, 1, 1, "openai", "openai-responses", "gpt-5"),
                new AgentEvent.ModelCallEnded(
                        SESSION_ID,
                        RUN_ID,
                        1,
                        1,
                        new Usage(7, 3, 0, 0, 0, 10),
                        Duration.ofMillis(20),
                        "completed"),
                new AgentEvent.TurnEnd(
                        SESSION_ID,
                        RUN_ID,
                        1,
                        ObservabilityTestFixtures.assistantMessage(),
                        List.of()),
                new AgentEvent.RunCompleted(SESSION_ID, RUN_ID, completedResult()));

        assertEquals(
                1.0,
                registry.get(MicrometerAgentMetrics.RUN).tag("outcome", "success").counter().count());
        assertEquals(
                1.0,
                registry.get(MicrometerAgentMetrics.MODEL_CALL)
                        .tags("provider", "openai", "api", "openai-responses", "outcome", "success")
                        .counter()
                        .count());
        assertEquals(7.0, registry.get(MicrometerAgentMetrics.MODEL_TOKENS)
                .tags("provider", "openai", "kind", "input")
                .counter()
                .count());
        assertEquals(0.0, registry.get(MicrometerAgentMetrics.RUN_ACTIVE).gauge().value());
        assertEquals(0.0, registry.get(MicrometerAgentMetrics.RUN_WAITING).gauge().value());
        assertEquals(0L, concrete.activeRuns());
        assertEquals(0L, concrete.waitingRuns());
    }

    /** Verifies failed and cancelled runs map to the bounded outcome vocabulary. */
    @Test
    void mapsFailedAndCancelledRunOutcomes() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ObservabilityMiddleware middleware = JaObservability.create(registry, null, null);

        EventSubscriber<AgentEvent> failed = middleware
                .observeRun(SessionKey.of("s-failed"), "r-failed")
                .orElseThrow();
        feed(
                failed,
                new AgentEvent.RunStarted("s-failed", "r-failed"),
                new AgentEvent.RunFailed(
                        "s-failed", "r-failed", error("failure"), RunState.FAILED));

        EventSubscriber<AgentEvent> cancelled = middleware
                .observeRun(SessionKey.of("s-cancelled"), "r-cancelled")
                .orElseThrow();
        feed(
                cancelled,
                new AgentEvent.RunStarted("s-cancelled", "r-cancelled"),
                new AgentEvent.RunFailed(
                        "s-cancelled", "r-cancelled", error("cancelled"), RunState.CANCELLED));

        assertEquals(
                1.0,
                registry.get(MicrometerAgentMetrics.RUN).tag("outcome", "error").counter().count());
        assertEquals(
                1.0,
                registry.get(MicrometerAgentMetrics.RUN)
                        .tag("outcome", "cancelled")
                        .counter()
                        .count());
        assertEquals(0L, middleware.activeRuns());
        assertEquals(0L, middleware.waitingRuns());
    }

    /** Verifies metricsEnabled=false registers no meters while tracing observations still flow. */
    @Test
    void disabledMetricsStillAllowsObservations() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ObservationRegistry observationRegistry = ObservationRegistry.create();
        JaObservabilityOptions options = JaObservabilityOptions.builder()
                .metricsEnabled(false)
                .tracingEnabled(true)
                .build();
        ObservabilityMiddleware middleware = JaObservability.create(registry, observationRegistry, options);
        AtomicInteger started = new AtomicInteger();
        observationRegistry.observationConfig().observationHandler(countingHandler(started));
        EventSubscriber<AgentEvent> subscriber = middleware
                .observeRun(SessionKey.of(SESSION_ID), RUN_ID)
                .orElseThrow();
        feed(subscriber, new AgentEvent.RunStarted(SESSION_ID, RUN_ID));
        assertEquals(1L, middleware.activeRuns());
        assertTrue(started.get() >= 1);
        feed(
                subscriber,
                new AgentEvent.TurnStarted(SESSION_ID, RUN_ID, 1),
                new AgentEvent.RunCompleted(SESSION_ID, RUN_ID, completedResult()));

        assertTrue(registry.getMeters().isEmpty());
        assertEquals(0L, middleware.activeRuns());
    }

    /** Verifies tracingEnabled=false performs zero Observation registry calls. */
    @Test
    void disabledTracingRecordsNoObservations() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ObservationRegistry observationRegistry = ObservationRegistry.create();
        AtomicInteger started = new AtomicInteger();
        observationRegistry.observationConfig().observationHandler(countingHandler(started));
        JaObservabilityOptions options = JaObservabilityOptions.builder()
                .metricsEnabled(true)
                .tracingEnabled(false)
                .build();
        ObservabilityMiddleware middleware = JaObservability.create(registry, observationRegistry, options);
        EventSubscriber<AgentEvent> subscriber = middleware
                .observeRun(SessionKey.of(SESSION_ID), RUN_ID)
                .orElseThrow();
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
                        Usage.ZERO,
                        Duration.ofMillis(1),
                        "completed"),
                new AgentEvent.RunCompleted(SESSION_ID, RUN_ID, completedResult()));

        assertEquals(0, started.get());
        assertEquals(
                1.0,
                registry.get(MicrometerAgentMetrics.RUN).tag("outcome", "success").counter().count());
    }

    /** Verifies both disabled flags create no meters and no observations with no exceptions. */
    @Test
    void bothFeaturesDisabledAreSilent() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ObservationRegistry observationRegistry = ObservationRegistry.create();
        AtomicInteger started = new AtomicInteger();
        observationRegistry.observationConfig().observationHandler(countingHandler(started));
        JaObservabilityOptions options = JaObservabilityOptions.builder()
                .metricsEnabled(false)
                .tracingEnabled(false)
                .histogramEnabled(true)
                .build();
        ObservabilityMiddleware middleware = JaObservability.create(registry, observationRegistry, options);
        EventSubscriber<AgentEvent> subscriber = middleware
                .observeRun(SessionKey.of(SESSION_ID), RUN_ID)
                .orElseThrow();
        feed(
                subscriber,
                new AgentEvent.RunStarted(SESSION_ID, RUN_ID),
                new AgentEvent.TurnStarted(SESSION_ID, RUN_ID, 1),
                new AgentEvent.RunCompleted(SESSION_ID, RUN_ID, completedResult()));

        assertTrue(registry.getMeters().isEmpty());
        assertEquals(0, started.get());
        assertEquals(0L, middleware.activeRuns());
        assertEquals(0L, middleware.waitingRuns());
    }

    /** Verifies restart snapshot seeding sets the waiting gauge and never allows negatives. */
    @Test
    void initializeWaitingRunsSeedsRestartSnapshot() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ObservabilityMiddleware middleware = JaObservability.create(registry, null, null);
        middleware.initializeWaitingRuns(3);
        assertEquals(3L, middleware.waitingRuns());
        assertEquals(3.0, registry.get(MicrometerAgentMetrics.RUN_WAITING).gauge().value());

        EventSubscriber<AgentEvent> subscriber = middleware
                .observeRun(SessionKey.of(SESSION_ID), RUN_ID)
                .orElseThrow();
        feed(
                subscriber,
                new AgentEvent.RunStarted(SESSION_ID, RUN_ID),
                new AgentEvent.RunSuspended(SESSION_ID, RUN_ID, "batch-1", 1));
        assertEquals(0L, middleware.activeRuns());
        assertEquals(4L, middleware.waitingRuns());

        feed(subscriber, new AgentEvent.RunResumed(SESSION_ID, RUN_ID, "batch-1", 1));
        assertEquals(1L, middleware.activeRuns());
        assertEquals(3L, middleware.waitingRuns());

        feed(subscriber, new AgentEvent.RunCompleted(SESSION_ID, RUN_ID, completedResult()));
        assertEquals(0L, middleware.activeRuns());
        assertEquals(3L, middleware.waitingRuns());

        middleware.initializeWaitingRuns(-10);
        assertEquals(0L, middleware.waitingRuns());
        assertEquals(0.0, registry.get(MicrometerAgentMetrics.RUN_WAITING).gauge().value());
    }

    /** Verifies null observation registry and null options default safely. */
    @Test
    void acceptsNullObservationRegistryAndNullOptions() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ObservabilityMiddleware middleware = JaObservability.create(registry, null, null);
        assertNotNull(middleware.options());
        EventSubscriber<AgentEvent> subscriber = middleware
                .observeRun(SessionKey.of(SESSION_ID), RUN_ID)
                .orElseThrow();
        feed(
                subscriber,
                new AgentEvent.RunStarted(SESSION_ID, RUN_ID),
                new AgentEvent.RunCompleted(SESSION_ID, RUN_ID, completedResult()));
        assertEquals(
                1.0,
                registry.get(MicrometerAgentMetrics.RUN).tag("outcome", "success").counter().count());
    }

    private static ObservationRegistry countingRegistry(AtomicInteger started) {
        ObservationRegistry registry = ObservationRegistry.create();
        registry.observationConfig().observationHandler(countingHandler(started));
        return registry;
    }

    private static ObservationHandler<Observation.Context> countingHandler(AtomicInteger started) {
        return new ObservationHandler<>() {
            @Override
            public void onStart(Observation.Context context) {
                started.incrementAndGet();
            }

            @Override
            public boolean supportsContext(Observation.Context context) {
                return true;
            }
        };
    }
}
