/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.observability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.AgentSession;
import io.github.kongweiguang.ja.agent.delivery.DeliveryCursor;
import io.github.kongweiguang.ja.agent.delivery.DeliverySubscription;
import io.github.kongweiguang.ja.agent.delivery.EventSink;
import io.github.kongweiguang.ja.agent.delivery.WireFrame;
import io.github.kongweiguang.ja.agent.governance.ExecutionAdmissionPolicy;
import io.github.kongweiguang.ja.agent.observability.micrometer.MicrometerAgentMetrics;
import io.github.kongweiguang.ja.agent.run.AgentResult;
import io.github.kongweiguang.ja.agent.run.AgentRun;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.model.ModelApi;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.StopReason;
import io.github.kongweiguang.ja.ai.model.Usage;
import io.github.kongweiguang.ja.ai.provider.AssistantMessageAccumulator;
import io.github.kongweiguang.ja.ai.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.spi.ProviderRegistry;
import io.github.kongweiguang.ja.ai.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.stream.CancellationTokenSource;
import io.github.kongweiguang.ja.ai.stream.DefaultEventStream;
import io.github.kongweiguang.ja.ai.stream.EventStream;
import io.github.kongweiguang.ja.ai.stream.ModelEventSink;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * End-to-end integration tests verifying that a {@link MicrometerAgentMetrics} facade wired into
 * {@link AgentRuntime} via {@code operationalMetrics(...)} reflects real runtime activity without
 * tests invoking any metric-recording or gauge-binding method directly.
 *
 * @author kongweiguang
 */
