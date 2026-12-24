/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.observability;

import static io.github.kongweiguang.ja.agent.observability.ObservabilityTestFixtures.OPENAI_COMPLETIONS;
import static io.github.kongweiguang.ja.agent.observability.ObservabilityTestFixtures.RUN_KEY;
import static io.github.kongweiguang.ja.agent.observability.ObservabilityTestFixtures.SESSION_ID;
import static io.github.kongweiguang.ja.agent.observability.ObservabilityTestFixtures.completedResult;
import static io.github.kongweiguang.ja.agent.observability.ObservabilityTestFixtures.feed;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.context.CompactionOutcome;
import io.github.kongweiguang.ja.agent.context.CompactionStatus;
import io.github.kongweiguang.ja.agent.context.CompactionTrigger;
import io.github.kongweiguang.ja.agent.context.ContextUsage;
import io.github.kongweiguang.ja.agent.context.EstimateSource;
import io.github.kongweiguang.ja.agent.event.AgentEvent;
import io.github.kongweiguang.ja.agent.context.CompactionDetails;
import io.github.kongweiguang.ja.agent.context.CompactionPayload;
import io.github.kongweiguang.ja.ai.model.Usage;
import io.github.kongweiguang.ja.ai.stream.EventSubscriber;
import io.github.kongweiguang.ja.agent.observability.micrometer.LowCardinalityTags;
import io.github.kongweiguang.ja.agent.observability.micrometer.MicrometerAgentMetrics;
import io.github.kongweiguang.ja.agent.observability.micrometer.MicrometerAgentObservation;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.ObservationView;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * Verifies compaction metrics, summary token isolation, context usage snapshots, and Observation
 * closure across all four {@link CompactionStatus} outcomes ({@code APPLIED}, {@code SKIPPED},
 * {@code FAILED}, {@code CANCELLED}).
 *
 * @author kongweiguang
 */
class CompactionObservabilityTest {

    /** Verifies applied compaction with full details records counters, timer, and separate summary usage. */
    @Test
    void recordsAppliedCompactionWithDetailsWithoutDoubleCountingModelTokens() {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        ObservationRegistry observationRegistry = ObservationRegistry.create();
        RecordingHandler handler = new RecordingHandler();
        observationRegistry.observationConfig().observationHandler(handler);
        ObservabilityMiddleware middleware = newMiddleware(meterRegistry, observationRegistry);

        EventSubscriber<AgentEvent> subscriber = middleware.observeRun(RUN_KEY).orElseThrow();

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
        CompactionOutcome outcome = CompactionOutcome.applied(
                payload, new Usage(400, 120, 50, 0, 20, 520), Duration.ofMillis(145));

        feed(
                subscriber,
                new AgentEvent.RunStarted(RUN_KEY, "default"),
                new AgentEvent.TurnStarted(RUN_KEY, 1, OPENAI_COMPLETIONS),
                new AgentEvent.ContextCompactionStarted(
                        RUN_KEY, CompactionTrigger.THRESHOLD, 12_000L),
                new AgentEvent.ContextCompactionEnded(
                        RUN_KEY, CompactionTrigger.THRESHOLD, outcome),
                new AgentEvent.RunCompleted(RUN_KEY, completedResult()));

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
        assertEquals(
                "compaction",
                keyValue(compactionStart.context(), LowCardinalityTags.GEN_AI_OPERATION_NAME));
        assertNull(compactionStart.context().getLowCardinalityKeyValue("customInstructions"));
    }

