/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.infrastructure.provider;

import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.CODEC;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.StopReason;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationTokenSource;
import io.github.kongweiguang.ja.ai.domain.stream.EventStream;
import io.github.kongweiguang.ja.ai.domain.stream.EventSubscriber;
import io.github.kongweiguang.ja.ai.domain.stream.SequencedEvent;
import io.github.kongweiguang.ja.ai.support.ProviderTestSupport.Collector;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * Verifies programmatic mock scripts use the same events, results, errors, and cancellation contracts.
 *
 * @author kongweiguang
 */
class MockModelProviderTest {
    /** Verifies text, thinking, tool call, and usage scripts replay in order. */
    @Test
    void replaysProgrammaticScript() throws Exception {
        MockModelProvider provider = new MockModelProvider(CODEC)
                .enqueueThinking("Think")
                .enqueueText("Hel", "lo")
                .enqueueToolCall("call-1", "weather", JsonObject.builder().put("city", "Paris").build())
                .enqueueUsage(new Usage(1, 2, 0, 0, 1, 3));
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                CompletionRequest.of(ModelRef.mock("mock-model"), "Hello"), CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        AssistantMessage message = stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        collector.awaitTerminal();

        assertEquals("Think", message.thinking());
        assertEquals("Hello", message.text());
        assertEquals("Paris", message.toolCalls().get(0).arguments().getString("city"));
        assertEquals(StopReason.TOOL_USE, message.stopReason());
        assertEquals(3, message.usage().totalTokens());
        assertInstanceOf(AssistantMessageEvent.Start.class, collector.payloads().get(0));
        assertInstanceOf(AssistantMessageEvent.Done.class,
                collector.payloads().get(collector.payloads().size() - 1));
        collector.close();
    }

    /** Verifies scripted failures become Error events and exceptional results. */
    @Test
    void replaysScriptedError() throws Exception {
        MockModelProvider provider = new MockModelProvider(CODEC)
                .enqueueError(JaException.providerError("expected", false, null, null));
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                CompletionRequest.of(ModelRef.mock("mock-model"), "Hello"), CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        collector.awaitTerminal();

        assertEquals(JaErrorCode.PROVIDER_ERROR, ((JaException) failure.getCause()).errorCode());
        assertInstanceOf(AssistantMessageEvent.Error.class,
                collector.payloads().get(collector.payloads().size() - 1));
        collector.close();
    }

    /** Verifies cancellation interrupts a long scripted delay instead of waiting for it. */
    @Test
    void cancellationInterruptsScriptedDelay() throws Exception {
        MockModelProvider provider = new MockModelProvider(CODEC)
                .enqueueDelay(Duration.ofSeconds(30));
        CancellationTokenSource cancellation = new CancellationTokenSource();
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                CompletionRequest.of(ModelRef.mock("mock-model"), "Hello"), cancellation);
        Collector collector = new Collector().attach(stream);
        CountDownLatch started = new CountDownLatch(1);
        stream.subscribe(new EventSubscriber<>() {
            @Override
            public void onEvent(SequencedEvent<AssistantMessageEvent> event) {
                if (event.event() instanceof AssistantMessageEvent.Start) {
                    started.countDown();
                }
            }
        });
        assertTrue(started.await(5, TimeUnit.SECONDS));

        cancellation.cancel("stop");
        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        collector.awaitTerminal();

        assertEquals(JaErrorCode.CANCELLED, ((JaException) failure.getCause()).errorCode());
        collector.close();
        cancellation.close();
    }
}
