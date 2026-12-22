/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.observability;

import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.ANTHROPIC_MODEL;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.CREATED;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.EXPIRES;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.OPENAI_COMPLETIONS;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.RUN_KEY;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.accountingWithCost;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.accountingWithoutCost;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.answeredInputItem;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.assistantMessage;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.completedResult;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.feed;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.openBatch;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.pendingApprovalItem;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.pendingInputItem;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.resolvedApprovalItem;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.runKey;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.unlimitedBudget;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.intent.OutcomeDisposition;
import io.github.kongweiguang.ja.agent.domain.run.RunKey;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.suspension.ItemState;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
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
 * Verifies all 1.0 metrics including draft resets, budget cost deltas, loop guard interventions,
 * unified suspensions, unknown tool outcomes, exact token kind accounting, and timer histograms.
 *
 * @author kongweiguang
 */
class MicrometerAgentMetricsTest {

    private static final Instant DECIDED_APPROVE = CREATED.plusMillis(250);
    private static final Instant DECIDED_EXPIRED = CREATED.plusMillis(400);
    private static final Instant DECIDED_INPUT = CREATED.plusMillis(120);

    /** Verifies every metric family, tag set, duration, and all six independent Usage dimensions. */
    @Test
    void recordsAllOneDotZeroMetricsWithExactUsageAndTimings() {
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

        EventSubscriber<AgentEvent> subscriber = middleware.observeRun(RUN_KEY).orElseThrow();

        feed(subscriber, new AgentEvent.RunStarted(RUN_KEY, "default"));
        assertEquals(1.0, registry.get(MicrometerAgentMetrics.RUN_ACTIVE).gauge().value());
        clock.advanceNanos(Duration.ofMillis(10).toNanos());

        feed(subscriber, new AgentEvent.TurnStarted(RUN_KEY, 1, OPENAI_COMPLETIONS));
        feed(subscriber, new AgentEvent.ModelCallStarted(
                RUN_KEY, 1, "att-1", OPENAI_COMPLETIONS, "turn"));
        feed(subscriber, new AgentEvent.DraftReset(RUN_KEY, "att-1", "att-2", "retry after error"));
        feed(subscriber, new AgentEvent.ModelCallStarted(
                RUN_KEY, 1, "att-2", OPENAI_COMPLETIONS, "turn"));
        clock.advanceNanos(Duration.ofMillis(7).toNanos());
        Usage fullUsage = new Usage(10, 5, 3, 2, 4, 15);
        feed(subscriber, new AgentEvent.ModelCallEnded(
                RUN_KEY,
                1,
                "att-2",
                OPENAI_COMPLETIONS,
                "turn",
                fullUsage,
                Duration.ofMillis(25),
                "stop",
                null));

        feed(subscriber, new AgentEvent.ToolExecutionStart(
                RUN_KEY, "call-1", "query_orders", "exec-1", 0, JsonObject.empty()));
        clock.advanceNanos(Duration.ofMillis(12).toNanos());
        feed(subscriber, new AgentEvent.ToolExecutionEnd(
                RUN_KEY, "call-1", "query_orders", "exec-1", ToolResult.text("ok")));

        feed(subscriber, new AgentEvent.ToolOutcomeUnknown(
                RUN_KEY, "batch-u", 0, "call-u", "query_orders", "exec-u", "connection lost"));
        feed(subscriber, new AgentEvent.ToolOutcomeResolved(
                RUN_KEY,
                "batch-u",
                0,
                "call-u",
                OutcomeDisposition.AUTHORIZE_RETRY,
                "admin",
                "verified idempotent"));

        feed(subscriber, new AgentEvent.TurnEnd(RUN_KEY, 1, assistantMessage(), List.of()));

        feed(
                subscriber,
                new AgentEvent.SuspensionOpened(
                        RUN_KEY,
                        openBatch(
                                RUN_KEY,
                                "batch-1",
                                List.of(
                                        pendingApprovalItem("item-1", 0, "query_orders", EXPIRES),
                                        pendingApprovalItem("item-2", 1, "mcp_unlisted", EXPIRES),
                                        pendingInputItem("item-3", 2)),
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
                                DECIDED_APPROVE),
                        2L),
                new AgentEvent.SuspensionItemResolved(
                        RUN_KEY,
                        "batch-1",
                        resolvedApprovalItem(
                                "item-2",
                                1,
                                "mcp_unlisted",
                                ItemState.EXPIRED,
                                false,
                                DECIDED_EXPIRED),
                        3L),
                new AgentEvent.SuspensionItemResolved(
                        RUN_KEY,
                        "batch-1",
                        answeredInputItem("item-3", 2, DECIDED_INPUT),
                        4L));

        feed(
                subscriber,
                new AgentEvent.BudgetUpdated(
                        RUN_KEY, accountingWithCost("0.05", false), unlimitedBudget()),
                new AgentEvent.BudgetUpdated(
                        RUN_KEY, accountingWithCost("0.05", false), unlimitedBudget()),
                new AgentEvent.BudgetUpdated(
                        RUN_KEY, accountingWithCost("0.12", true), unlimitedBudget()),
                new AgentEvent.LoopGuardTriggered(RUN_KEY, 1, "SELF_CORRECT", "repeated call"),
                new AgentEvent.OutputCorrectionRequested(
                        RUN_KEY, 1, 1, 2, "order-contract", "schema_violation"),
                new AgentEvent.SubRunEnded(
                        RUN_KEY,
                        runKey("child-session-1", "child-run-1"),
                        RunState.COMPLETED,
                        null));

        clock.advanceNanos(Duration.ofMillis(8).toNanos());
        feed(subscriber, new AgentEvent.RunCompleted(RUN_KEY, completedResult()));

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
                MicrometerAgentMetrics.DRAFT_RESET,
                MicrometerAgentMetrics.TOOL_CALL,
                MicrometerAgentMetrics.TOOL_DURATION,
                MicrometerAgentMetrics.TOOL_OUTCOME_UNKNOWN,
                MicrometerAgentMetrics.TOOL_OUTCOME_RESOLVED,
                MicrometerAgentMetrics.APPROVAL_REQUESTED,
                MicrometerAgentMetrics.APPROVAL_RESOLVED,
                MicrometerAgentMetrics.APPROVAL_WAIT_DURATION,
                MicrometerAgentMetrics.SUSPENSION_OPENED,
                MicrometerAgentMetrics.SUSPENSION_RESOLVED,
                MicrometerAgentMetrics.SUSPENSION_WAIT_DURATION,
                MicrometerAgentMetrics.BUDGET_UPDATED,
                MicrometerAgentMetrics.BUDGET_COST,
                MicrometerAgentMetrics.LOOP_GUARD_TRIGGERED,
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
                counter(registry, MicrometerAgentMetrics.DRAFT_RESET, "reason", "retry").count());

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
                counter(registry, MicrometerAgentMetrics.TOOL_OUTCOME_UNKNOWN, "tool", "query_orders")
                        .count());
        assertEquals(
                1.0,
                counter(
                                registry,
                                MicrometerAgentMetrics.TOOL_OUTCOME_RESOLVED,
                                "disposition",
                                "authorize_retry")
                        .count());

        assertEquals(
                2.0,
                counter(registry, MicrometerAgentMetrics.SUSPENSION_OPENED, "kind", "approval")
                        .count());
        assertEquals(
                1.0,
                counter(registry, MicrometerAgentMetrics.SUSPENSION_OPENED, "kind", "user_input")
                        .count());
        assertEquals(
                1.0,
                counter(
                                registry,
                                MicrometerAgentMetrics.SUSPENSION_RESOLVED,
                                "kind",
                                "user_input",
                                "decision",
                                "answered")
                        .count());
        assertTimerMillis(
                timer(
                        registry,
                        MicrometerAgentMetrics.SUSPENSION_WAIT_DURATION,
                        "kind",
                        "user_input",
                        "decision",
                        "answered"),
                120.0,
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

        // Cumulative 0.05 -> 0.05 (no delta) -> 0.12 (+0.07) must total exactly 0.12 USD.
        assertEquals(
                0.12,
                counter(registry, MicrometerAgentMetrics.BUDGET_COST, "currency", "usd").count(),
                0.0001);
        assertEquals(
                2.0,
                counter(registry, MicrometerAgentMetrics.BUDGET_UPDATED, "unknown_usage", "false")
                        .count());
        assertEquals(
                1.0,
                counter(registry, MicrometerAgentMetrics.BUDGET_UPDATED, "unknown_usage", "true")
                        .count());

        assertEquals(
                1.0,
                counter(
                                registry,
                                MicrometerAgentMetrics.LOOP_GUARD_TRIGGERED,
                                "action",
                                "self_correct")
                        .count());

        assertEquals(
                1.0,
                counter(
                                registry,
                                MicrometerAgentMetrics.OUTPUT_CORRECTION,
                                "strategy",
                                "other",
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

    /** Verifies BudgetUpdated without pricing never fabricates a currency cost counter. */
    @Test
    void budgetUpdatedWithoutPricingDoesNotFabricateCostCounter() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ObservabilityMiddleware middleware = new ObservabilityMiddleware(
                registry, null, JaObservabilityOptions.defaults(), () -> 0L, Clock.systemUTC());
        EventSubscriber<AgentEvent> subscriber = middleware.observeRun(RUN_KEY).orElseThrow();

        feed(
                subscriber,
                new AgentEvent.RunStarted(RUN_KEY, null),
                new AgentEvent.BudgetUpdated(
                        RUN_KEY, accountingWithoutCost(false), unlimitedBudget()),
                new AgentEvent.RunCompleted(RUN_KEY, completedResult()));

        assertEquals(
                1.0,
                counter(registry, MicrometerAgentMetrics.BUDGET_UPDATED, "unknown_usage", "false")
                        .count());
        assertNull(registry.find(MicrometerAgentMetrics.BUDGET_COST).counter());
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
                registry, null, options, clock, Clock.systemUTC());
        RunKey key = runKey("session-tokens", "run-tokens");
        EventSubscriber<AgentEvent> subscriber = middleware.observeRun(key).orElseThrow();

        feed(
                subscriber,
                new AgentEvent.RunStarted(key, null),
                new AgentEvent.TurnStarted(key, 1, ANTHROPIC_MODEL),
                new AgentEvent.ModelCallStarted(key, 1, "att-1", ANTHROPIC_MODEL, "turn"),
                new AgentEvent.ModelCallEnded(
                        key,
                        1,
                        "att-1",
                        ANTHROPIC_MODEL,
                        "turn",
                        new Usage(10, 0, 0, 0, 0, 11),
                        Duration.ofMillis(5),
                        "end_turn",
                        null),
                new AgentEvent.TurnEnd(key, 1, assistantMessage(), List.of()),
                new AgentEvent.RunCompleted(key, completedResult(key)));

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
        RunKey plainKey = runKey("plain", "plain");
        EventSubscriber<AgentEvent> plainSubscriber = plain.observeRun(plainKey).orElseThrow();
        feed(
                plainSubscriber,
                new AgentEvent.RunStarted(plainKey, null),
                new AgentEvent.RunCompleted(plainKey, completedResult(plainKey)));
        assertNotNull(withoutHistogram.lastTimerConfig);
        assertFalse(Boolean.TRUE.equals(withoutHistogram.lastTimerConfig.isPercentileHistogram()));

        CapturingRegistry withHistogram = new CapturingRegistry();
        ObservabilityMiddleware histogram = new ObservabilityMiddleware(
                withHistogram,
                null,
                JaObservabilityOptions.builder().histogramEnabled(true).build(),
                () -> 0L,
                Clock.systemUTC());
        RunKey histKey = runKey("hist", "hist");
        EventSubscriber<AgentEvent> histogramSubscriber = histogram.observeRun(histKey).orElseThrow();
        feed(
                histogramSubscriber,
                new AgentEvent.RunStarted(histKey, null),
                new AgentEvent.RunCompleted(histKey, completedResult(histKey)));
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