    /** Verifies SKIPPED compaction closes the Observation and records duration and summary tokens. */
    @Test
    void recordsSkippedCompactionWithSummaryUsageAndDurationAndClosesSpan() {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        ObservationRegistry observationRegistry = ObservationRegistry.create();
        RecordingHandler handler = new RecordingHandler();
        observationRegistry.observationConfig().observationHandler(handler);
        ObservabilityMiddleware middleware = newMiddleware(meterRegistry, observationRegistry);

        EventSubscriber<AgentEvent> subscriber = middleware.observeRun(RUN_KEY).orElseThrow();
        CompactionOutcome skipped = CompactionOutcome.skipped(
                CompactionOutcome.SkipReason.NO_TOKEN_GAIN,
                new Usage(300, 90, 0, 0, 0, 390),
                Duration.ofMillis(75));

        feed(
                subscriber,
                new AgentEvent.RunStarted(RUN_KEY, null),
                new AgentEvent.ContextCompactionStarted(
                        RUN_KEY, CompactionTrigger.THRESHOLD, 9_000L),
                new AgentEvent.ContextCompactionEnded(
                        RUN_KEY, CompactionTrigger.THRESHOLD, skipped),
                new AgentEvent.RunCompleted(RUN_KEY, completedResult()));

        assertEquals(
                1.0,
                meterRegistry.get(MicrometerAgentMetrics.COMPACTIONS_TOTAL)
                        .tags("trigger", "threshold", "strategy", "unknown", "outcome", "skipped")
                        .counter()
                        .count());
        assertNull(meterRegistry.find(MicrometerAgentMetrics.COMPACTIONS_TOKENS_SAVED).counter());
        Timer duration = meterRegistry.get(MicrometerAgentMetrics.COMPACTIONS_DURATION)
                .tags("trigger", "threshold", "strategy", "unknown")
                .timer();
        assertEquals(1L, duration.count());
        assertEquals(75.0, duration.totalTime(TimeUnit.MILLISECONDS), 0.01);
        assertEquals(300.0, summaryToken(meterRegistry, "threshold", "unknown", "input"));
        assertEquals(90.0, summaryToken(meterRegistry, "threshold", "unknown", "output"));
        assertEquals(390.0, summaryToken(meterRegistry, "threshold", "unknown", "total"));

        assertTrue(handler.openMap.isEmpty());
        Observation.Context compaction =
                handler.starts(MicrometerAgentObservation.COMPACTION).get(0).context();
        assertEquals("threshold", keyValue(compaction, "trigger"));
        assertEquals("unknown", keyValue(compaction, "strategy"));
        assertEquals("skipped", keyValue(compaction, "outcome"));
        assertEquals("no_token_gain", keyValue(compaction, "reason"));
    }

    /** Verifies FAILED compaction records duration, summary usage, and closes Observation cleanly. */
    @Test
    void recordsFailedCompactionAndClosesSpan() {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        ObservationRegistry observationRegistry = ObservationRegistry.create();
        RecordingHandler handler = new RecordingHandler();
        observationRegistry.observationConfig().observationHandler(handler);
        ObservabilityMiddleware middleware = newMiddleware(meterRegistry, observationRegistry);

        EventSubscriber<AgentEvent> subscriber = middleware.observeRun(RUN_KEY).orElseThrow();
        CompactionOutcome failed = CompactionOutcome.failed(
                "provider timeout secret-token-123",
                new Usage(120, 0, 0, 0, 0, 120),
                Duration.ofMillis(210));

        feed(
                subscriber,
                new AgentEvent.RunStarted(RUN_KEY, null),
                new AgentEvent.ContextCompactionStarted(
                        RUN_KEY, CompactionTrigger.OVERFLOW, 95_000L),
                new AgentEvent.ContextCompactionEnded(
                        RUN_KEY, CompactionTrigger.OVERFLOW, failed),
                new AgentEvent.RunCompleted(RUN_KEY, completedResult()));

        assertEquals(
                1.0,
                meterRegistry.get(MicrometerAgentMetrics.COMPACTIONS_TOTAL)
                        .tags("trigger", "overflow", "strategy", "unknown", "outcome", "failed")
                        .counter()
                        .count());
        Timer duration = meterRegistry.get(MicrometerAgentMetrics.COMPACTIONS_DURATION)
                .tags("trigger", "overflow", "strategy", "unknown")
                .timer();
        assertEquals(1L, duration.count());
        assertEquals(210.0, duration.totalTime(TimeUnit.MILLISECONDS), 0.01);
        assertEquals(120.0, summaryToken(meterRegistry, "overflow", "unknown", "input"));
        assertEquals(120.0, summaryToken(meterRegistry, "overflow", "unknown", "total"));

        assertTrue(handler.openMap.isEmpty());
        Observation.Context compaction =
                handler.starts(MicrometerAgentObservation.COMPACTION).get(0).context();
        assertEquals("overflow", keyValue(compaction, "trigger"));
        assertEquals("unknown", keyValue(compaction, "strategy"));
        assertEquals("failed", keyValue(compaction, "outcome"));

        for (Meter meter : meterRegistry.getMeters()) {
            for (Tag tag : meter.getId().getTags()) {
                assertFalse(tag.getValue().contains("secret-token"));
            }
        }
    }

