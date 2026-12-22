/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.observability;

import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.RUN_ID;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.SESSION_ID;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.completedResult;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.feed;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.context.CompactionTrigger;
import io.github.kongweiguang.ja.agent.domain.context.ContextUsage;
import io.github.kongweiguang.ja.agent.domain.context.EstimateSource;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.session.CompactionDetails;
import io.github.kongweiguang.ja.agent.domain.session.CompactionPayload;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.stream.EventSubscriber;
import io.github.kongweiguang.ja.observability.application.ObservabilityMiddleware;
import io.github.kongweiguang.ja.observability.infrastructure.MicrometerAgentMetrics;
import io.github.kongweiguang.ja.observability.infrastructure.MicrometerAgentObservation;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.ObservationView;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * Verifies compaction metrics, legacy null-detail fallback, summary token isolation, context usage
 * snapshots, and bounded Observation spans for compaction lifecycle events.
 *
 * @author kongweiguang
 */
class CompactionObservabilityTest {

    /** Verifies applied compaction with full details records all counters, timer, and separate summary usage. */
    @Test
    void recordsAppliedCompactionWithDetailsWithoutDoubleCountingModelTokens() {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        ObservationRegistry observationRegistry = ObservationRegistry.create();
        RecordingHandler handler = new RecordingHandler();
        observationRegistry.observationConfig().observationHandler(handler);
        ObservabilityMiddleware middleware = newMiddleware(meterRegistry, observationRegistry);

        EventSubscriber<AgentEvent> subscriber = middleware
                .observeRun(SessionKey.of(SESSION_ID), RUN_ID)
                .orElseThrow();

        CompactionDetails details = new CompactionDetails(
                CompactionDetails.CURRENT_VERSION,
                "THRESHOLD",
                "model_summary",
                "cmp-prev",
                false,
                6,
                2,
                "PROVIDER_PLUS_DELTA",
                145L,
                "preserve error stack traces",
                new Usage(400, 120, 50, 0, 20, 520));
        CompactionPayload payload = new CompactionPayload(
                "entry-7", "summary text", 12_000L, 4_500L, details);

        feed(
                subscriber,
                new AgentEvent.RunStarted(SESSION_ID, RUN_ID),
                new AgentEvent.TurnStarted(SESSION_ID, RUN_ID, 1),
                new AgentEvent.ContextCompactionStarted(
                        SESSION_ID, RUN_ID, CompactionTrigger.THRESHOLD, 12_000L),
                new AgentEvent.ContextCompacted(SESSION_ID, RUN_ID, payload),
                new AgentEvent.RunCompleted(SESSION_ID, RUN_ID, completedResult()));

        assertEquals(
                1.0,
                meterRegistry.get(MicrometerAgentMetrics.COMPACTIONS_TOTAL)
                        .tags("trigger", "threshold", "strategy", "model", "outcome", "applied")
                        .counter()
                        .count());
        assertEquals(
                7_500.0,
                meterRegistry.get(MicrometerAgentMetrics.COMPACTIONS_TOKENS_SAVED)
                        .tags("trigger", "threshold", "strategy", "model")
                        .counter()
                        .count());
        Timer duration = meterRegistry.get(MicrometerAgentMetrics.COMPACTIONS_DURATION)
                .tags("trigger", "threshold", "strategy", "model")
                .timer();
        assertEquals(1L, duration.count());
        assertEquals(145.0, duration.totalTime(TimeUnit.MILLISECONDS), 0.01);

        assertEquals(400.0, summaryToken(meterRegistry, "threshold", "model", "input"));
        assertEquals(120.0, summaryToken(meterRegistry, "threshold", "model", "output"));
        assertEquals(50.0, summaryToken(meterRegistry, "threshold", "model", "cache_read"));
        assertEquals(20.0, summaryToken(meterRegistry, "threshold", "model", "reasoning"));
        assertEquals(520.0, summaryToken(meterRegistry, "threshold", "model", "total"));
        assertNull(meterRegistry.find(MicrometerAgentMetrics.COMPACTIONS_SUMMARY_TOKENS)
                .tags("trigger", "threshold", "strategy", "model", "kind", "cache_write")
                .counter());
        assertNull(meterRegistry.find(MicrometerAgentMetrics.MODEL_TOKENS).counter());

        assertTrue(handler.openMap.isEmpty());
        assertEquals(1, handler.starts(MicrometerAgentObservation.COMPACTION).size());
        StartRecord compactionStart = handler.starts(MicrometerAgentObservation.COMPACTION).get(0);
        Observation.Context turn = handler.starts(MicrometerAgentObservation.TURN).get(0).context();
        assertNotNull(compactionStart.parent());
        assertSame(turn, compactionStart.parent().getContextView());
        assertEquals("threshold", keyValue(compactionStart.context(), "trigger"));
        assertEquals("model", keyValue(compactionStart.context(), "strategy"));
        assertEquals("applied", keyValue(compactionStart.context(), "outcome"));
        assertNull(compactionStart.context().getLowCardinalityKeyValue("customInstructions"));
    }

