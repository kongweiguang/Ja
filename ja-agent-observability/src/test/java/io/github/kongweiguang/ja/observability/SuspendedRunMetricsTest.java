/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.observability;

import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.completedResult;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.error;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.feed;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.ai.domain.stream.EventSubscriber;
import io.github.kongweiguang.ja.observability.application.ObservabilityMiddleware;
import io.github.kongweiguang.ja.observability.application.RunEventSubscriber;
import io.github.kongweiguang.ja.observability.infrastructure.MicrometerAgentMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.Test;

/**
 * Verifies the atomic per-run gauge state machine across suspend/resume, aborts while waiting,
 * duplicate events, terminal callbacks, interleaved runs, and restart snapshot seeding.
 *
 * @author kongweiguang
 */
class SuspendedRunMetricsTest {

    /** Verifies the exact active -> waiting -> active -> zero transition and excluded wait time. */
    @Test
    void suspendResumeAndCompleteMoveGaugesAndExcludeWaitTime() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ManualNanos clock = new ManualNanos();
        ObservabilityMiddleware middleware = newMiddleware(registry, clock);
        RunEventSubscriber subscriber = subscribe(middleware, "s-1", "r-1");

        assertGauges(registry, middleware, 0, 0);
        assertEquals("INIT", subscriber.lifecycleState());

        feed(subscriber, new AgentEvent.RunStarted("s-1", "r-1"));
        assertGauges(registry, middleware, 1, 0);
        assertEquals("ACTIVE", subscriber.lifecycleState());

        // Duplicate start must not increment active twice.
        feed(subscriber, new AgentEvent.RunStarted("s-1", "r-1"));
        assertGauges(registry, middleware, 1, 0);

        feed(subscriber, new AgentEvent.TurnStarted("s-1", "r-1", 1));
        clock.advanceMillis(10);
        feed(subscriber, new AgentEvent.RunSuspended("s-1", "r-1", "batch-1", 1));
        assertGauges(registry, middleware, 0, 1);
        assertEquals("WAITING", subscriber.lifecycleState());

        // Duplicate suspension must not decrement active below zero or add another waiting run.
        feed(subscriber, new AgentEvent.RunSuspended("s-1", "r-1", "batch-1", 1));
        assertGauges(registry, middleware, 0, 1);

        clock.advanceMillis(150);
        feed(subscriber, new AgentEvent.RunResumed("s-1", "r-1", "batch-1", 1));
        assertGauges(registry, middleware, 1, 0);
        assertEquals("ACTIVE", subscriber.lifecycleState());

        // Duplicate resume must not increment active twice or make waiting negative.
        feed(subscriber, new AgentEvent.RunResumed("s-1", "r-1", "batch-1", 1));
        assertGauges(registry, middleware, 1, 0);

        clock.advanceMillis(10);
        feed(subscriber, new AgentEvent.RunCompleted("s-1", "r-1", completedResult()));
        assertGauges(registry, middleware, 0, 0);
        assertEquals("TERMINAL", subscriber.lifecycleState());

