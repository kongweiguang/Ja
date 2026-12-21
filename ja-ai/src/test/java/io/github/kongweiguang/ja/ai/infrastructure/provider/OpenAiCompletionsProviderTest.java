/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.infrastructure.provider;

import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.CODEC;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.CREDENTIALS;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.completions;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.request;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.sse;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.takeRequest;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.StopReason;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.ai.domain.spi.Credentials;
import io.github.kongweiguang.ja.ai.domain.spi.RetryPolicy;
import io.github.kongweiguang.ja.ai.domain.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationTokenSource;
import io.github.kongweiguang.ja.ai.domain.stream.EventStream;
import io.github.kongweiguang.ja.ai.domain.stream.EventSubscriber;
import io.github.kongweiguang.ja.ai.domain.stream.SequencedEvent;
import io.github.kongweiguang.ja.ai.infrastructure.http.OkHttpTransport;
import io.github.kongweiguang.ja.ai.support.ProviderTestSupport.Collector;
import io.github.kongweiguang.ja.ai.support.StreamingSseServer;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Real OkHttp/MockWebServer tests for completions SSE, tools, retries, truncation, and cancellation.
 *
 * @author kongweiguang
 */
class OpenAiCompletionsProviderTest {
    private MockWebServer server;
    private OkHttpTransport transport;
    private OpenAiCompletionsProvider provider;

    /** Starts an isolated local server and provider for each test. */
    @BeforeEach
    void setUp() throws Exception {
        server = new MockWebServer();
        server.start();
        transport = new OkHttpTransport();
        provider = new OpenAiCompletionsProvider(transport, CODEC, CREDENTIALS, RetryPolicy.none());
    }

    /** Releases client and server resources after each test. */
    @AfterEach
    void tearDown() throws Exception {
        transport.close();
        server.shutdown();
    }

    /** Verifies text deltas, final usage, terminal events, and the actual HTTP request body. */
    @Test
    void streamsTextAndSendsExpectedRequest() throws Exception {
        enqueueSse(200, ""
                + sse("{\"id\":\"chatcmpl-1\",\"choices\":[{\"delta\":{\"content\":\"Hel\"}}]}")
                + sse("{\"choices\":[{\"delta\":{\"content\":\"lo\"}}]}")
                + sse("{\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}],\"usage\":{"
                        + "\"prompt_tokens\":3,\"completion_tokens\":2,\"total_tokens\":5,"
                        + "\"prompt_tokens_details\":{\"cached_tokens\":1},"
                        + "\"completion_tokens_details\":{\"reasoning_tokens\":0}}}")
                + "data: [DONE]\n\n");
        Collector collector = new Collector();
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request(completions(server)), io.github.kongweiguang.ja.ai.domain.stream.CancellationToken.none());
        collector.attach(stream);

        AssistantMessage message = stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        collector.awaitTerminal();

        assertEquals("Hello", message.text());
        assertEquals(StopReason.STOP, message.stopReason());
        assertEquals("chatcmpl-1", message.responseId());
        assertEquals(3, message.usage().inputTokens());
        assertEquals(2, message.usage().outputTokens());
        assertEquals(1, message.usage().cacheReadTokens());
        assertEquals(2, collector.payloads().stream()
                .filter(AssistantMessageEvent.TextDelta.class::isInstance)
                .count());
        assertInstanceOf(AssistantMessageEvent.Done.class,
                collector.payloads().get(collector.payloads().size() - 1));