    /** Verifies legacy payloads without details fall back to unknown tags and skip the duration timer. */
    @Test
    void recordsLegacyCompactionWithoutDetailsUsingUnknownTags() {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        ObservabilityMiddleware middleware = newMiddleware(meterRegistry, null);
        EventSubscriber<AgentEvent> subscriber = middleware
                .observeRun(SessionKey.of(SESSION_ID), RUN_ID)
                .orElseThrow();

        CompactionPayload legacy = new CompactionPayload("entry-3", "old summary", 8_000L, 9_000L);
        CompactionPayload shrinking = new CompactionPayload("entry-5", "shorter", 10_000L, 4_000L);

        feed(
                subscriber,
                new AgentEvent.RunStarted(SESSION_ID, RUN_ID),
                new AgentEvent.ContextCompacted(SESSION_ID, RUN_ID, legacy),
                new AgentEvent.ContextCompacted(SESSION_ID, RUN_ID, shrinking),
                new AgentEvent.RunCompleted(SESSION_ID, RUN_ID, completedResult()));

        assertEquals(
                2.0,
                meterRegistry.get(MicrometerAgentMetrics.COMPACTIONS_TOTAL)
                        .tags("trigger", "unknown", "strategy", "unknown", "outcome", "applied")
                        .counter()
                        .count());
        assertEquals(
                6_000.0,
                meterRegistry.get(MicrometerAgentMetrics.COMPACTIONS_TOKENS_SAVED)
                        .tags("trigger", "unknown", "strategy", "unknown")
                        .counter()
                        .count());
        assertNull(meterRegistry.find(MicrometerAgentMetrics.COMPACTIONS_DURATION).timer());
        assertNull(meterRegistry.find(MicrometerAgentMetrics.COMPACTIONS_SUMMARY_TOKENS).counter());
    }

    /** Verifies failed compaction increments the failed counter and closes the span with recoverability. */
    @Test
    void recordsFailedCompactionAndClosesSpanWithRecoverability() {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        ObservationRegistry observationRegistry = ObservationRegistry.create();
        RecordingHandler handler = new RecordingHandler();
        observationRegistry.observationConfig().observationHandler(handler);
        ObservabilityMiddleware middleware = newMiddleware(meterRegistry, observationRegistry);

        EventSubscriber<AgentEvent> subscriber = middleware
                .observeRun(SessionKey.of(SESSION_ID), RUN_ID)
                .orElseThrow();

        feed(
                subscriber,
                new AgentEvent.RunStarted(SESSION_ID, RUN_ID),
                new AgentEvent.ContextCompactionStarted(
                        SESSION_ID, RUN_ID, CompactionTrigger.OVERFLOW, 95_000L),
                new AgentEvent.ContextCompactionFailed(
                        SESSION_ID,
                        RUN_ID,
                        CompactionTrigger.OVERFLOW,
                        "provider timeout secret-token-123",
                        true),
                new AgentEvent.RunCompleted(SESSION_ID, RUN_ID, completedResult()));

        assertEquals(
                1.0,
                meterRegistry.get(MicrometerAgentMetrics.COMPACTIONS_TOTAL)
                        .tags("trigger", "overflow", "strategy", "unknown", "outcome", "failed")
                        .counter()
                        .count());
        assertTrue(handler.openMap.isEmpty());
        Observation.Context compaction = handler.starts(MicrometerAgentObservation.COMPACTION).get(0).context();
        assertEquals("overflow", keyValue(compaction, "trigger"));
        assertEquals("unknown", keyValue(compaction, "strategy"));
        assertEquals("failed", keyValue(compaction, "outcome"));
        assertEquals("true", keyValue(compaction, "recoverable"));

        for (Meter meter : meterRegistry.getMeters()) {
            for (Tag tag : meter.getId().getTags()) {
                assertFalse(tag.getValue().contains("secret-token"));
            }
        }
    }

