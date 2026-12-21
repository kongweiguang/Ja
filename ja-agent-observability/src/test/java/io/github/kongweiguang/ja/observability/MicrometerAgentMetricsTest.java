/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.observability;

import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.CREATED;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.RUN_ID;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.SESSION_ID;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.assistantMessage;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.batch;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.completedResult;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.feed;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.pendingView;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.resolvedView;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.approval.ApprovalDecision;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.stream.EventSubscriber;
import io.github.kongweiguang.ja.observability.application.ObservabilityMiddleware;
import io.github.kongweiguang.ja.observability.infrastructure.MicrometerAgentMetrics;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.distribution.DistributionStatisticConfig;
import io.micrometer.core.instrument.distribution.pause.PauseDetector;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.Test;

/**
 * Verifies all sixteen metrics, exact token kind accounting, timer histograms, and outcome mapping.
 *
 * @author kongweiguang
 */
class MicrometerAgentMetricsTest {

    private static final Instant DECIDED_APPROVE = CREATED.plusMillis(250);
    private static final Instant DECIDED_EXPIRED = CREATED.plusMillis(400);

    /** Verifies every metric family, tag set, duration, and all six independent Usage dimensions. */
    @Test
    void recordsAllSixteenMetricsWithExactUsageAndTimings() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ManualNanos clock = new ManualNanos();
        JaObservabilityOptions options = JaObservabilityOptions.builder()
                .metricsEnabled(true)
                .tracingEnabled(false)
                .histogramEnabled(false)
                .allowedToolNames("query_orders")
                .build();
        ObservabilityMiddleware middleware = new ObservabilityMiddleware(
                registry,
                null,
                options,
                clock,
                Clock.fixed(Instant.parse("2026-01-03T00:00:00Z"), ZoneOffset.UTC));

        EventSubscriber<AgentEvent> subscriber = middleware
                .observeRun(SessionKey.of(SESSION_ID), RUN_ID)
                .orElseThrow();

        feed(subscriber, new AgentEvent.RunStarted(SESSION_ID, RUN_ID));
        assertEquals(1.0, registry.get(MicrometerAgentMetrics.RUN_ACTIVE).gauge().value());
        clock.advanceNanos(Duration.ofMillis(10).toNanos());

        feed(subscriber, new AgentEvent.TurnStarted(SESSION_ID, RUN_ID, 1));
        feed(subscriber, new AgentEvent.ModelCallStarted(
                SESSION_ID, RUN_ID, 1, 1, "OpenAI", "openai-completions", "gpt-hidden"));
        clock.advanceNanos(Duration.ofMillis(7).toNanos());
        Usage fullUsage = new Usage(10, 5, 3, 2, 4, 15);
        feed(subscriber, new AgentEvent.ModelCallEnded(
                SESSION_ID,
                RUN_ID,
                1,
                1,
                fullUsage,
                Duration.ofMillis(25),
                "completed"));

        feed(subscriber, new AgentEvent.ToolExecutionStart(
                SESSION_ID, RUN_ID, "call-1", "query_orders", io.github.kongweiguang.ja.ai.domain.json.JsonObject.empty()));
        clock.advanceNanos(Duration.ofMillis(12).toNanos());
        feed(subscriber, new AgentEvent.ToolExecutionEnd(
                SESSION_ID, RUN_ID, "call-1", "query_orders", ToolResult.text("ok")));

        feed(subscriber, new AgentEvent.TurnEnd(
                SESSION_ID, RUN_ID, 1, assistantMessage(), List.of()));

        feed(
                subscriber,
                new AgentEvent.ApprovalRequested(
                        SESSION_ID,
                        RUN_ID,
                        batch(
                                "batch-1",
                                List.of(
                                        pendingView("approval-1", "batch-1", "query_orders", CREATED),
                                        pendingView("approval-2", "batch-1", "mcp_unlisted", CREATED)),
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
                                DECIDED_APPROVE),
                        1L),
                new AgentEvent.ApprovalResolved(
                        SESSION_ID,
                        RUN_ID,
                        resolvedView(
                                "approval-2",
                                "batch-1",
                                "mcp_unlisted",
                                CREATED,
                                ApprovalDecision.EXPIRED,
                                DECIDED_EXPIRED),
                        2L));

        feed(subscriber, new AgentEvent.OutputCorrectionRequested(
                SESSION_ID, RUN_ID, 1, 1, "NATIVE_JSON_SCHEMA", "schema_violation"));
        feed(subscriber, new AgentEvent.SubRunEnded(
                SESSION_ID, RUN_ID, "child-session-1", "child-run-1", "completed"));

        clock.advanceNanos(Duration.ofMillis(8).toNanos());
        feed(subscriber, new AgentEvent.RunCompleted(SESSION_ID, RUN_ID, completedResult()));