        assertEquals(
                1.0,
                registry.get(MicrometerAgentMetrics.RUN).tag("outcome", "success").counter().count());
        double runMillis = registry.get(MicrometerAgentMetrics.RUN_DURATION)
                .tag("outcome", "success")
                .timer()
                .totalTime(TimeUnit.MILLISECONDS);
        assertTrue(
                Math.abs(runMillis - 20.0) < 0.01,
                "waiting time must be excluded, expected 20ms but was " + runMillis);
        double turnMillis = registry.get(MicrometerAgentMetrics.TURN_DURATION)
                .tag("outcome", "success")
                .timer()
                .totalTime(TimeUnit.MILLISECONDS);
        assertTrue(
                Math.abs(turnMillis - 20.0) < 0.01,
                "turn wait time must be excluded too, expected 20ms but was " + turnMillis);
    }

    /** Verifies aborting while waiting clears the waiting gauge and ignores late terminal callbacks. */
    @Test
    void abortWhileWaitingReturnsWaitingToZeroAndDuplicatesStayAtZero() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ManualNanos clock = new ManualNanos();
        ObservabilityMiddleware middleware = newMiddleware(registry, clock);
        RunEventSubscriber subscriber = subscribe(middleware, "s-abort", "r-abort");

        feed(subscriber, new AgentEvent.RunStarted("s-abort", "r-abort"));
        clock.advanceMillis(10);
        feed(subscriber, new AgentEvent.RunSuspended("s-abort", "r-abort", "batch-1", 1));
        clock.advanceMillis(200);
        assertGauges(registry, middleware, 0, 1);

        feed(
                subscriber,
                new AgentEvent.RunFailed(
                        "s-abort", "r-abort", error("cancelled"), RunState.CANCELLED));
        assertGauges(registry, middleware, 0, 0);
        assertEquals("TERMINAL", subscriber.lifecycleState());

        // Late and duplicate callbacks are complete no-ops for gauges and counters.
        feed(
                subscriber,
                new AgentEvent.RunResumed("s-abort", "r-abort", "batch-1", 1),
                new AgentEvent.RunCompleted("s-abort", "r-abort", completedResult()),
                new AgentEvent.RunFailed("s-abort", "r-abort", error("late"), RunState.FAILED),
                new AgentEvent.RunSuspended("s-abort", "r-abort", "batch-2", 2));
        subscriber.onComplete();
        subscriber.onError(new RuntimeException("late stream error"));
        assertGauges(registry, middleware, 0, 0);

        assertEquals(
                1.0,
                registry.get(MicrometerAgentMetrics.RUN)
                        .tag("outcome", "cancelled")
                        .counter()
                        .count());
        assertNull(registry.find(MicrometerAgentMetrics.RUN).tag("outcome", "error").counter());
        double runMillis = registry.get(MicrometerAgentMetrics.RUN_DURATION)
                .tag("outcome", "cancelled")
                .timer()
                .totalTime(TimeUnit.MILLISECONDS);
        assertTrue(Math.abs(runMillis - 10.0) < 0.01, "was " + runMillis);
    }

    /** Verifies interleaved runs maintain correct aggregate gauges across all transitions. */
    @Test
    void interleavedRunsMaintainAggregateGauges() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ManualNanos clock = new ManualNanos();
        ObservabilityMiddleware middleware = newMiddleware(registry, clock);
        RunEventSubscriber first = subscribe(middleware, "s-a", "r-a");
        RunEventSubscriber second = subscribe(middleware, "s-b", "r-b");

        feed(first, new AgentEvent.RunStarted("s-a", "r-a"));
        feed(second, new AgentEvent.RunStarted("s-b", "r-b"));
        assertGauges(registry, middleware, 2, 0);

        feed(first, new AgentEvent.RunSuspended("s-a", "r-a", "batch-a", 1));
        assertGauges(registry, middleware, 1, 1);

        feed(second, new AgentEvent.RunSuspended("s-b", "r-b", "batch-b", 1));
        assertGauges(registry, middleware, 0, 2);

        feed(first, new AgentEvent.RunResumed("s-a", "r-a", "batch-a", 1));
        assertGauges(registry, middleware, 1, 1);

        feed(second, new AgentEvent.RunResumed("s-b", "r-b", "batch-b", 1));
        assertGauges(registry, middleware, 2, 0);

        feed(first, new AgentEvent.RunCompleted("s-a", "r-a", completedResult()));
        assertGauges(registry, middleware, 1, 0);

        feed(
                second,
                new AgentEvent.RunFailed(
                        "s-b", "r-b", error("failed"), RunState.FAILED));
        assertGauges(registry, middleware, 0, 0);

        // Duplicate terminal callbacks on both subscribers never negative.
        first.onComplete();
        second.onComplete();
        first.onError(new RuntimeException("ignored"));
        second.onError(new RuntimeException("ignored"));
        assertGauges(registry, middleware, 0, 0);
    }

    /** Verifies onComplete and onError release whichever gauge the run currently holds. */
    @Test
    void terminalCallbacksReleaseActiveOrWaitingGaugeOnce() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ManualNanos clock = new ManualNanos();
        ObservabilityMiddleware middleware = newMiddleware(registry, clock);

        RunEventSubscriber active = subscribe(middleware, "s-c1", "r-c1");
        feed(active, new AgentEvent.RunStarted("s-c1", "r-c1"));
        assertGauges(registry, middleware, 1, 0);
        active.onComplete();
        assertGauges(registry, middleware, 0, 0);
        active.onComplete();

        RunEventSubscriber waiting = subscribe(middleware, "s-c2", "r-c2");
        feed(
                waiting,
                new AgentEvent.RunStarted("s-c2", "r-c2"),
                new AgentEvent.RunSuspended("s-c2", "r-c2", "batch-c2", 1));
        assertGauges(registry, middleware, 0, 1);
        waiting.onError(new RuntimeException("stream broken"));
        assertGauges(registry, middleware, 0, 0);
        waiting.onError(new RuntimeException("duplicate"));
        waiting.onComplete();
        assertGauges(registry, middleware, 0, 0);

        RunEventSubscriber initial = subscribe(middleware, "s-c3", "r-c3");
        initial.onComplete();
        initial.onError(new RuntimeException("never started"));
        assertGauges(registry, middleware, 0, 0);
    }

    /** Verifies a restored run receiving RunResumed from INIT acquires only one active slot. */
    @Test
    void runResumedFromInitAcquiresActiveSlotWithoutDecrementingWaiting() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ObservabilityMiddleware middleware = newMiddleware(registry, new ManualNanos());
        middleware.initializeWaitingRuns(2);
        RunEventSubscriber restored = subscribe(middleware, "s-restored", "r-restored");

        assertEquals("INIT", restored.lifecycleState());
        assertGauges(registry, middleware, 0, 2);

        feed(restored, new AgentEvent.RunResumed("s-restored", "r-restored", "batch-r", 1));
        assertEquals("ACTIVE", restored.lifecycleState());
        assertGauges(registry, middleware, 1, 2);

        // Duplicate resume must not increment active again or decrement the seeded waiting baseline.
        feed(restored, new AgentEvent.RunResumed("s-restored", "r-restored", "batch-r", 1));
        assertGauges(registry, middleware, 1, 2);

        feed(restored, new AgentEvent.RunCompleted("s-restored", "r-restored", completedResult()));
        assertGauges(registry, middleware, 0, 2);
    }

    /** Verifies shutdown detach/close releases active and waiting gauge slots exactly once. */
    @Test
    void detachAndCloseReleaseOwnedGaugeSlotsExactlyOnce() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ObservabilityMiddleware middleware = newMiddleware(registry, new ManualNanos());

        RunEventSubscriber active = subscribe(middleware, "s-active-detach", "r-active-detach");
        feed(active, new AgentEvent.RunStarted("s-active-detach", "r-active-detach"));
        assertGauges(registry, middleware, 1, 0);
        active.close();
        assertEquals("TERMINAL", active.lifecycleState());
        assertGauges(registry, middleware, 0, 0);
        active.close();
        active.detach();
        feed(active, new AgentEvent.RunStarted("s-active-detach", "r-active-detach"));
        assertGauges(registry, middleware, 0, 0);

        RunEventSubscriber waiting = subscribe(middleware, "s-wait-detach", "r-wait-detach");
        feed(
                waiting,
                new AgentEvent.RunStarted("s-wait-detach", "r-wait-detach"),
                new AgentEvent.RunSuspended("s-wait-detach", "r-wait-detach", "batch-w", 1));
        assertGauges(registry, middleware, 0, 1);
        waiting.detach();
        assertEquals("TERMINAL", waiting.lifecycleState());
        assertGauges(registry, middleware, 0, 0);
        waiting.close();
        feed(waiting, new AgentEvent.RunResumed("s-wait-detach", "r-wait-detach", "batch-w", 1));
        assertGauges(registry, middleware, 0, 0);
    }

    /** Verifies restart seeding sets the waiting gauge and transitions preserve the snapshot baseline. */
    @Test
    void restartSnapshotBaselineIsPreservedAcrossNewRuns() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ManualNanos clock = new ManualNanos();
        ObservabilityMiddleware middleware = newMiddleware(registry, clock);
        middleware.initializeWaitingRuns(5);
        assertGauges(registry, middleware, 0, 5);

        RunEventSubscriber subscriber = subscribe(middleware, "s-seed", "r-seed");
        feed(
                subscriber,
                new AgentEvent.RunStarted("s-seed", "r-seed"),
                new AgentEvent.RunSuspended("s-seed", "r-seed", "batch-seed", 1));
        assertGauges(registry, middleware, 0, 6);

        feed(subscriber, new AgentEvent.RunResumed("s-seed", "r-seed", "batch-seed", 1));
        assertGauges(registry, middleware, 1, 5);

        feed(subscriber, new AgentEvent.RunCompleted("s-seed", "r-seed", completedResult()));
        assertGauges(registry, middleware, 0, 5);
    }

    private static ObservabilityMiddleware newMiddleware(
            SimpleMeterRegistry registry,
            ManualNanos clock) {
        return new ObservabilityMiddleware(
                registry,
                null,
                JaObservabilityOptions.defaults(),
                clock,
                Clock.systemUTC());
    }

    private static RunEventSubscriber subscribe(
            ObservabilityMiddleware middleware,
            String sessionId,
            String runId) {
        return (RunEventSubscriber) middleware
                .observeRun(SessionKey.of(sessionId), runId)
                .orElseThrow();
    }

    private static void assertGauges(
            SimpleMeterRegistry registry,
            ObservabilityMiddleware middleware,
            long active,
            long waiting) {
        assertEquals((double) active, registry.get(MicrometerAgentMetrics.RUN_ACTIVE).gauge().value());
        assertEquals((double) waiting, registry.get(MicrometerAgentMetrics.RUN_WAITING).gauge().value());
        assertEquals(active, middleware.activeRuns());
        assertEquals(waiting, middleware.waitingRuns());
        assertTrue(registry.get(MicrometerAgentMetrics.RUN_ACTIVE).gauge().value() >= 0.0);
        assertTrue(registry.get(MicrometerAgentMetrics.RUN_WAITING).gauge().value() >= 0.0);
    }

    /** Deterministic monotonic nanosecond source for timing assertions. */
    private static final class ManualNanos implements LongSupplier {
        private long nanos;

        @Override
        public long getAsLong() {
            return nanos;
        }

        void advanceMillis(long millis) {
            nanos += Duration.ofMillis(millis).toNanos();
        }
    }
}