    /** Verifies context usage updates record bounded utilization ratios and never leak arbitrary ids. */
    @Test
    void recordsContextUsageUpdatesWithBoundedSourceTag() {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        ObservabilityMiddleware middleware = newMiddleware(meterRegistry, null);
        EventSubscriber<AgentEvent> subscriber = middleware
                .observeRun(SessionKey.of(SESSION_ID), RUN_ID)
                .orElseThrow();

        ContextUsage usage = new ContextUsage(
                100L,
                200L,
                0L,
                1_200L,
                500L,
                0L,
                2_000L,
                2_000L,
                10_000L,
                8_000L,
                4_000L,
                12_000L,
                2_000L,
                EstimateSource.CALIBRATED,
                "cmp-secret-entry-id",
                1L);

        feed(
                subscriber,
                new AgentEvent.RunStarted(SESSION_ID, RUN_ID),
                new AgentEvent.ContextUsageUpdated(SESSION_ID, RUN_ID, usage),
                new AgentEvent.RunCompleted(SESSION_ID, RUN_ID, completedResult()));

        var summary = meterRegistry.get(MicrometerAgentMetrics.CONTEXT_UTILIZATION)
                .tag("source", "calibrated")
                .summary();
        assertEquals(1L, summary.count());
        assertEquals(0.2, summary.totalAmount(), 0.0001);

        for (Meter meter : meterRegistry.getMeters()) {
            for (Tag tag : meter.getId().getTags()) {
                assertFalse(tag.getValue().contains("cmp-secret-entry-id"));
                assertFalse(tag.getValue().contains(SESSION_ID));
            }
        }
    }

    /** Verifies unrecognized compaction metadata collapses to other and dangling spans close on suspend. */
    @Test
    void collapsesUnrecognizedTagsAndClosesOpenCompactionOnSuspend() {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        ObservationRegistry observationRegistry = ObservationRegistry.create();
        RecordingHandler handler = new RecordingHandler();
        observationRegistry.observationConfig().observationHandler(handler);
        ObservabilityMiddleware middleware = newMiddleware(meterRegistry, observationRegistry);

        EventSubscriber<AgentEvent> subscriber = middleware
                .observeRun(SessionKey.of(SESSION_ID), RUN_ID)
                .orElseThrow();

        CompactionDetails customDetails = new CompactionDetails(
                CompactionDetails.CURRENT_VERSION,
                "secret-trigger-999",
                "tenant-custom-strategy-888",
                null,
                true,
                2,
                1,
                "HEURISTIC",
                10L,
                null,
                Usage.ZERO);
        feed(
                subscriber,
                new AgentEvent.RunStarted(SESSION_ID, RUN_ID),
                new AgentEvent.ContextCompactionStarted(
                        SESSION_ID, RUN_ID, CompactionTrigger.MANUAL, 500L),
                new AgentEvent.RunSuspended(SESSION_ID, RUN_ID, "batch-1", 1),
                new AgentEvent.RunResumed(SESSION_ID, RUN_ID, "batch-1", 1),
                new AgentEvent.ContextCompacted(
                        SESSION_ID,
                        RUN_ID,
                        new CompactionPayload("e1", "s", 500L, 200L, customDetails)),
                new AgentEvent.RunCompleted(SESSION_ID, RUN_ID, completedResult()));

        assertTrue(handler.openMap.isEmpty());
        assertEquals(
                1.0,
                meterRegistry.get(MicrometerAgentMetrics.COMPACTIONS_TOTAL)
                        .tags("trigger", "other", "strategy", "other", "outcome", "applied")
                        .counter()
                        .count());
        assertNull(meterRegistry.find(MicrometerAgentMetrics.COMPACTIONS_SUMMARY_TOKENS).counter());
    }

    private static ObservabilityMiddleware newMiddleware(
            SimpleMeterRegistry meterRegistry, ObservationRegistry observationRegistry) {
        JaObservabilityOptions options = JaObservabilityOptions.builder()
                .metricsEnabled(true)
                .tracingEnabled(observationRegistry != null)
                .histogramEnabled(false)
                .build();
        return new ObservabilityMiddleware(
                meterRegistry, observationRegistry, options, () -> 0L, Clock.systemUTC());
    }

    private static double summaryToken(
            SimpleMeterRegistry registry, String trigger, String strategy, String kind) {
        return registry.get(MicrometerAgentMetrics.COMPACTIONS_SUMMARY_TOKENS)
                .tags("trigger", trigger, "strategy", strategy, "kind", kind)
                .counter()
                .count();
    }

    private static String keyValue(Observation.Context context, String key) {
        var value = context.getLowCardinalityKeyValue(key);
        return value == null ? null : value.getValue();
    }

    private record StartRecord(String name, Observation.Context context, ObservationView parent) {
    }

    private static final class RecordingHandler
            implements ObservationHandler<Observation.Context> {
        private final List<StartRecord> starts = new CopyOnWriteArrayList<>();
        private final Map<Observation.Context, String> openMap = new ConcurrentHashMap<>();

        @Override
        public void onStart(Observation.Context context) {
            openMap.put(context, context.getName());
            starts.add(new StartRecord(
                    context.getName(), context, context.getParentObservation()));
        }

        @Override
        public void onStop(Observation.Context context) {
            openMap.remove(context);
        }

        @Override
        public boolean supportsContext(Observation.Context context) {
            return true;
        }

        List<StartRecord> starts(String name) {
            return starts.stream().filter(record -> record.name().equals(name)).toList();
        }
    }
}