        assertTrue(meterNames(registry).containsAll(Set.of(
                MicrometerAgentMetrics.RUN,
                MicrometerAgentMetrics.RUN_DURATION,
                MicrometerAgentMetrics.RUN_ACTIVE,
                MicrometerAgentMetrics.RUN_WAITING,
                MicrometerAgentMetrics.TURN,
                MicrometerAgentMetrics.TURN_DURATION,
                MicrometerAgentMetrics.MODEL_CALL,
                MicrometerAgentMetrics.MODEL_DURATION,
                MicrometerAgentMetrics.MODEL_TOKENS,
                MicrometerAgentMetrics.TOOL_CALL,
                MicrometerAgentMetrics.TOOL_DURATION,
                MicrometerAgentMetrics.APPROVAL_REQUESTED,
                MicrometerAgentMetrics.APPROVAL_RESOLVED,
                MicrometerAgentMetrics.APPROVAL_WAIT_DURATION,
                MicrometerAgentMetrics.OUTPUT_CORRECTION,
                MicrometerAgentMetrics.SUBRUN)));

        assertEquals(1.0, counter(registry, MicrometerAgentMetrics.RUN, "outcome", "success").count());
        assertTimerMillis(
                timer(registry, MicrometerAgentMetrics.RUN_DURATION, "outcome", "success"),
                37.0,
                0.01);

        assertEquals(1.0, counter(registry, MicrometerAgentMetrics.TURN, "outcome", "success").count());
        assertTimerMillis(
                timer(registry, MicrometerAgentMetrics.TURN_DURATION, "outcome", "success"),
                19.0,
                0.01);

        assertEquals(
                1.0,
                counter(
                                registry,
                                MicrometerAgentMetrics.MODEL_CALL,
                                "provider",
                                "openai",
                                "api",
                                "openai-completions",
                                "outcome",
                                "success")
                        .count());
        assertTimerMillis(
                timer(
                        registry,
                        MicrometerAgentMetrics.MODEL_DURATION,
                        "provider",
                        "openai",
                        "api",
                        "openai-completions",
                        "outcome",
                        "success"),
                25.0,
                0.01);

        assertEquals(10.0, token(registry, "openai", "input"));
        assertEquals(5.0, token(registry, "openai", "output"));
        assertEquals(3.0, token(registry, "openai", "cache_read"));
        assertEquals(2.0, token(registry, "openai", "cache_write"));
        assertEquals(4.0, token(registry, "openai", "reasoning"));
        assertEquals(15.0, token(registry, "openai", "total"));
        assertEquals(6, registry.find(MicrometerAgentMetrics.MODEL_TOKENS).meters().size());

        assertEquals(
                1.0,
                counter(
                                registry,
                                MicrometerAgentMetrics.TOOL_CALL,
                                "tool",
                                "query_orders",
                                "outcome",
                                "success")
                        .count());
        assertTimerMillis(
                timer(
                        registry,
                        MicrometerAgentMetrics.TOOL_DURATION,
                        "tool",
                        "query_orders",
                        "outcome",
                        "success"),
                12.0,
                0.01);

        assertEquals(
                1.0,
                counter(registry, MicrometerAgentMetrics.APPROVAL_REQUESTED, "tool", "query_orders")
                        .count());
        assertEquals(
                1.0,
                counter(registry, MicrometerAgentMetrics.APPROVAL_REQUESTED, "tool", "other")
                        .count());
        assertEquals(
                1.0,
                counter(registry, MicrometerAgentMetrics.APPROVAL_RESOLVED, "decision", "approve")
                        .count());
        assertEquals(
                1.0,
                counter(registry, MicrometerAgentMetrics.APPROVAL_RESOLVED, "decision", "expired")
                        .count());
        assertTimerMillis(
                timer(
                        registry,
                        MicrometerAgentMetrics.APPROVAL_WAIT_DURATION,
                        "decision",
                        "approve"),
                250.0,
                0.01);
        assertTimerMillis(
                timer(
                        registry,
                        MicrometerAgentMetrics.APPROVAL_WAIT_DURATION,
                        "decision",
                        "expired"),
                400.0,
                0.01);

        assertEquals(
                1.0,
                counter(
                                registry,
                                MicrometerAgentMetrics.OUTPUT_CORRECTION,
                                "strategy",
                                "native_json_schema",
                                "reason",
                                "schema_violation")
                        .count());
        assertEquals(
                1.0,
                counter(registry, MicrometerAgentMetrics.SUBRUN, "outcome", "success").count());

