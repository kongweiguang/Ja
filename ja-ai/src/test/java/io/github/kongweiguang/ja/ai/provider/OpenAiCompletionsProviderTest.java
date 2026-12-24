/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.provider;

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

import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.model.CompatibilityProfile;
import io.github.kongweiguang.ja.ai.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.model.ModelApi;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.PromptCachePolicy;
import io.github.kongweiguang.ja.ai.model.StopReason;
import io.github.kongweiguang.ja.ai.model.TextContent;
import io.github.kongweiguang.ja.ai.model.ToolCall;
import io.github.kongweiguang.ja.ai.model.Usage;
import io.github.kongweiguang.ja.ai.model.UserMessage;
import io.github.kongweiguang.ja.ai.spi.Credentials;
import io.github.kongweiguang.ja.ai.spi.RetryPolicy;
import io.github.kongweiguang.ja.ai.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.stream.CancellationTokenSource;
import io.github.kongweiguang.ja.ai.stream.EventStream;
import io.github.kongweiguang.ja.ai.stream.EventSubscriber;
import io.github.kongweiguang.ja.ai.stream.SequencedEvent;
import io.github.kongweiguang.ja.ai.http.OkHttpTransport;
import io.github.kongweiguang.ja.ai.support.ProviderTestSupport.Collector;
import io.github.kongweiguang.ja.ai.support.StreamingSseServer;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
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
                request(completions(server)), io.github.kongweiguang.ja.ai.stream.CancellationToken.none());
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
        assertEquals("system", body.getArray("messages").get(0) instanceof io.github.kongweiguang.ja.ai.json.JsonObject system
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
                request(completions(server)), io.github.kongweiguang.ja.ai.stream.CancellationToken.none());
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
                request(completions(server)), io.github.kongweiguang.ja.ai.stream.CancellationToken.none());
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
                request(completions(server)), io.github.kongweiguang.ja.ai.stream.CancellationToken.none());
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
                request(completions(server)), io.github.kongweiguang.ja.ai.stream.CancellationToken.none());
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
                request(completions(server)), io.github.kongweiguang.ja.ai.stream.CancellationToken.none());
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
                request(completions(server)), io.github.kongweiguang.ja.ai.stream.CancellationToken.none());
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
                request(completions(server)), io.github.kongweiguang.ja.ai.stream.CancellationToken.none());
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
                request(completions(server)), io.github.kongweiguang.ja.ai.stream.CancellationToken.none());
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
                request(completions(server)), io.github.kongweiguang.ja.ai.stream.CancellationToken.none());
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
                request(completions(server)), io.github.kongweiguang.ja.ai.stream.CancellationToken.none());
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
                request(completions(server)), io.github.kongweiguang.ja.ai.stream.CancellationToken.none());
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

    /**
     * P1-05: Verifies empty-string id/name placeholders in subsequent SSE deltas do NOT
     * overwrite a previously assembled non-blank identity.
     */
    @Test
    void ignoresEmptyStringIdentityPlaceholdersInSubsequentDeltas() throws Exception {
        enqueueSse(200, ""
                + sse("{\"choices\":[{\"delta\":{\"tool_calls\":["
                        + "{\"index\":0,\"id\":\"call-real\",\"function\":{\"name\":\"weather\","
                        + "\"arguments\":\"{\\\"ci\"}}]}}]}")
                // Subsequent delta carries empty "" placeholders for id and name.
                + sse("{\"choices\":[{\"delta\":{\"tool_calls\":["
                        + "{\"index\":0,\"id\":\"\",\"function\":{\"name\":\"\","
                        + "\"arguments\":\"ty\\\":\\\"Paris\\\"}\"}}]}}]}")
                + sse("{\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}")
                + "data: [DONE]\n\n");
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request(completions(server)), io.github.kongweiguang.ja.ai.stream.CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        AssistantMessage message = stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        collector.awaitTerminal();

        assertEquals(1, message.toolCalls().size());
        ToolCall call = message.toolCalls().get(0);
        assertEquals("call-real", call.id());
        assertEquals("weather", call.name());
        assertEquals("Paris", call.arguments().getString("city"));
        assertFalse(call.hasArgumentsError());
        collector.close();
    }

    /**
     * P1-05: Verifies null id/name fields in subsequent SSE deltas do NOT overwrite a
     * previously assembled non-blank identity.
     */
    @Test
    void ignoresNullIdentityFieldsInSubsequentDeltas() throws Exception {
        enqueueSse(200, ""
                + sse("{\"choices\":[{\"delta\":{\"tool_calls\":["
                        + "{\"index\":0,\"id\":\"call-real\",\"function\":{\"name\":\"weather\","
                        + "\"arguments\":\"{\\\"ci\"}}]}}]}")
                // Subsequent delta carries explicit null for id and name.
                + sse("{\"choices\":[{\"delta\":{\"tool_calls\":["
                        + "{\"index\":0,\"id\":null,\"function\":{\"name\":null,"
                        + "\"arguments\":\"ty\\\":\\\"Paris\\\"}\"}}]}}]}")
                + sse("{\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}")
                + "data: [DONE]\n\n");
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request(completions(server)), io.github.kongweiguang.ja.ai.stream.CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        AssistantMessage message = stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        collector.awaitTerminal();

        assertEquals(1, message.toolCalls().size());
        ToolCall call = message.toolCalls().get(0);
        assertEquals("call-real", call.id());
        assertEquals("weather", call.name());
        assertEquals("Paris", call.arguments().getString("city"));
        collector.close();
    }

    /**
     * P1-05: Verifies whitespace-only id/name placeholders in subsequent deltas are ignored.
     */
    @Test
    void ignoresWhitespaceOnlyIdentityPlaceholdersInSubsequentDeltas() throws Exception {
        enqueueSse(200, ""
                + sse("{\"choices\":[{\"delta\":{\"tool_calls\":["
                        + "{\"index\":0,\"id\":\"call-real\",\"function\":{\"name\":\"weather\","
                        + "\"arguments\":\"{\\\"ci\"}}]}}]}")
                + sse("{\"choices\":[{\"delta\":{\"tool_calls\":["
                        + "{\"index\":0,\"id\":\"   \",\"function\":{\"name\":\"  \","
                        + "\"arguments\":\"ty\\\":\\\"Paris\\\"}\"}}]}}]}")
                + sse("{\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}")
                + "data: [DONE]\n\n");
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request(completions(server)), io.github.kongweiguang.ja.ai.stream.CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        AssistantMessage message = stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        collector.awaitTerminal();

        assertEquals(1, message.toolCalls().size());
        ToolCall call = message.toolCalls().get(0);
        assertEquals("call-real", call.id());
        assertEquals("weather", call.name());
        collector.close();
    }

    /**
     * P1-05: Verifies a conflicting non-blank id for the same tool-call index is rejected
     * as a protocol error.
     */
    @Test
    void rejectsConflictingNonBlankToolCallIdAsProtocolError() throws Exception {
        enqueueSse(200, ""
                + sse("{\"choices\":[{\"delta\":{\"tool_calls\":["
                        + "{\"index\":0,\"id\":\"call-a\",\"function\":{\"name\":\"weather\","
                        + "\"arguments\":\"{}\"}}]}}]}")
                + sse("{\"choices\":[{\"delta\":{\"tool_calls\":["
                        + "{\"index\":0,\"id\":\"call-b\",\"function\":{\"arguments\":\"{\"}}]}}]}"));
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request(completions(server)), io.github.kongweiguang.ja.ai.stream.CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        collector.awaitTerminal();

        JaException error = (JaException) failure.getCause();
        assertEquals(JaErrorCode.PROTOCOL_ERROR, error.errorCode());
        assertTrue(error.getMessage().contains("Conflicting OpenAI tool call id"));
        collector.close();
    }

    /**
     * P1-05: Verifies a conflicting non-blank name for the same tool-call index is rejected
     * as a protocol error.
     */
    @Test
    void rejectsConflictingNonBlankToolCallNameAsProtocolError() throws Exception {
        enqueueSse(200, ""
                + sse("{\"choices\":[{\"delta\":{\"tool_calls\":["
                        + "{\"index\":0,\"id\":\"call-a\",\"function\":{\"name\":\"weather\","
                        + "\"arguments\":\"{}\"}}]}}]}")
                + sse("{\"choices\":[{\"delta\":{\"tool_calls\":["
                        + "{\"index\":0,\"function\":{\"name\":\"time\",\"arguments\":\"{\"}}]}}]}"));
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request(completions(server)), io.github.kongweiguang.ja.ai.stream.CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        collector.awaitTerminal();

        JaException error = (JaException) failure.getCause();
        assertEquals(JaErrorCode.PROTOCOL_ERROR, error.errorCode());
        assertTrue(error.getMessage().contains("Conflicting OpenAI tool call name"));
        collector.close();
    }

    /**
     * P1-05: Verifies a tool call that never receives a non-blank id is rejected at
     * finalization as a protocol error.
     */
    @Test
    void rejectsFinalizedToolCallWithBlankIdAsProtocolError() throws Exception {
        enqueueSse(200, ""
                + sse("{\"choices\":[{\"delta\":{\"tool_calls\":["
                        + "{\"index\":0,\"id\":\"\",\"function\":{\"name\":\"weather\","
                        + "\"arguments\":\"{}\"}}]}}]}")
                + sse("{\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}")
                + "data: [DONE]\n\n");
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request(completions(server)), io.github.kongweiguang.ja.ai.stream.CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        collector.awaitTerminal();

        JaException error = (JaException) failure.getCause();
        assertEquals(JaErrorCode.PROTOCOL_ERROR, error.errorCode());
        assertTrue(error.getMessage().contains("without a non-blank id"));
        collector.close();
    }

    /**
     * P1-05: Verifies a tool call that never receives a non-blank name is rejected at
     * finalization as a protocol error.
     */
    @Test
    void rejectsFinalizedToolCallWithBlankNameAsProtocolError() throws Exception {
        enqueueSse(200, ""
                + sse("{\"choices\":[{\"delta\":{\"tool_calls\":["
                        + "{\"index\":0,\"id\":\"call-1\",\"function\":{\"name\":\"\","
                        + "\"arguments\":\"{}\"}}]}}]}")
                + sse("{\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}")
                + "data: [DONE]\n\n");
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request(completions(server)), io.github.kongweiguang.ja.ai.stream.CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        collector.awaitTerminal();

        JaException error = (JaException) failure.getCause();
        assertEquals(JaErrorCode.PROTOCOL_ERROR, error.errorCode());
        assertTrue(error.getMessage().contains("without a non-blank name"));
        collector.close();
    }

    /**
     * P1-05: Verifies fragmented identity (id and name arriving in separate deltas) assembles
     * correctly when later fragments carry only arguments.
     */
    @Test
    void assemblesFragmentedIdentityAcrossDeltas() throws Exception {
        enqueueSse(200, ""
                // First delta: only id, no function.
                + sse("{\"choices\":[{\"delta\":{\"tool_calls\":["
                        + "{\"index\":0,\"id\":\"call-frag\"}]}}]}")
                // Second delta: function with name and first argument fragment.
                + sse("{\"choices\":[{\"delta\":{\"tool_calls\":["
                        + "{\"index\":0,\"function\":{\"name\":\"weather\","
                        + "\"arguments\":\"{\\\"ci\"}}]}}]}")
                // Third delta: only argument fragment, no id/name.
                + sse("{\"choices\":[{\"delta\":{\"tool_calls\":["
                        + "{\"index\":0,\"function\":{\"arguments\":\"ty\\\":\\\"Paris\\\"}\"}}]}}]}")
                + sse("{\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}")
                + "data: [DONE]\n\n");
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request(completions(server)), io.github.kongweiguang.ja.ai.stream.CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        AssistantMessage message = stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        collector.awaitTerminal();

        assertEquals(1, message.toolCalls().size());
        ToolCall call = message.toolCalls().get(0);
        assertEquals("call-frag", call.id());
        assertEquals("weather", call.name());
        assertEquals("Paris", call.arguments().getString("city"));
        assertFalse(call.hasArgumentsError());
        collector.close();
    }

    /** Enqueues one successful SSE response. */
    private void enqueueSse(int status, String body) {
        server.enqueue(new MockResponse()
                .setResponseCode(status)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(body));
    }

    /**
     * P1-05C: a stream interrupted after an initial blank-identity delta must NEVER leak
     * __ja-pending-tool-call-id__ or __ja-pending-tool-call-name__ in partial/error snapshots.
     */
    @Test
    void interruptedBlankIdentityStreamNeverLeaksPendingPlaceholders() throws Exception {
        // Stream starts a tool call with blank id and name, then the connection drops.
        enqueueSse(200, ""
                + sse("{\"choices\":[{\"delta\":{\"tool_calls\":["
                        + "{\"index\":0,\"id\":\"\",\"function\":{\"name\":\"\","
                        + "\"arguments\":\"{\\\"ci\"}}]}}]}"));
        // No [DONE] marker — the stream is interrupted.
        server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody("")
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY));

        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request(completions(server)), io.github.kongweiguang.ja.ai.stream.CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        assertThrows(ExecutionException.class,
                () -> stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        collector.awaitTerminal();

        // Verify NO event payload and NO terminal snapshot contains the placeholder strings.
        for (AssistantMessageEvent payload : collector.payloads()) {
            String rendered = payload.toString();
            assertFalse(rendered.contains("__ja-pending-tool-call-id__"),
                    "Placeholder id leaked in event: " + rendered);
            assertFalse(rendered.contains("__ja-pending-tool-call-name__"),
                    "Placeholder name leaked in event: " + rendered);
        }
        collector.close();
    }

    /**
     * P1-05C: when identity is resolved in a later delta, the accumulator is updated so a
     * subsequent failure preserves the REAL identity, not the placeholder.
     */
    @Test
    void resolvedIdentitySurvivesSubsequentStreamFailure() throws Exception {
        // First delta: blank identity (placeholder used internally).
        // Second delta: real identity arrives.
        // Then the stream fails before [DONE].
        enqueueSse(200, ""
                + sse("{\"choices\":[{\"delta\":{\"tool_calls\":["
                        + "{\"index\":0,\"id\":\"\",\"function\":{\"name\":\"\","
                        + "\"arguments\":\"{\\\"ci\"}}]}}]}")
                + sse("{\"choices\":[{\"delta\":{\"tool_calls\":["
                        + "{\"index\":0,\"id\":\"call-real\",\"function\":{\"name\":\"weather\"}}]}}]}"));
        server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody("")
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY));

        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request(completions(server)), io.github.kongweiguang.ja.ai.stream.CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        assertThrows(ExecutionException.class,
                () -> stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        collector.awaitTerminal();

        // The error snapshot must preserve the REAL identity, not placeholders.
        for (AssistantMessageEvent payload : collector.payloads()) {
            String rendered = payload.toString();
            assertFalse(rendered.contains("__ja-pending-tool-call-id__"),
                    "Placeholder id leaked in event: " + rendered);
            assertFalse(rendered.contains("__ja-pending-tool-call-name__"),
                    "Placeholder name leaked in event: " + rendered);
        }

        // Find the terminal error event and verify the snapshot preserves the real identity.
        AssistantMessageEvent.Error terminal = collector.payloads().stream()
                .filter(AssistantMessageEvent.Error.class::isInstance)
                .map(AssistantMessageEvent.Error.class::cast)
                .findFirst()
                .orElseThrow(() -> new AssertionError("Expected a terminal Error event"));
        AssistantMessage snapshot = terminal.errorMessage();
        assertNotNull(snapshot, "Error snapshot must not be null");

        // JA-HOLISTIC-R3 #3: assert EXACTLY 1 tool call — never let an empty list pass vacuously.
        List<ToolCall> toolCalls = snapshot.toolCalls();
        assertEquals(1, toolCalls.size(),
                "Error snapshot must contain EXACTLY 1 tool call (the resolved-identity call)");
        ToolCall call = toolCalls.get(0);
        assertEquals("call-real", call.id(), "Resolved id must survive stream failure");
        assertEquals("weather", call.name(), "Resolved name must survive stream failure");
        assertTrue(call.hasArgumentsError(),
                "Interrupted call with incomplete arguments must be marked INVALID");
        assertNotNull(call.argumentsError(),
                "Interrupted call must carry a non-null argumentsError diagnostic");
        collector.close();
    }

    /**
     * JA-HOLISTIC-R3 #3 regression: multi-tool interrupted stream where Tool 0 has NO identity
     * (both blank) and Tool 1 has a valid identity with incomplete arguments. The old code called
     * {@code content.remove(index)} inside {@code invalidateToolCall}, shifting Tool 1 from
     * index 1 to index 0 — so the provider's invalidation loop at index 1 threw out-of-bounds
     * (swallowed by AbstractStreamingProvider), leaving Tool 1 looking VALID in the error snapshot.
     *
     * <p>The fix keeps content indices 100% stable: invalidation replaces slots in-place and
     * {@code snapshot()} filters pending-sentinel entries. This test proves Tool 0's invalidation
     * does NOT shift or break Tool 1's invalidation.
     */
    @Test
    void multiToolInterruptedStreamKeepsStableContentSlots() throws Exception {
        // Tool 0: blank id AND blank name (unresolved identity — pending sentinel internally).
        // Tool 1: authentic id="call-second", name="refund", truncated arguments "{\"order\":".
        // Then the stream fails before [DONE].
        enqueueSse(200, ""
                + sse("{\"choices\":[{\"delta\":{\"tool_calls\":["
                        + "{\"index\":0,\"id\":\"\",\"function\":{\"name\":\"\","
                        + "\"arguments\":\"{\\\"ci\"}},"
                        + "{\"index\":1,\"id\":\"call-second\",\"function\":{\"name\":\"refund\","
                        + "\"arguments\":\"{\\\"order\\\":\"}}]}}]}"));
        server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody("")
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY));

        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request(completions(server)), io.github.kongweiguang.ja.ai.stream.CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        assertThrows(ExecutionException.class,
                () -> stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        collector.awaitTerminal();

        // No placeholder sentinel may leak into any event payload.
        for (AssistantMessageEvent payload : collector.payloads()) {
            String rendered = payload.toString();
            assertFalse(rendered.contains("__ja-pending-tool-call-id__"),
                    "Placeholder id leaked in event: " + rendered);
            assertFalse(rendered.contains("__ja-pending-tool-call-name__"),
                    "Placeholder name leaked in event: " + rendered);
        }

        AssistantMessageEvent.Error terminal = collector.payloads().stream()
                .filter(AssistantMessageEvent.Error.class::isInstance)
                .map(AssistantMessageEvent.Error.class::cast)
                .findFirst()
                .orElseThrow(() -> new AssertionError("Expected a terminal Error event"));
        AssistantMessage snapshot = terminal.errorMessage();
        assertNotNull(snapshot, "Error snapshot must not be null");

        List<ToolCall> toolCalls = snapshot.toolCalls();

        // Tool 0 (blank id+name) must NOT appear — no pending sentinel leaked into the snapshot.
        assertTrue(toolCalls.stream().noneMatch(c ->
                        "__ja-pending-tool-call-id__".equals(c.id())
                                || "__ja-pending-tool-call-name__".equals(c.name())),
                "Pending sentinel Tool 0 must be filtered from the error snapshot");

        // Tool 1 MUST appear with its authentic identity, marked INVALID.
        // This proves Tool 0's invalidation did NOT shift Tool 1's content index.
        assertEquals(1, toolCalls.size(),
                "Error snapshot must contain EXACTLY 1 tool call (Tool 1 only; Tool 0 filtered)");
        ToolCall second = toolCalls.get(0);
        assertEquals("call-second", second.id(),
                "Tool 1 id must survive — index shifting must not corrupt it");
        assertEquals("refund", second.name(),
                "Tool 1 name must survive — index shifting must not corrupt it");
        assertTrue(second.hasArgumentsError(),
                "Tool 1 with truncated arguments must be marked INVALID");
        assertNotNull(second.argumentsError(),
                "Tool 1 must carry a non-null argumentsError diagnostic");
        collector.close();
    }

    /** Verifies SSE error payloads reporting context overflow emit non-retryable C0212. */
    @Test
    void classifiesSseContextOverflowError() throws Exception {
        enqueueSse(200, sse("{\"error\":{\"code\":\"context_length_exceeded\","
                + "\"type\":\"invalid_request_error\","
                + "\"message\":\"This model's maximum context length is 128000 tokens.\"}}"));
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request(completions(server)),
                io.github.kongweiguang.ja.ai.stream.CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        collector.awaitTerminal();

        JaException error = assertInstanceOf(JaException.class, failure.getCause());
        assertEquals(JaErrorCode.CONTEXT_LENGTH_EXCEEDED, error.errorCode());
        assertEquals("C0212", error.code());
        assertFalse(error.retryable());
        collector.close();
    }

    /** Verifies numeric error codes in OpenAI-compatible SSE payloads do not mask overflow errors. */
    @Test
    void classifiesSseOverflowWithNumericErrorCode() throws Exception {
        enqueueSse(200, sse("{\"error\":{\"code\":400,"
                + "\"message\":\"This model's maximum context length is 65536 tokens.\"}}"));
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request(completions(server)),
                io.github.kongweiguang.ja.ai.stream.CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        collector.awaitTerminal();

        JaException error = assertInstanceOf(JaException.class, failure.getCause());
        assertEquals(JaErrorCode.CONTEXT_LENGTH_EXCEEDED, error.errorCode());
        assertFalse(error.retryable());
        collector.close();
    }

    /** Verifies extended prompt cache fields, separated dynamic context, and cache token usage. */
    @Test
    void encodesExtendedPromptCachePolicyAndSeparatesDynamicContext() throws Exception {
        enqueueSse(200, ""
                + sse("{\"id\":\"chatcmpl-cache\",\"choices\":[{\"delta\":{\"content\":\"Cached\"}}]}")
                + sse("{\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}],\"usage\":{"
                        + "\"prompt_tokens\":20,\"completion_tokens\":4,\"total_tokens\":24,"
                        + "\"prompt_tokens_details\":{\"cached_tokens\":12,\"cache_write_tokens\":5}}}")
                + "data: [DONE]\n\n");
        CompletionRequest req = CompletionRequest.builder()
                .model(completions(server))
                .systemPrompt("Stable instructions")
                .dynamicContextPrompt("Current time: 12:00")
                .addMessage(UserMessage.text("Hello"))
                .cachePolicy(PromptCachePolicy.extended("tenant-a:session-1", "24h"))
                .build();
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                req, CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        AssistantMessage message = stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        collector.awaitTerminal();

        assertEquals(12, message.usage().cacheReadTokens());
        assertEquals(5, message.usage().cacheWriteTokens());
        RecordedRequest recorded = takeRequest(server);
        JsonObject body = CODEC.parseObject(recorded.getBody().readUtf8());
        assertEquals("tenant-a:session-1", body.getString("prompt_cache_key"));
        assertEquals("24h", body.getString("prompt_cache_retention"));
        var messages = body.getArray("messages");
        assertEquals(3, messages.size());
        JsonObject stable = assertInstanceOf(JsonObject.class, messages.get(0));
        JsonObject user = assertInstanceOf(JsonObject.class, messages.get(1));
        JsonObject dynamic = assertInstanceOf(JsonObject.class, messages.get(2));
        assertEquals("system", stable.getString("role"));
        assertEquals("Stable instructions", stable.getString("content"));
        assertEquals("user", user.getString("role"));
        assertEquals("Hello", user.getString("content"));
        assertEquals("system", dynamic.getString("role"));
        assertEquals("Current time: 12:00", dynamic.getString("content"));
        collector.close();
    }

    /** Verifies auto prompt cache policy emits prompt_cache_key without retention. */
    @Test
    void encodesAutoPromptCachePolicyWithoutRetention() throws Exception {
        enqueueSse(200, ""
                + sse("{\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}")
                + sse("{\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}")
                + "data: [DONE]\n\n");
        CompletionRequest req = CompletionRequest.builder()
                .model(completions(server))
                .systemPrompt("Stable instructions")
                .addMessage(UserMessage.text("Hello"))
                .cachePolicy(PromptCachePolicy.auto("tenant-a:auto"))
                .build();
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                req, CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        collector.awaitTerminal();

        JsonObject body = CODEC.parseObject(takeRequest(server).getBody().readUtf8());
        assertEquals("tenant-a:auto", body.getString("prompt_cache_key"));
        assertFalse(body.containsKey("prompt_cache_retention"));
        collector.close();
    }

    /** Verifies cache fields and blank dynamic context are omitted when cache policy is off. */
    @Test
    void omitsPromptCacheFieldsWhenOffAndIgnoresBlankDynamicContext() throws Exception {
        enqueueSse(200, ""
                + sse("{\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}")
                + sse("{\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}")
                + "data: [DONE]\n\n");
        CompletionRequest req = CompletionRequest.builder()
                .model(completions(server))
                .systemPrompt("Stable instructions")
                .dynamicContextPrompt("   ")
                .addMessage(UserMessage.text("Hello"))
                .cachePolicy(PromptCachePolicy.off())
                .build();
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                req, CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        collector.awaitTerminal();

        JsonObject body = CODEC.parseObject(takeRequest(server).getBody().readUtf8());
        assertFalse(body.containsKey("prompt_cache_key"));
        assertFalse(body.containsKey("prompt_cache_retention"));
        assertEquals(2, body.getArray("messages").size());
        collector.close();
    }

    /** Verifies dynamic context follows history and respects developer-role compatibility. */
    @Test
    void preservesStablePrefixAcrossTurnsWithDeveloperRole() throws Exception {
        enqueueSse(200, ""
                + sse("{\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}")
                + sse("{\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}")
                + "data: [DONE]\n\n");
        CompatibilityProfile developerProfile = CompatibilityProfile.builder()
                .useDeveloperRole(true)
                .supportsStreamUsage(true)
                .build();
        ModelRef model = new ModelRef(
                "test",
                "test-model",
                ModelApi.OPENAI_COMPLETIONS,
                URI.create(server.url("/v1/chat/completions").toString()),
                "test-key",
                developerProfile);
        AssistantMessage priorReply = new AssistantMessage(
                List.of(TextContent.of("Reply")),
                ModelApi.OPENAI_COMPLETIONS,
                "test",
                "test-model",
                "resp-prev",
                Usage.ZERO,
                StopReason.STOP,
                null,
                Instant.EPOCH,
                Duration.ZERO);
        CompletionRequest req = CompletionRequest.builder()
                .model(model)
                .systemPrompt("Stable instructions")
                .dynamicContextPrompt("Turn 2 context")
                .addMessage(UserMessage.text("First"))
                .addMessage(priorReply)
                .addMessage(UserMessage.text("Second"))
                .cachePolicy(PromptCachePolicy.auto("tenant-a:multi"))
                .build();
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                req, CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        collector.awaitTerminal();

        JsonObject body = CODEC.parseObject(takeRequest(server).getBody().readUtf8());
        var messages = body.getArray("messages");
        assertEquals(5, messages.size());
        assertEquals("developer", assertInstanceOf(JsonObject.class, messages.get(0)).getString("role"));
        assertEquals("Stable instructions", assertInstanceOf(JsonObject.class, messages.get(0)).getString("content"));
        assertEquals("user", assertInstanceOf(JsonObject.class, messages.get(1)).getString("role"));
        assertEquals("assistant", assertInstanceOf(JsonObject.class, messages.get(2)).getString("role"));
        assertEquals("user", assertInstanceOf(JsonObject.class, messages.get(3)).getString("role"));
        assertEquals("developer", assertInstanceOf(JsonObject.class, messages.get(4)).getString("role"));
        assertEquals("Turn 2 context", assertInstanceOf(JsonObject.class, messages.get(4)).getString("content"));
        collector.close();
    }

    /** Verifies explicit extraBodyParams can still override prompt_cache_retention. */
    @Test
    void allowsExtraBodyToOverridePromptCacheRetention() throws Exception {
        enqueueSse(200, ""
                + sse("{\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}")
                + sse("{\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}")
                + "data: [DONE]\n\n");
        CompatibilityProfile overrideProfile = CompatibilityProfile.builder()
                .supportsStreamUsage(true)
                .extraBodyParam("prompt_cache_retention", "in_memory")
                .build();
        ModelRef model = new ModelRef(
                "test",
                "test-model",
                ModelApi.OPENAI_COMPLETIONS,
                URI.create(server.url("/v1/chat/completions").toString()),
                "test-key",
                overrideProfile);
        CompletionRequest req = CompletionRequest.builder()
                .model(model)
                .addMessage(UserMessage.text("Hello"))
                .cachePolicy(PromptCachePolicy.extended("tenant-a:override", "24h"))
                .build();
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                req, CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        collector.awaitTerminal();

        JsonObject body = CODEC.parseObject(takeRequest(server).getBody().readUtf8());
        assertEquals("tenant-a:override", body.getString("prompt_cache_key"));
        assertEquals("in_memory", body.getString("prompt_cache_retention"));
        assertEquals(true, body.getObject("stream_options").getBoolean("include_usage"));
        collector.close();
    }

    /** Verifies Chat Completions omits stream_options when supportsStreamUsage is false. */
    @Test
    void omitsStreamOptionsWhenSupportsStreamUsageIsDisabled() throws Exception {
        enqueueSse(200, ""
                + sse("{\"choices\":[{\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}")
                + "data: [DONE]\n\n");
        ModelRef model = completions(server).withCompatibility(CompatibilityProfile.conservative());
        assertFalse(model.compatibility().supportsStreamUsage());
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request(model), CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        collector.awaitTerminal();

        JsonObject body = CODEC.parseObject(takeRequest(server).getBody().readUtf8());
        assertFalse(body.containsKey("stream_options"));
        collector.close();
    }
}