        RecordedRequest recorded = takeRequest(server);
        assertEquals("/v1/chat/completions", recorded.getPath());
        assertEquals("Bearer test-key", recorded.getHeader("Authorization"));
        var body = CODEC.parseObject(recorded.getBody().readUtf8());
        assertEquals(true, body.getBoolean("stream"));
        assertEquals(true, body.getObject("stream_options").getBoolean("include_usage"));
        assertEquals("test-model", body.getString("model"));
        assertEquals("system", body.getArray("messages").get(0) instanceof io.github.kongweiguang.ja.ai.domain.json.JsonObject system
                ? system.getString("role")
                : null);
        collector.close();
    }

    /** Verifies reasoning_content becomes thinking blocks before subsequent visible text. */
    @Test
    void streamsReasoningContentAsThinking() throws Exception {
        enqueueSse(200, ""
                + sse("{\"choices\":[{\"delta\":{\"reasoning_content\":\"Think\"}}]}")
                + sse("{\"choices\":[{\"delta\":{\"content\":\"Answer\"}}]}")
                + sse("{\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}")
                + "data: [DONE]\n\n");
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request(completions(server)), io.github.kongweiguang.ja.ai.domain.stream.CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        AssistantMessage message = stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        collector.awaitTerminal();

        assertEquals("Think", message.thinking());
        assertEquals("Answer", message.text());
        assertTrue(collector.payloads().stream().anyMatch(AssistantMessageEvent.ThinkingDelta.class::isInstance));
        assertTrue(collector.payloads().stream().anyMatch(AssistantMessageEvent.TextDelta.class::isInstance));
        collector.close();
    }

    /** Verifies interleaved provider indices assemble independent parallel tool calls correctly. */
    @Test
    void assemblesParallelToolCallFragmentsByIndex() throws Exception {
        enqueueSse(200, ""
                + sse("{\"choices\":[{\"delta\":{\"tool_calls\":["
                        + "{\"index\":0,\"id\":\"call-0\",\"function\":{\"name\":\"weather\",\"arguments\":\"{\\\"ci\"}},"
                        + "{\"index\":1,\"id\":\"call-1\",\"function\":{\"name\":\"time\",\"arguments\":\"{\\\"zo\"}}"
                        + "]}}]}")
                + sse("{\"choices\":[{\"delta\":{\"tool_calls\":["
                        + "{\"index\":1,\"function\":{\"arguments\":\"ne\\\":\\\"UTC\\\"}\"}},"
                        + "{\"index\":0,\"function\":{\"arguments\":\"ty\\\":\\\"Paris\\\"}\"}}"
                        + "]}}]}")
                + sse("{\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}")
                + "data: [DONE]\n\n");
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request(completions(server)), io.github.kongweiguang.ja.ai.domain.stream.CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        AssistantMessage message = stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        collector.awaitTerminal();

        assertEquals(StopReason.TOOL_USE, message.stopReason());
        assertEquals(2, message.toolCalls().size());
        ToolCall weather = message.toolCalls().get(0);
        ToolCall time = message.toolCalls().get(1);
        assertEquals("call-0", weather.id());
        assertEquals("Paris", weather.arguments().getString("city"));
        assertEquals("call-1", time.id());
        assertEquals("UTC", time.arguments().getString("zone"));
        assertNull(weather.argumentsError());
        assertEquals(4, collector.payloads().stream()
                .filter(AssistantMessageEvent.ToolCallDelta.class::isInstance)
                .count());
        collector.close();
    }

    /** Verifies malformed arguments remain visible as a safe error summary without raw JSON or secrets. */
    @Test
    void capturesInvalidToolArgumentsWithoutLeakingRawJson() throws Exception {
        String rawArguments = "{\"api_key\":\"sk-live-secret987654\"";
        String encodedArguments = rawArguments.replace("\\", "\\\\").replace("\"", "\\\"");
        enqueueSse(200, ""
                + sse("{\"choices\":[{\"delta\":{\"tool_calls\":[{"
                        + "\"index\":0,\"id\":\"bad-call\",\"function\":{\"name\":\"weather\","
                        + "\"arguments\":\"" + encodedArguments + "\"}}]}}]}")
                + sse("{\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}")
                + "data: [DONE]\n\n");
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request(completions(server)), io.github.kongweiguang.ja.ai.domain.stream.CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        AssistantMessage message = stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        collector.awaitTerminal();

        ToolCall call = message.toolCalls().get(0);
        assertTrue(call.hasArgumentsError());
        assertTrue(call.argumentsError().contains("Malformed JSON object"));
        assertTrue(call.argumentsError().contains("raw length=" + rawArguments.length()));
        assertFalse(call.argumentsError().contains("api_key"));
        assertFalse(call.argumentsError().contains("sk-live-secret987654"));
        assertEquals(0, call.arguments().size());
        assertEquals(StopReason.TOOL_USE, message.stopReason());
        collector.close();
    }

    /** Verifies incomplete tool argument fragments are invalidated without echoing raw secrets. */
    @Test
    void incompleteToolArgumentsNeverLeakRawSecretIntoErrorSnapshot() throws Exception {
        String fragment = "{\"api_key\":\"sk-live-secret987654";
        String encodedFragment = fragment.replace("\"", "\\\"");
        server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sse("{\"choices\":[{\"delta\":{\"tool_calls\":[{"
                        + "\"index\":0,\"id\":\"call-1\",\"function\":{\"name\":\"weather\","
                        + "\"arguments\":\"" + encodedFragment + "\"}}]}}]}"))
                .setSocketPolicy(SocketPolicy.DISCONNECT_AT_END));
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request(completions(server)), io.github.kongweiguang.ja.ai.domain.stream.CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        collector.awaitTerminal();

        assertInstanceOf(JaException.class, failure.getCause());
        AssistantMessageEvent.Error error = (AssistantMessageEvent.Error) collector.payloads()
                .get(collector.payloads().size() - 1);
        ToolCall call = error.errorMessage().toolCalls().get(0);
        assertTrue(call.hasArgumentsError());
        assertFalse(call.argumentsError().contains("sk-live-secret987654"));
        assertFalse(call.argumentsError().contains("api_key"));
        assertTrue(call.argumentsError().contains("raw length=" + fragment.length()));
        collector.close();
    }

    /** Verifies authentication response bodies are discarded instead of leaking reflected credentials. */
    @Test
    void authenticationFailureDiscardsUpstreamResponseBody() throws Exception {
        server.enqueue(new MockResponse()
                .setResponseCode(401)
                .setBody("{\"error\":\"bad key\",\"apiKey\":\"sk-live-secret987654\"}"));
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request(completions(server)), io.github.kongweiguang.ja.ai.domain.stream.CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        collector.awaitTerminal();

        JaException error = (JaException) failure.getCause();
        assertEquals(JaErrorCode.UNAUTHORIZED, error.errorCode());
        assertEquals("HTTP 401 authentication failed", error.getMessage());
        assertFalse(error.getMessage().contains("sk-live-secret987654"));
        assertFalse(error.getMessage().contains("bad key"));
        AssistantMessageEvent.Error terminal = (AssistantMessageEvent.Error) collector.payloads()
                .get(collector.payloads().size() - 1);
        assertFalse(terminal.errorMessage().errorMessage().contains("sk-live-secret987654"));
        collector.close();
    }

    /** Verifies a 429 Retry-After response is retried before any visible output. */
    @Test
    void retriesRateLimitWithRetryAfterBeforeVisibleOutput() throws Exception {
        server.enqueue(new MockResponse()
                .setResponseCode(429)
                .setHeader("Retry-After", "0")
                .setBody("{\"error\":\"limited\"}"));
        enqueueSse(200, ""
                + sse("{\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}")
                + sse("{\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}")
                + "data: [DONE]\n\n");
        provider = new OpenAiCompletionsProvider(
                transport,
                CODEC,
                CREDENTIALS,
                RetryPolicy.exponential(3, Duration.ofMillis(1), Duration.ofMillis(5)));
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request(completions(server)), io.github.kongweiguang.ja.ai.domain.stream.CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        AssistantMessage message = stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        collector.awaitTerminal();

        assertEquals("ok", message.text());
        assertEquals(2, server.getRequestCount());
        assertNotNull(takeRequest(server));
        assertNotNull(takeRequest(server));
        collector.close();
    }

    /** Verifies a truncated stream after visible text fails once and is never replayed. */
    @Test
    void doesNotReplayVisibleOutputAfterDisconnect() throws Exception {
        server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sse("{\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}"))
                .setSocketPolicy(SocketPolicy.DISCONNECT_AT_END));
        provider = new OpenAiCompletionsProvider(
                transport,
                CODEC,
                CREDENTIALS,
                RetryPolicy.exponential(3, Duration.ofMillis(1), Duration.ofMillis(5)));
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request(completions(server)), io.github.kongweiguang.ja.ai.domain.stream.CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        collector.awaitTerminal();

        assertEquals(1, server.getRequestCount());
        assertInstanceOf(JaException.class, failure.getCause());
        assertInstanceOf(AssistantMessageEvent.Error.class,
                collector.payloads().get(collector.payloads().size() - 1));
        AssistantMessageEvent.Error error = (AssistantMessageEvent.Error) collector.payloads()
                .get(collector.payloads().size() - 1);
        assertEquals("partial", error.errorMessage().text());
        assertEquals(StopReason.ERROR, error.reason());
        collector.close();
    }

    /** Verifies external cancellation interrupts an open SSE socket and terminates promptly. */
    @Test
    void cancellationInterruptsOpenSseStream() throws Exception {
        try (StreamingSseServer openServer = new StreamingSseServer(
                     sse("{\"choices\":[{\"delta\":{\"content\":\"waiting\"}}]}"));
             CancellationTokenSource cancellation = new CancellationTokenSource();
             Collector collector = new Collector()) {
            EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                    request(completions(openServer.uri("/v1/chat/completions"))), cancellation);
            CountDownLatch delta = new CountDownLatch(1);
            collector.attach(stream);
            stream.subscribe(new EventSubscriber<>() {
                @Override
                public void onEvent(SequencedEvent<AssistantMessageEvent> event) {
                    if (event.event() instanceof AssistantMessageEvent.TextDelta) {
                        delta.countDown();
                    }
                }
            });
            assertTrue(delta.await(5, TimeUnit.SECONDS));

            long started = System.nanoTime();
            cancellation.cancel("test-stop");
            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            collector.awaitTerminal();

            assertTrue(elapsedMillis < 3_000, "Cancellation took " + elapsedMillis + "ms");
            assertInstanceOf(JaException.class, failure.getCause());
            assertEquals(JaErrorCode.CANCELLED, ((JaException) failure.getCause()).errorCode());
            assertEquals(StopReason.ABORTED, ((AssistantMessageEvent.Error) collector.payloads()
                    .get(collector.payloads().size() - 1)).reason());
            openServer.verifyNoServerFailure();
        }
    }

    /** Verifies metadata from a failed pre-output attempt cannot leak into a successful retry. */
    @Test
    void retryDoesNotLeakPriorResponseMetadata() throws Exception {
        server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sse("{\"id\":\"stale\",\"choices\":[]}"))
                .setSocketPolicy(SocketPolicy.DISCONNECT_AT_END));
        enqueueSse(200, ""
                + sse("{\"choices\":[{\"delta\":{\"content\":\"fresh\"}}]}")
                + sse("{\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}")
                + "data: [DONE]\n\n");
        provider = new OpenAiCompletionsProvider(
                transport,
                CODEC,
                CREDENTIALS,
                RetryPolicy.exponential(3, Duration.ofMillis(1), Duration.ofMillis(5)));
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request(completions(server)), io.github.kongweiguang.ja.ai.domain.stream.CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        AssistantMessage message = stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        collector.awaitTerminal();

        assertEquals(2, server.getRequestCount());
        assertEquals("fresh", message.text());
        assertNull(message.responseId());
        collector.close();
    }

    /** Verifies tool index overflow is a third-party protocol error, not an internal crash. */
    @Test
    void rejectsToolIndexOverflowAsProtocolError() throws Exception {
        enqueueSse(200, sse("{\"choices\":[{\"delta\":{\"tool_calls\":[{"
                + "\"index\":2147483648,\"id\":\"call\",\"function\":{\"name\":\"weather\","
                + "\"arguments\":\"{}\"}}]}}]}"));
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request(completions(server)), io.github.kongweiguang.ja.ai.domain.stream.CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        collector.awaitTerminal();

        assertEquals(JaErrorCode.PROTOCOL_ERROR, ((JaException) failure.getCause()).errorCode());
        collector.close();
    }

    /** Verifies setup failures become Error events without making a network request. */
    @Test
    void missingCredentialFailsWithoutHttpRequest() throws Exception {
        provider = new OpenAiCompletionsProvider(
                transport, CODEC, Credentials.ofMap(Map.of()), RetryPolicy.none());
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request(completions(server)), io.github.kongweiguang.ja.ai.domain.stream.CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        collector.awaitTerminal();

        assertEquals(JaErrorCode.UNAUTHORIZED, ((JaException) failure.getCause()).errorCode());
        assertEquals(0, server.getRequestCount());
        assertFalse(collector.payloads().stream().anyMatch(AssistantMessageEvent.Start.class::isInstance));
        collector.close();
    }

    /** Verifies duplicate keys and trailing tokens are preserved as explicit argument errors. */
    @Test
    void rejectsDuplicateAndTrailingToolArgumentTokensAsInvalidCalls() throws Exception {
        String duplicate = "{\"city\":\"Paris\",\"city\":\"London\"}";
        String trailing = "{\"city\":\"Paris\"} trailing";
        String encodedDuplicate = duplicate.replace("\\", "\\\\").replace("\"", "\\\"");
        String encodedTrailing = trailing.replace("\\", "\\\\").replace("\"", "\\\"");
        enqueueSse(200, ""
                + sse("{\"choices\":[{\"delta\":{\"tool_calls\":["
                        + "{\"index\":0,\"id\":\"dup\",\"function\":{\"name\":\"weather\","
                        + "\"arguments\":\"" + encodedDuplicate + "\"}},"
                        + "{\"index\":1,\"id\":\"trail\",\"function\":{\"name\":\"weather\","
                        + "\"arguments\":\"" + encodedTrailing + "\"}}]}}]}")
                + sse("{\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}")
                + "data: [DONE]\n\n");
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request(completions(server)), io.github.kongweiguang.ja.ai.domain.stream.CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        AssistantMessage message = stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        collector.awaitTerminal();

        assertEquals(2, message.toolCalls().size());
        for (ToolCall call : message.toolCalls()) {
            assertTrue(call.hasArgumentsError());
            assertTrue(call.argumentsError().contains("Malformed JSON object"));
            assertFalse(call.argumentsError().contains("Paris"));
            assertFalse(call.argumentsError().contains("London"));
        }
        collector.close();
    }

    /** Enqueues one successful SSE response. */
    private void enqueueSse(int status, String body) {
        server.enqueue(new MockResponse()
                .setResponseCode(status)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(body));
    }
}
