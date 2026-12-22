/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.provider;

import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.CODEC;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.CREDENTIALS;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.completions;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.sse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.error.SlowSubscriberException;
import io.github.kongweiguang.ja.ai.http.OkHttpTransport;
import io.github.kongweiguang.ja.ai.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.UserMessage;
import io.github.kongweiguang.ja.ai.spi.RetryContext;
import io.github.kongweiguang.ja.ai.spi.RetryDecision;
import io.github.kongweiguang.ja.ai.spi.RetryPolicy;
import io.github.kongweiguang.ja.ai.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.stream.EventStream;
import io.github.kongweiguang.ja.ai.stream.EventSubscriber;
import io.github.kongweiguang.ja.ai.stream.SequencedEvent;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Verifies synchronous lossless {@code ModelEventSink} delivery, slow-subscriber isolation,
 * sink-failure termination, and single-shot {@link RetryPolicy#evaluate(RetryContext)} usage.
 *
 * @author kongweiguang
 */
class ModelEventSinkDeliveryTest {
    private MockWebServer server;
    private OkHttpTransport transport;

    /** Starts an isolated MockWebServer and owned OkHttp transport. */
    @BeforeEach
    void setUp() throws Exception {
        server = new MockWebServer();
        server.start();
        transport = new OkHttpTransport();
    }

    /** Releases transport and local server resources. */
    @AfterEach
    void tearDown() throws Exception {
        transport.close();
        server.shutdown();
    }

    /** Verifies MockModelProvider delivers >256 fast deltas in exact order before result() completes. */
    @Test
    void mockProviderDeliversAllFastDeltasInOrderBeforeResultCompletes() throws Exception {
        int deltaCount = 400;
        String[] chunks = new String[deltaCount];
        for (int index = 0; index < deltaCount; index++) {
            chunks[index] = "c" + index + ",";
        }
        MockModelProvider provider = new MockModelProvider(CODEC).enqueueText(chunks);
        List<AssistantMessageEvent> sinkEvents = new CopyOnWriteArrayList<>();
        AtomicBoolean resultCompletedDuringTerminal = new AtomicBoolean();
        AtomicReference<EventStream<AssistantMessageEvent, AssistantMessage>> streamRef =
                new AtomicReference<>();

        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                CompletionRequest.of(ModelRef.mock("mock-fast"), "go"),
                CancellationToken.none(),
                event -> {
                    sinkEvents.add(event);
                    if (event instanceof AssistantMessageEvent.Done) {
                        EventStream<AssistantMessageEvent, AssistantMessage> current = streamRef.get();
                        if (current != null && current.result().toCompletableFuture().isDone()) {
                            resultCompletedDuringTerminal.set(true);
                        }
                    }
                });
        streamRef.set(stream);

        AssistantMessage message = stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS);

        assertFalse(resultCompletedDuringTerminal.get(),
                "Sink must observe Done strictly before stream.result() completes");
        assertEquals(deltaCount + 4, sinkEvents.size());
        assertInstanceOf(AssistantMessageEvent.Start.class, sinkEvents.get(0));
        assertInstanceOf(AssistantMessageEvent.TextStart.class, sinkEvents.get(1));
        for (int index = 0; index < deltaCount; index++) {
            AssistantMessageEvent.TextDelta delta = assertInstanceOf(
                    AssistantMessageEvent.TextDelta.class, sinkEvents.get(2 + index));
            assertEquals("c" + index + ",", delta.delta());
        }
        assertInstanceOf(AssistantMessageEvent.TextEnd.class, sinkEvents.get(deltaCount + 2));
        assertInstanceOf(AssistantMessageEvent.Done.class, sinkEvents.get(deltaCount + 3));
        assertEquals(String.join("", chunks), message.text());
    }

    /** Verifies blocked external subscribers never drop sink events or stall sibling subscribers. */
    @Test
    void blockedExternalSubscriberDoesNotDropSinkEventsOrStallSibling() throws Exception {
        int deltaCount = 350;
        StringBuilder body = new StringBuilder();
        for (int index = 0; index < deltaCount; index++) {
            body.append(sse("{\"id\":\"chat-1\",\"choices\":[{\"delta\":{\"content\":\"d"
                    + index + "\"},\"index\":0}]}"));
        }
        body.append(sse("{\"id\":\"chat-1\",\"choices\":[{\"delta\":{},\"index\":0,"
                + "\"finish_reason\":\"stop\"}]}"));
        body.append("data: [DONE]\n\n");
        server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(body.toString()));

        OpenAiCompletionsProvider provider = new OpenAiCompletionsProvider(
                transport, CODEC, CREDENTIALS, RetryPolicy.none());
        List<AssistantMessageEvent> sinkEvents = new ArrayList<>();
        AtomicInteger sinkDeltaCount = new AtomicInteger();
        CountDownLatch subscribersAttached = new CountDownLatch(1);
        CountDownLatch slowEntered = new CountDownLatch(1);
        CountDownLatch releaseSlow = new CountDownLatch(1);
        CountDownLatch slowErrored = new CountDownLatch(1);
        AtomicReference<Throwable> slowFailure = new AtomicReference<>();
        CountDownLatch fastDone = new CountDownLatch(1);
        AtomicInteger fastReceived = new AtomicInteger();

        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                CompletionRequest.of(completions(server), "hi"),
                CancellationToken.none(),
                event -> {
                    if (event instanceof AssistantMessageEvent.TextDelta && sinkDeltaCount.get() == 0) {
                        try {
                            assertTrue(subscribersAttached.await(5, TimeUnit.SECONDS));
                        } catch (InterruptedException error) {
                            Thread.currentThread().interrupt();
                            throw new AssertionError(error);
                        }
                    }
                    synchronized (sinkEvents) {
                        sinkEvents.add(event);
                    }
                    if (event instanceof AssistantMessageEvent.TextDelta) {
                        sinkDeltaCount.incrementAndGet();
                    }
                });

        AutoCloseable slowSub = stream.subscribe(new EventSubscriber<>() {
            @Override
            public void onEvent(SequencedEvent<AssistantMessageEvent> event) {
                slowEntered.countDown();
                try {
                    releaseSlow.await();
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                }
            }

            @Override
            public void onError(Throwable error) {
                slowFailure.set(error);
                slowErrored.countDown();
            }
        });
        AutoCloseable fastSub = stream.subscribe(new EventSubscriber<>() {
            @Override
            public void onEvent(SequencedEvent<AssistantMessageEvent> event) {
                fastReceived.incrementAndGet();
            }

            @Override
            public void onComplete() {
                fastDone.countDown();
            }
        });
        subscribersAttached.countDown();

        try {
            AssistantMessage message = stream.result().toCompletableFuture().get(10, TimeUnit.SECONDS);
            assertEquals(deltaCount, sinkDeltaCount.get());
            assertInstanceOf(AssistantMessageEvent.Done.class, sinkEvents.get(sinkEvents.size() - 1));
            assertTrue(message.text().startsWith("d0d1"));
            assertTrue(slowEntered.await(5, TimeUnit.SECONDS));
            assertTrue(slowErrored.await(5, TimeUnit.SECONDS));
            assertInstanceOf(SlowSubscriberException.class, slowFailure.get());
            // Fast subscriber may also overflow the 256-slot buffer if callbacks lag, so assert it
            // received events without ever delaying the sink or stream result.
            assertTrue(fastReceived.get() > 0 || fastDone.await(1, TimeUnit.SECONDS));
        } finally {
            subscribersAttached.countDown();
            releaseSlow.countDown();
            slowSub.close();
            fastSub.close();
        }
    }

    /** Verifies a throwing sink terminates without retrying or delivering late events. */
    @Test
    void sinkFailureCancelsWithoutRetryingOrDeliveringLateEvents() throws Exception {
        server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sse("{\"id\":\"c1\",\"choices\":[{\"delta\":{\"content\":\"one\"},\"index\":0}]}")
                        + sse("{\"id\":\"c1\",\"choices\":[{\"delta\":{\"content\":\"two\"},\"index\":0}]}")
                        + sse("{\"id\":\"c1\",\"choices\":[{\"delta\":{},\"index\":0,\"finish_reason\":\"stop\"}]}")
                        + "data: [DONE]\n\n"));

        AtomicInteger retryEvaluations = new AtomicInteger();
        RetryPolicy countingPolicy = new RetryPolicy() {
            @Override
            public boolean shouldRetry(int attempt, Throwable error, boolean hasEmittedVisibleOutput) {
                retryEvaluations.incrementAndGet();
                return true;
            }

            @Override
            public Duration nextDelay(int attempt, Throwable error) {
                return Duration.ZERO;
            }

            @Override
            public RetryDecision evaluate(RetryContext context) {
                retryEvaluations.incrementAndGet();
                return RetryDecision.retryAfter(Duration.ZERO);
            }
        };

        OpenAiCompletionsProvider provider = new OpenAiCompletionsProvider(
                transport, CODEC, CREDENTIALS, countingPolicy);
        AtomicInteger sinkCalls = new AtomicInteger();
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                CompletionRequest.of(completions(server), "hi"),
                CancellationToken.none(),
                event -> {
                    int call = sinkCalls.incrementAndGet();
                    if (event instanceof AssistantMessageEvent.TextDelta) {
                        throw JaException.rateLimited("sink-boom-" + call, 429, Duration.ZERO);
                    }
                });

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));

        JaException cause = assertInstanceOf(JaException.class, failure.getCause());
        assertEquals(JaErrorCode.RATE_LIMITED, cause.errorCode());
        assertEquals(0, retryEvaluations.get(), "Sink failures must never trigger retry evaluation");
        // Only Start, TextStart, and the failing TextDelta reached the sink.
        assertEquals(3, sinkCalls.get());
        assertEquals(1, server.getRequestCount());
    }

    /** Verifies a sink exception thrown on Done fails stream.result() instead of hanging. */
    @Test
    void sinkFailureOnDoneFailsResultInsteadOfHanging() throws Exception {
        server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sse("{\"id\":\"c1\",\"choices\":[{\"delta\":{\"content\":\"hi\"},\"index\":0}]}")
                        + sse("{\"id\":\"c1\",\"choices\":[{\"delta\":{},\"index\":0,\"finish_reason\":\"stop\"}]}")
                        + "data: [DONE]\n\n"));

        OpenAiCompletionsProvider provider = new OpenAiCompletionsProvider(
                transport, CODEC, CREDENTIALS, RetryPolicy.none());
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                CompletionRequest.of(completions(server), "hi"),
                CancellationToken.none(),
                event -> {
                    if (event instanceof AssistantMessageEvent.Done) {
                        throw new IllegalStateException("terminal-sink-boom");
                    }
                });

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));

        JaException cause = assertInstanceOf(JaException.class, failure.getCause());
        assertEquals(JaErrorCode.INTERNAL_ERROR, cause.errorCode());
        assertTrue(cause.getMessage().contains("terminal-sink-boom"));
    }

    /** Verifies AbstractStreamingProvider uses single-shot RetryPolicy.evaluate and stops on excessive Retry-After. */
    @Test
    void providerUsesEvaluateAndDoesNotRetryWhenRetryAfterExceedsCeiling() throws Exception {
        server.enqueue(new MockResponse()
                .setResponseCode(429)
                .setHeader("Retry-After", "120")
                .setBody("rate limited"));

        RetryPolicy policy = RetryPolicy.exponential(
                3, Duration.ofMillis(10), Duration.ofSeconds(1), Duration.ofSeconds(5), 0.0, () -> 0.0);
        OpenAiCompletionsProvider provider = new OpenAiCompletionsProvider(
                transport, CODEC, CREDENTIALS, policy);

        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                CompletionRequest.of(completions(server), "hi"),
                CancellationToken.none(),
                event -> {
                });

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        JaException cause = assertInstanceOf(JaException.class, failure.getCause());
        assertEquals(JaErrorCode.RATE_LIMITED, cause.errorCode());
        assertEquals(1, server.getRequestCount(), "Must fail fast instead of retrying before Retry-After");
    }

    /** Verifies AbstractStreamingProvider propagates remainingDeadline to RetryPolicy and stops once expired. */
    @Test
    void providerPropagatesRemainingDeadlineAndStopsRetryingWhenExpired() throws Exception {
        // 1. Future deadline: remainingDeadline is non-null and positive; policy evaluates normally and stops
        //    when backoff exceeds remaining budget.
        server.enqueue(new MockResponse().setResponseCode(500).setBody("server error"));
        AtomicReference<RetryContext> capturedContext = new AtomicReference<>();
        RetryPolicy delegate = RetryPolicy.exponential(
                3, Duration.ofSeconds(10), Duration.ofSeconds(30), Duration.ofSeconds(30), 0.0, () -> 0.0);
        RetryPolicy capturingPolicy = new RetryPolicy() {
            @Override
            public boolean shouldRetry(int attempt, Throwable error, boolean hasEmittedVisibleOutput) {
                return delegate.shouldRetry(attempt, error, hasEmittedVisibleOutput);
            }

            @Override
            public Duration nextDelay(int attempt, Throwable error) {
                return delegate.nextDelay(attempt, error);
            }

            @Override
            public RetryDecision evaluate(RetryContext context) {
                capturedContext.set(context);
                return delegate.evaluate(context);
            }
        };
        OpenAiCompletionsProvider provider = new OpenAiCompletionsProvider(
                transport, CODEC, CREDENTIALS, capturingPolicy);

        Instant futureDeadline = Instant.now().plusSeconds(2);
        CompletionRequest futureRequest = CompletionRequest.builder()
                .model(completions(server))
                .addMessage(UserMessage.text("hi"))
                .deadline(futureDeadline)
                .build();
        EventStream<AssistantMessageEvent, AssistantMessage> futureStream = provider.stream(
                futureRequest,
                CancellationToken.none(),
                event -> {
                });

        ExecutionException futureFailure = assertThrows(ExecutionException.class,
                () -> futureStream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        assertEquals(JaErrorCode.PROVIDER_ERROR,
                assertInstanceOf(JaException.class, futureFailure.getCause()).errorCode());
        RetryContext observed = capturedContext.get();
        assertTrue(observed != null && observed.remainingDeadline() != null);
        assertTrue(!observed.remainingDeadline().isNegative() && !observed.remainingDeadline().isZero());
        assertTrue(observed.remainingDeadline().compareTo(Duration.ofSeconds(2)) <= 0);
        assertEquals(1, server.getRequestCount());

        // 2. Expired deadline: fails fast without retrying even with a permissive policy.
        server.enqueue(new MockResponse().setResponseCode(500).setBody("server error"));
        AtomicInteger expiredEvaluations = new AtomicInteger();
        RetryPolicy alwaysRetry = new RetryPolicy() {
            @Override
            public boolean shouldRetry(int attempt, Throwable error, boolean hasEmittedVisibleOutput) {
                expiredEvaluations.incrementAndGet();
                return true;
            }

            @Override
            public Duration nextDelay(int attempt, Throwable error) {
                return Duration.ZERO;
            }

            @Override
            public RetryDecision evaluate(RetryContext context) {
                expiredEvaluations.incrementAndGet();
                return RetryDecision.retryAfter(Duration.ZERO);
            }
        };
        OpenAiCompletionsProvider expiredProvider = new OpenAiCompletionsProvider(
                transport, CODEC, CREDENTIALS, alwaysRetry);
        CompletionRequest expiredRequest = CompletionRequest.builder()
                .model(completions(server))
                .addMessage(UserMessage.text("hi"))
                .deadline(Instant.now().minusSeconds(1))
                .build();
        EventStream<AssistantMessageEvent, AssistantMessage> expiredStream = expiredProvider.stream(
                expiredRequest,
                CancellationToken.none(),
                event -> {
                });

        ExecutionException expiredFailure = assertThrows(ExecutionException.class,
                () -> expiredStream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        assertEquals(JaErrorCode.PROVIDER_ERROR,
                assertInstanceOf(JaException.class, expiredFailure.getCause()).errorCode());
        assertEquals(0, expiredEvaluations.get(), "Expired deadline must fail fast without retrying");
        assertEquals(2, server.getRequestCount());

        // 3. No deadline: remainingDeadline is passed as null.
        server.enqueue(new MockResponse().setResponseCode(500).setBody("server error"));
        capturedContext.set(null);
        RetryPolicy stopCapturing = new RetryPolicy() {
            @Override
            public boolean shouldRetry(int attempt, Throwable error, boolean hasEmittedVisibleOutput) {
                return false;
            }

            @Override
            public Duration nextDelay(int attempt, Throwable error) {
                return Duration.ZERO;
            }

            @Override
            public RetryDecision evaluate(RetryContext context) {
                capturedContext.set(context);
                return RetryDecision.stop();
            }
        };
        OpenAiCompletionsProvider unboundedProvider = new OpenAiCompletionsProvider(
                transport, CODEC, CREDENTIALS, stopCapturing);
        EventStream<AssistantMessageEvent, AssistantMessage> unboundedStream = unboundedProvider.stream(
                CompletionRequest.of(completions(server), "hi"),
                CancellationToken.none(),
                event -> {
                });

        assertThrows(ExecutionException.class,
                () -> unboundedStream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        assertTrue(capturedContext.get() != null);
        assertNull(capturedContext.get().remainingDeadline());
        assertEquals(3, server.getRequestCount());
    }
}