    /** Verifies CANCELLED compaction records duration, summary usage, and closes Observation cleanly. */
    @Test
    void recordsCancelledCompactionAndClosesSpan() {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        ObservationRegistry observationRegistry = ObservationRegistry.create();
        RecordingHandler handler = new RecordingHandler();
        observationRegistry.observationConfig().observationHandler(handler);
        ObservabilityMiddleware middleware = newMiddleware(meterRegistry, observationRegistry);

        EventSubscriber<AgentEvent> subscriber = middleware.observeRun(RUN_KEY).orElseThrow();
        CompactionOutcome cancelled = CompactionOutcome.cancelled(
                "user cancelled",
                new Usage(50, 15, 0, 0, 0, 65),
                Duration.ofMillis(35));

        feed(
                subscriber,
                new AgentEvent.RunStarted(RUN_KEY, null),
                new AgentEvent.ContextCompactionStarted(
                        RUN_KEY, CompactionTrigger.MANUAL, 20_000L),
                new AgentEvent.ContextCompactionEnded(
                        RUN_KEY, CompactionTrigger.MANUAL, cancelled),
                new AgentEvent.RunCompleted(RUN_KEY, completedResult()));

        assertEquals(
                1.0,
                meterRegistry.get(MicrometerAgentMetrics.COMPACTIONS_TOTAL)
                        .tags("trigger", "manual", "strategy", "unknown", "outcome", "cancelled")
                        .counter()
                        .count());
        Timer duration = meterRegistry.get(MicrometerAgentMetrics.COMPACTIONS_DURATION)
                .tags("trigger", "manual", "strategy", "unknown")
                .timer();
        assertEquals(1L, duration.count());
        assertEquals(35.0, duration.totalTime(TimeUnit.MILLISECONDS), 0.01);
        assertEquals(50.0, summaryToken(meterRegistry, "manual", "unknown", "input"));
        assertEquals(15.0, summaryToken(meterRegistry, "manual", "unknown", "output"));
        assertEquals(65.0, summaryToken(meterRegistry, "manual", "unknown", "total"));

        assertTrue(handler.openMap.isEmpty());
        Observation.Context compaction =
                handler.starts(MicrometerAgentObservation.COMPACTION).get(0).context();
        assertEquals("manual", keyValue(compaction, "trigger"));
        assertEquals("cancelled", keyValue(compaction, "outcome"));
    }

    /** Verifies context usage updates record bounded utilization ratios and never leak arbitrary ids. */
    @Test
    void recordsContextUsageUpdatesWithBoundedSourceTag() {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        ObservabilityMiddleware middleware = newMiddleware(meterRegistry, null);
        EventSubscriber<AgentEvent> subscriber = middleware.observeRun(RUN_KEY).orElseThrow();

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
                new AgentEvent.RunStarted(RUN_KEY, null),
                new AgentEvent.ContextUsageUpdated(RUN_KEY, usage),
                new AgentEvent.RunCompleted(RUN_KEY, completedResult()));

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

        EventSubscriber<AgentEvent> subscriber = middleware.observeRun(RUN_KEY).orElseThrow();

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
        CompactionOutcome applied = CompactionOutcome.applied(
                new CompactionPayload("e1", "s", 500L, 200L, customDetails),
                Usage.ZERO,
                Duration.ofMillis(10));
        feed(
                subscriber,
                new AgentEvent.RunStarted(RUN_KEY, null),
                new AgentEvent.ContextCompactionStarted(
                        RUN_KEY, CompactionTrigger.MANUAL, 500L),
                new AgentEvent.RunSuspended(RUN_KEY, "batch-1", 1),
                new AgentEvent.RunResumed(RUN_KEY, "resumed", 1),
                new AgentEvent.ContextCompactionEnded(
                        RUN_KEY, CompactionTrigger.MANUAL, applied),
                new AgentEvent.RunCompleted(RUN_KEY, completedResult()));