        assertEquals(0.0, registry.get(MicrometerAgentMetrics.RUN_ACTIVE).gauge().value());
        assertEquals(0.0, registry.get(MicrometerAgentMetrics.RUN_WAITING).gauge().value());
        assertEquals(0L, middleware.activeRuns());
        assertEquals(0L, middleware.waitingRuns());
    }

    /** Verifies zero Usage fields are skipped and total is never synthesized from subsets. */
    @Test
    void skipsZeroTokenKindsAndNeverSynthesizesTotal() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ManualNanos clock = new ManualNanos();
        JaObservabilityOptions options = JaObservabilityOptions.builder()
                .metricsEnabled(true)
                .allowedProviders("anthropic")
                .build();
        ObservabilityMiddleware middleware = new ObservabilityMiddleware(
                registry,
                null,
                options,
                clock,
                Clock.systemUTC());
        EventSubscriber<AgentEvent> subscriber = middleware
                .observeRun(SessionKey.of("session-tokens"), "run-tokens")
                .orElseThrow();

        feed(
                subscriber,
                new AgentEvent.RunStarted("session-tokens", "run-tokens"),
                new AgentEvent.TurnStarted("session-tokens", "run-tokens", 1),
                new AgentEvent.ModelCallStarted(
                        "session-tokens", "run-tokens", 1, 1, "anthropic", "anthropic-messages", "claude"),
                new AgentEvent.ModelCallEnded(
                        "session-tokens",
                        "run-tokens",
                        1,
                        1,
                        new Usage(10, 0, 0, 0, 0, 11),
                        Duration.ofMillis(5),
                        "success"),
                new AgentEvent.TurnEnd(
                        "session-tokens", "run-tokens", 1, assistantMessage(), List.of()),
                new AgentEvent.RunCompleted(
                        "session-tokens", "run-tokens", completedResult()));

        assertEquals(10.0, token(registry, "anthropic", "input"));
        assertEquals(11.0, token(registry, "anthropic", "total"));
        assertNull(registry.find(MicrometerAgentMetrics.MODEL_TOKENS)
                .tag("provider", "anthropic")
                .tag("kind", "output")
                .counter());
        assertNull(registry.find(MicrometerAgentMetrics.MODEL_TOKENS)
                .tag("provider", "anthropic")
                .tag("kind", "reasoning")
                .counter());
        assertEquals(2, registry.find(MicrometerAgentMetrics.MODEL_TOKENS).meters().size());
    }

    /** Verifies histogram publication is enabled only when histogramEnabled is true. */
    @Test
    void publishesTimerHistogramsOnlyWhenConfigured() {
        CapturingRegistry withoutHistogram = new CapturingRegistry();
        ObservabilityMiddleware plain = new ObservabilityMiddleware(
                withoutHistogram,
                null,
                JaObservabilityOptions.defaults(),
                () -> 0L,
                Clock.systemUTC());
        EventSubscriber<AgentEvent> plainSubscriber = plain
                .observeRun(SessionKey.of("plain"), "plain")
                .orElseThrow();
        feed(
                plainSubscriber,
                new AgentEvent.RunStarted("plain", "plain"),
                new AgentEvent.RunCompleted("plain", "plain", completedResult()));
        assertNotNull(withoutHistogram.lastTimerConfig);
        assertFalse(Boolean.TRUE.equals(withoutHistogram.lastTimerConfig.isPercentileHistogram()));

        CapturingRegistry withHistogram = new CapturingRegistry();
        ObservabilityMiddleware histogram = new ObservabilityMiddleware(
                withHistogram,
                null,
                JaObservabilityOptions.builder().histogramEnabled(true).build(),
                () -> 0L,
                Clock.systemUTC());
        EventSubscriber<AgentEvent> histogramSubscriber = histogram
                .observeRun(SessionKey.of("hist"), "hist")
                .orElseThrow();
        feed(
                histogramSubscriber,
                new AgentEvent.RunStarted("hist", "hist"),
                new AgentEvent.RunCompleted("hist", "hist", completedResult()));
        assertNotNull(withHistogram.lastTimerConfig);
        assertTrue(Boolean.TRUE.equals(withHistogram.lastTimerConfig.isPercentileHistogram()));
    }

    /** Simple registry capturing the distribution config supplied to the latest timer. */
    private static final class CapturingRegistry extends SimpleMeterRegistry {
        private DistributionStatisticConfig lastTimerConfig;

        @Override
        protected Timer newTimer(
                Meter.Id id,
                DistributionStatisticConfig distributionStatisticConfig,
                PauseDetector pauseDetector) {
            this.lastTimerConfig = distributionStatisticConfig;
            return super.newTimer(id, distributionStatisticConfig, pauseDetector);
        }
    }

    private static Set<String> meterNames(SimpleMeterRegistry registry) {
        return registry.getMeters().stream()
                .map(meter -> meter.getId().getName())
                .collect(java.util.stream.Collectors.toSet());
    }

    private static Counter counter(
            SimpleMeterRegistry registry,
            String name,
            String... tags) {
        return registry.get(name).tags(tags).counter();
    }

    private static Timer timer(
            SimpleMeterRegistry registry,
            String name,
            String... tags) {
        return registry.get(name).tags(tags).timer();
    }

    private static double token(SimpleMeterRegistry registry, String provider, String kind) {
        return counter(
                        registry,
                        MicrometerAgentMetrics.MODEL_TOKENS,
                        "provider",
                        provider,
                        "kind",
                        kind)
                .count();
    }

    private static void assertTimerMillis(Timer timer, double expectedMillis, double tolerance) {
        double actual = timer.totalTime(TimeUnit.MILLISECONDS);
        assertTrue(
                Math.abs(actual - expectedMillis) <= tolerance,
                "expected " + expectedMillis + "ms but was " + actual + "ms");
    }

    /** Deterministic monotonic nanosecond source for timing assertions. */
    private static final class ManualNanos implements LongSupplier {
        private long nanos;

        @Override
        public long getAsLong() {
            return nanos;
        }

        void advanceNanos(long delta) {
            nanos += delta;
        }
    }
}