class OperationalMetricsIntegrationTest {
    /**
     * Runs two concurrent executions contending for one global run permit while holding an active
     * {@link DeliverySubscription} on the first run, asserting live gauges and admission-wait
     * timers update automatically in the backing {@link SimpleMeterRegistry}.
     */
    @Test
    void exportsRealSseSubscriptionGaugeAndAdmissionWaitTimer() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MicrometerAgentMetrics metrics = new MicrometerAgentMetrics(
                registry, JaObservabilityOptions.defaults());
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        GatedMockProvider provider = new GatedMockProvider(firstStarted, releaseFirst);
        ProviderRegistry providerRegistry = new ProviderRegistry(List.of(provider));

        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(ModelRef.mock("ops-metrics-test"))
                .providerRegistry(providerRegistry)
                .admissionPolicy(new ExecutionAdmissionPolicy(
                        1, 1, 1, 1, Duration.ofSeconds(5L)))
                .operationalMetrics(metrics)
                .build()) {
            assertEquals(
                    0.0,
                    registry.get(MicrometerAgentMetrics.SSE_SUBSCRIPTIONS_ACTIVE).gauge().value());

            AgentSession firstSession = runtime.openSession();
            AgentSession secondSession = runtime.openSession();
            AgentRun<String> firstRun = firstSession.prompt("run-1");
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS), "first run should enter model call");

            // Hold a real EventDelivery subscription open against the active run and observe 1 -> 0.
            try (DeliverySubscription subscription = runtime.eventDelivery().open(
                    firstRun.runKey(),
                    DeliveryCursor.START,
                    noOpSink(),
                    Duration.ofSeconds(5L),
                    Duration.ofSeconds(1L))) {
                assertEquals(
                        1.0,
                        registry.get(MicrometerAgentMetrics.SSE_SUBSCRIPTIONS_ACTIVE)
                                .gauge()
                                .value());

                // Submit second run while the single global permit is still held.
                CountDownLatch secondSubmitted = new CountDownLatch(1);
                CompletableFuture<AgentRun<String>> secondFuture =
                        CompletableFuture.supplyAsync(() -> {
                            secondSubmitted.countDown();
                            return secondSession.prompt("run-2");
                        });
                assertTrue(
                        secondSubmitted.await(5, TimeUnit.SECONDS),
                        "second run task should begin submission");
                // Keep the first run gated long enough that the second run genuinely waits.
                Thread.sleep(80L);
                releaseFirst.countDown();

                AgentResult<String> firstResult = firstRun.result()
                        .toCompletableFuture()
                        .get(10, TimeUnit.SECONDS);
                AgentRun<String> secondRun = secondFuture.get(5, TimeUnit.SECONDS);
                AgentResult<String> secondResult = secondRun.result()
                        .toCompletableFuture()
                        .get(10, TimeUnit.SECONDS);

                assertEquals(RunState.COMPLETED, firstResult.state());
                assertEquals(RunState.COMPLETED, secondResult.state());
            }

            awaitGaugeValue(registry, MicrometerAgentMetrics.SSE_SUBSCRIPTIONS_ACTIVE, 0.0);

            Timer admissionWait = registry.get(MicrometerAgentMetrics.ADMISSION_WAIT)
                    .tag("outcome", "success")
                    .timer();
            assertTrue(
                    admissionWait.count() >= 1L,
                    "Expected real admission wait samples, got " + admissionWait.count());
            assertTrue(
                    admissionWait.totalTime(TimeUnit.MILLISECONDS) > 0.0,
                    "Expected positive admission wait total duration, got "
                            + admissionWait.totalTime(TimeUnit.MILLISECONDS)
                            + "ms");
        }
    }

    /** Polls a gauge briefly so asynchronous virtual-thread cleanup never races assertion timing. */
    private static void awaitGaugeValue(
            SimpleMeterRegistry registry, String meterName, double expected)
            throws InterruptedException {
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(2L);
        double actual = registry.get(meterName).gauge().value();
        while (actual != expected && System.nanoTime() < deadlineNanos) {
            Thread.sleep(10L);
            actual = registry.get(meterName).gauge().value();
        }
        assertEquals(expected, actual, meterName);
    }

    private static EventSink noOpSink() {
        return new EventSink() {
            @Override
            public void send(WireFrame frame) {
                // Intentionally discard wire frames while holding the subscription open.
            }

            @Override
            public void complete() {
                // No-op for integration observation.
            }

            @Override
            public void fail(Throwable error) {
                // No-op for integration observation.
            }
        };
    }

    /** Minimal deterministic mock provider that gates only the first invocation. */
    private static final class GatedMockProvider implements ModelProvider {
        private final CountDownLatch firstStarted;
        private final CountDownLatch releaseFirst;
        private final AtomicInteger calls = new AtomicInteger();

        private GatedMockProvider(CountDownLatch firstStarted, CountDownLatch releaseFirst) {
            this.firstStarted = firstStarted;
            this.releaseFirst = releaseFirst;
        }

        @Override
        public String api() {
            return ModelApi.MOCK;
        }

        @Override
        public boolean supports(ModelRef model) {
            return model != null && ModelApi.MOCK.equals(model.api());
        }

        @Override
        public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
            int callIndex = calls.incrementAndGet();
            CancellationTokenSource requestCancellation = new CancellationTokenSource();
            AutoCloseable registration = cancellation.onCancel(
                    () -> requestCancellation.cancel(cancellation.reason()));
            DefaultEventStream<AssistantMessageEvent, AssistantMessage> stream =
                    new DefaultEventStream<>(
                            DefaultEventStream.DEFAULT_SUBSCRIBER_CAPACITY,
                            DefaultEventStream.DEFAULT_HISTORY_CAPACITY,
                            () -> requestCancellation.cancel("Stream cancelled"));
            Thread.startVirtualThread(() -> {
                AssistantMessageAccumulator accumulator =
                        new AssistantMessageAccumulator(request, stream, sink);
                try {
                    accumulator.start();
                    if (callIndex == 1) {
                        firstStarted.countDown();
                        if (!releaseFirst.await(5, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("timed out waiting to release first run");
                        }
                    }
                    int index = accumulator.beginText();
                    accumulator.appendText(index, "done-" + callIndex);
                    accumulator.endText(index);
                    AssistantMessage message = accumulator.complete(StopReason.STOP, Usage.ZERO, null);
                    accumulator.completeStream(
                            new AssistantMessageEvent.Done(message.stopReason(), message), message);
                } catch (Throwable error) {
                    JaException failure = error instanceof JaException jaException
                            ? jaException
                            : JaException.internalError("Gated mock provider failed", error);
                    AssistantMessage errorMessage = accumulator.error(failure);
                    accumulator.failStream(
                            new AssistantMessageEvent.Error(
                                    accumulator.errorStopReason(), errorMessage, failure),
                            failure);
                } finally {
                    try {
                        registration.close();
                    } catch (Exception ignored) {
                        // Nothing to clean up in test cancellation handle.
                    }
                    requestCancellation.close();
                }
            });
            return stream;
        }
    }
}