        assertTrue(handler.openMap.isEmpty());
        assertEquals(
                1.0,
                meterRegistry.get(MicrometerAgentMetrics.COMPACTIONS_TOTAL)
                        .tags("trigger", "other", "strategy", "other", "outcome", "applied")
                        .counter()
                        .count());
        assertNull(meterRegistry.find(MicrometerAgentMetrics.COMPACTIONS_SUMMARY_TOKENS).counter());
    }

    /** Verifies the OperationalMetrics SPI overload records applied manual compaction safely. */
    @Test
    void recordsManualCompactionViaOperationalMetricsSpiWithSafeTags() {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        MicrometerAgentMetrics metrics = new MicrometerAgentMetrics(meterRegistry);

        metrics.recordCompactionEnded(
                "secret-provider-id",
                "manual",
                "applied",
                "model_summary",
                4_200L,
                185L,
                320L,
                80L);

        assertEquals(
                1.0,
                meterRegistry.get(MicrometerAgentMetrics.COMPACTIONS_TOTAL)
                        .tags("trigger", "manual", "strategy", "model", "outcome", "applied")
                        .counter()
                        .count());
        assertEquals(
                4_200.0,
                meterRegistry.get(MicrometerAgentMetrics.COMPACTIONS_TOKENS_SAVED)
                        .tags("trigger", "manual", "strategy", "model")
                        .counter()
                        .count());
        Timer duration = meterRegistry.get(MicrometerAgentMetrics.COMPACTIONS_DURATION)
                .tags("trigger", "manual", "strategy", "model")
                .timer();
        assertEquals(1L, duration.count());
        assertEquals(185.0, duration.totalTime(TimeUnit.MILLISECONDS), 0.01);
        assertEquals(320.0, summaryToken(meterRegistry, "manual", "model", "input"));
        assertEquals(80.0, summaryToken(meterRegistry, "manual", "model", "output"));
        assertEquals(400.0, summaryToken(meterRegistry, "manual", "model", "total"));

        for (Meter meter : meterRegistry.getMeters()) {
            for (Tag tag : meter.getId().getTags()) {
                assertFalse(tag.getValue().contains("secret-provider-id"));
            }
        }
    }

    /** Verifies null, blank, unrecognized, and negative SPI compaction inputs normalize safely. */
    @Test
    void normalizesBlankUnknownAndNegativeOperationalMetricsCompactionInputs() {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        MicrometerAgentMetrics metrics = new MicrometerAgentMetrics(meterRegistry);

        metrics.recordCompactionEnded(null, null, "  ", null, -50L, -10L, -5L, 0L);
        metrics.recordCompactionEnded(
                "openai", "custom-trigger-xyz", "mystery_status", "tenant-custom-99", 999L, 12L, 0L, 0L);

        assertEquals(
                1.0,
                meterRegistry.get(MicrometerAgentMetrics.COMPACTIONS_TOTAL)
                        .tags("trigger", "unknown", "strategy", "unknown", "outcome", "unknown")
                        .counter()
                        .count());
        assertEquals(
                1.0,
                meterRegistry.get(MicrometerAgentMetrics.COMPACTIONS_TOTAL)
                        .tags("trigger", "other", "strategy", "other", "outcome", "other")
                        .counter()
                        .count());
        assertNull(meterRegistry.find(MicrometerAgentMetrics.COMPACTIONS_TOKENS_SAVED).counter());
        assertNull(meterRegistry.find(MicrometerAgentMetrics.COMPACTIONS_SUMMARY_TOKENS).counter());
        Timer duration = meterRegistry.get(MicrometerAgentMetrics.COMPACTIONS_DURATION)
                .tags("trigger", "unknown", "strategy", "unknown")
                .timer();
        assertEquals(1L, duration.count());
        assertEquals(0.0, duration.totalTime(TimeUnit.MILLISECONDS), 0.001);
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
