/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.infrastructure.provider;

import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.CODEC;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.CREDENTIALS;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.anthropic;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.request;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.sse;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.takeRequest;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.ModelApi;
import io.github.kongweiguang.ja.ai.domain.model.PromptCachePolicy;
import io.github.kongweiguang.ja.ai.domain.model.StopReason;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.ThinkingContent;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.ai.domain.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.ai.domain.spi.RetryPolicy;
import io.github.kongweiguang.ja.ai.domain.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationTokenSource;
import io.github.kongweiguang.ja.ai.domain.stream.EventStream;
import io.github.kongweiguang.ja.ai.domain.stream.EventSubscriber;
import io.github.kongweiguang.ja.ai.domain.stream.SequencedEvent;
import io.github.kongweiguang.ja.ai.infrastructure.http.OkHttpTransport;
import io.github.kongweiguang.ja.ai.support.ProviderTestSupport.Collector;
import io.github.kongweiguang.ja.ai.support.StreamingSseServer;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Real HTTP/SSE tests for Anthropic headers, mixed blocks, usage, stop reasons, and errors.
 *
 * @author kongweiguang
 */
class AnthropicMessagesProviderTest {
    private MockWebServer server;
    private OkHttpTransport transport;
    private AnthropicMessagesProvider provider;

    /** Starts an isolated local Anthropic endpoint. */
    @BeforeEach
    void setUp() throws Exception {
        server = new MockWebServer();
        server.start();
        transport = new OkHttpTransport();
        provider = new AnthropicMessagesProvider(transport, CODEC, CREDENTIALS, RetryPolicy.none());
    }

    /** Releases local client and server resources. */
    @AfterEach
    void tearDown() throws Exception {
        transport.close();
        server.shutdown();
    }

    /** Verifies signed thinking, text and tool blocks, cumulative usage, and request headers. */
    @Test
    void streamsMixedBlocksAndCumulativeUsage() throws Exception {
        enqueueSse(""
                + sse("{\"type\":\"message_start\",\"message\":{\"id\":\"msg-1\",\"usage\":{"
                        + "\"input_tokens\":10,\"cache_read_input_tokens\":2,"
                        + "\"cache_creation_input_tokens\":3}}}")
                + sse("{\"type\":\"content_block_start\",\"index\":0,"
                        + "\"content_block\":{\"type\":\"thinking\",\"thinking\":\"\"}}")
                + sse("{\"type\":\"content_block_delta\",\"index\":0,"
                        + "\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"Think\"}}")
                + sse("{\"type\":\"content_block_delta\",\"index\":0,"
                        + "\"delta\":{\"type\":\"signature_delta\",\"signature\":\"sig-1\"}}")
                + sse("{\"type\":\"content_block_stop\",\"index\":0}")
                + sse("{\"type\":\"content_block_start\",\"index\":1,"
                        + "\"content_block\":{\"type\":\"text\",\"text\":\"\"}}")
                + sse("{\"type\":\"content_block_delta\",\"index\":1,"
                        + "\"delta\":{\"type\":\"text_delta\",\"text\":\"Hello\"}}")
                + sse("{\"type\":\"content_block_stop\",\"index\":1}")
                + sse("{\"type\":\"content_block_start\",\"index\":2,"
                        + "\"content_block\":{\"type\":\"tool_use\",\"id\":\"call-1\",\"name\":\"weather\"}}")
                + sse("{\"type\":\"content_block_delta\",\"index\":2,"
                        + "\"delta\":{\"type\":\"input_json_delta\","
                        + "\"partial_json\":\"{\\\"city\\\":\\\"Paris\\\"}\"}}")
                + sse("{\"type\":\"content_block_stop\",\"index\":2}")
                + sse("{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\"},"
                        + "\"usage\":{\"output_tokens\":5}}")
                + sse("{\"type\":\"message_stop\"}"));
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request(anthropic(server)), CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        AssistantMessage message = stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        collector.awaitTerminal();

        assertEquals("msg-1", message.responseId());
        assertEquals("Think", message.thinking());
        assertEquals("Hello", message.text());
        ThinkingContent thinking = (ThinkingContent) message.content().get(0);
        assertEquals("sig-1", thinking.thinkingSignature());
        ToolCall call = message.toolCalls().get(0);
        assertEquals("Paris", call.arguments().getString("city"));
        assertEquals(StopReason.TOOL_USE, message.stopReason());
        assertEquals(10, message.usage().inputTokens());
        assertEquals(5, message.usage().outputTokens());
        assertEquals(2, message.usage().cacheReadTokens());
        assertEquals(3, message.usage().cacheWriteTokens());
        assertEquals(15, message.usage().totalTokens());

        RecordedRequest recorded = takeRequest(server);
        assertEquals("test-key", recorded.getHeader("x-api-key"));
        assertEquals("2023-06-01", recorded.getHeader("anthropic-version"));
        assertEquals("/v1/messages", recorded.getPath());
        var body = CODEC.parseObject(recorded.getBody().readUtf8());
        assertEquals("Be concise", body.getString("system"));
        assertEquals("object", body.getArray("tools").get(0) instanceof io.github.kongweiguang.ja.ai.domain.json.JsonObject tool
                ? tool.getObject("input_schema").getString("type")
                : null);
        collector.close();
    }

    /** Verifies every required Anthropic stop_reason mapping through the real SSE parser. */
    @ParameterizedTest
    @CsvSource({
        "end_turn, STOP",
        "stop_sequence, STOP",
        "max_tokens, LENGTH",
        "tool_use, TOOL_USE"
    })
    void mapsStopReasons(String upstream, StopReason expected) throws Exception {
        enqueueSse(""
                + sse("{\"type\":\"message_start\",\"message\":{\"id\":\"msg-stop\",\"usage\":{}}}")
                + sse("{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"" + upstream + "\"},\"usage\":{}}")
                + sse("{\"type\":\"message_stop\"}"));
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request(anthropic(server)), CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        AssistantMessage message = stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        collector.awaitTerminal();

        assertEquals(expected, message.stopReason());
        collector.close();
    }

    /** Verifies redacted thinking preserves its opaque payload and redaction marker. */
    @Test
    void preservesRedactedThinking() throws Exception {
        enqueueSse(""
                + sse("{\"type\":\"message_start\",\"message\":{\"id\":\"msg-redacted\",\"usage\":{}}}")
                + sse("{\"type\":\"content_block_start\",\"index\":0,"
                        + "\"content_block\":{\"type\":\"redacted_thinking\",\"data\":\"encrypted\"}}")
                + sse("{\"type\":\"content_block_stop\",\"index\":0}")
                + sse("{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{}}")
                + sse("{\"type\":\"message_stop\"}"));
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request(anthropic(server)), CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        AssistantMessage message = stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        collector.awaitTerminal();

        ThinkingContent thinking = (ThinkingContent) message.content().get(0);
        assertTrue(thinking.redacted());
        assertEquals("encrypted", thinking.thinkingSignature());
        collector.close();
    }

    /** Verifies message_stop without any real message_delta.stop_reason is a C0200 protocol failure. */
    @Test
    void missingStopReasonAtMessageStopFailsWithProtocolError() throws Exception {
        enqueueSse(""
                + sse("{\"type\":\"message_start\",\"message\":{\"id\":\"msg-missing-stop\","
                        + "\"usage\":{}}}")
                + sse("{\"type\":\"message_delta\",\"delta\":{},\"usage\":{}}")
                + sse("{\"type\":\"message_stop\"}"));
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request(anthropic(server)), CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        collector.awaitTerminal();

        JaException error = (JaException) failure.getCause();
        assertEquals(JaErrorCode.PROTOCOL_ERROR, error.errorCode());
        assertEquals("C0200", error.code());
        AssistantMessageEvent.Error terminal = (AssistantMessageEvent.Error) collector.payloads()
                .get(collector.payloads().size() - 1);
        assertEquals(StopReason.ERROR, terminal.reason());
        collector.close();
    }

    /** Verifies Anthropic error events become structured failures instead of successful completion. */
    @Test
    void mapsErrorEventToStructuredFailure() throws Exception {
        enqueueSse(sse("{\"type\":\"error\",\"error\":{\"type\":\"invalid_request_error\","
                + "\"message\":\"bad request\"}}"));
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request(anthropic(server)), CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        collector.awaitTerminal();

        assertInstanceOf(JaException.class, failure.getCause());
        assertEquals(JaErrorCode.PROVIDER_ERROR, ((JaException) failure.getCause()).errorCode());
        assertInstanceOf(AssistantMessageEvent.Error.class,
                collector.payloads().get(collector.payloads().size() - 1));
        collector.close();
    }

    /** Verifies Anthropic SSE overflow and request-too-large events emit C0212 and A0413. */
    @Test
    void classifiesContextOverflowAndRequestTooLargeEvents() throws Exception {
        enqueueSse(sse("{\"type\":\"error\",\"error\":{\"type\":\"invalid_request_error\","
                + "\"message\":\"prompt is too long: 210000 tokens > 200000 maximum\"}}"));
        EventStream<AssistantMessageEvent, AssistantMessage> overflowStream = provider.stream(
                request(anthropic(server)), CancellationToken.none());
        Collector overflowCollector = new Collector().attach(overflowStream);
        ExecutionException overflowFailure = assertThrows(ExecutionException.class,
                () -> overflowStream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        overflowCollector.awaitTerminal();
        JaException overflow = assertInstanceOf(JaException.class, overflowFailure.getCause());
        assertEquals(JaErrorCode.CONTEXT_LENGTH_EXCEEDED, overflow.errorCode());
        assertEquals("C0212", overflow.code());
        assertTrue(!overflow.retryable());
        overflowCollector.close();

        enqueueSse(sse("{\"type\":\"error\",\"error\":{\"type\":\"request_too_large\","
                + "\"message\":\"Request exceeds the maximum size\"}}"));
        EventStream<AssistantMessageEvent, AssistantMessage> tooLargeStream = provider.stream(
                request(anthropic(server)), CancellationToken.none());
        Collector tooLargeCollector = new Collector().attach(tooLargeStream);
        ExecutionException tooLargeFailure = assertThrows(ExecutionException.class,
                () -> tooLargeStream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        tooLargeCollector.awaitTerminal();
        JaException tooLarge = assertInstanceOf(JaException.class, tooLargeFailure.getCause());
        assertEquals(JaErrorCode.REQUEST_TOO_LARGE, tooLarge.errorCode());
        assertEquals("A0413", tooLarge.code());
        assertTrue(!tooLarge.retryable());
        tooLargeCollector.close();
    }

    /** Verifies external cancellation interrupts an open Anthropic stream as CANCELLED/ABORTED. */
    @Test
    void cancellationInterruptsOpenSseStream() throws Exception {
        String payload = ""
                + sse("{\"type\":\"message_start\",\"message\":{\"id\":\"msg-open\",\"usage\":{}}}")
                + sse("{\"type\":\"content_block_start\",\"index\":0,"
                        + "\"content_block\":{\"type\":\"text\",\"text\":\"\"}}")
                + sse("{\"type\":\"content_block_delta\",\"index\":0,"
                        + "\"delta\":{\"type\":\"text_delta\",\"text\":\"waiting\"}}");
        try (StreamingSseServer openServer = new StreamingSseServer(payload);
             CancellationTokenSource cancellation = new CancellationTokenSource();
             Collector collector = new Collector()) {
            EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                    request(anthropic(openServer.uri("/v1/messages"))), cancellation);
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

    /** Enqueues one local SSE response. */
    private void enqueueSse(String body) {
        server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(body));
    }

    /**
     * P1-05B: duplicate content_block_start at the same index is rejected with a protocol
     * error BEFORE creating a second assembly or emitting events.
     */
    @Test
    void duplicateContentBlockStartIsRejected() throws Exception {
        enqueueSse(""
                + sse("{\"type\":\"message_start\",\"message\":{\"id\":\"msg-1\"}}")
                + sse("{\"type\":\"content_block_start\",\"index\":0,"
                        + "\"content_block\":{\"type\":\"text\",\"text\":\"\"}}")
                + sse("{\"type\":\"content_block_start\",\"index\":0,"
                        + "\"content_block\":{\"type\":\"text\",\"text\":\"\"}}")
                + sse("{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"}}")
                + sse("{\"type\":\"message_stop\"}"));
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request(anthropic(server)), CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        collector.awaitTerminal();

        JaException error = (JaException) failure.getCause();
        assertEquals(JaErrorCode.PROTOCOL_ERROR, error.errorCode());
        assertTrue(error.getMessage().contains("Duplicate"),
                "Error must mention the duplicate: " + error.getMessage());
        collector.close();
    }

    /**
     * P1-05B: content_block_delta targeting an already-stopped block is rejected with a
     * protocol error.
     */
    @Test
    void contentBlockDeltaAfterStopIsRejected() throws Exception {
        enqueueSse(""
                + sse("{\"type\":\"message_start\",\"message\":{\"id\":\"msg-1\"}}")
                + sse("{\"type\":\"content_block_start\",\"index\":0,"
                        + "\"content_block\":{\"type\":\"text\",\"text\":\"\"}}")
                + sse("{\"type\":\"content_block_delta\",\"index\":0,"
                        + "\"delta\":{\"type\":\"text_delta\",\"text\":\"hello\"}}")
                + sse("{\"type\":\"content_block_stop\",\"index\":0}")
                + sse("{\"type\":\"content_block_delta\",\"index\":0,"
                        + "\"delta\":{\"type\":\"text_delta\",\"text\":\"world\"}}")
                + sse("{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"}}")
                + sse("{\"type\":\"message_stop\"}"));
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request(anthropic(server)), CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        collector.awaitTerminal();

        JaException error = (JaException) failure.getCause();
        assertEquals(JaErrorCode.PROTOCOL_ERROR, error.errorCode());
        assertTrue(error.getMessage().contains("already-stopped"),
                "Error must mention the stopped block: " + error.getMessage());
        collector.close();
    }

    /** Verifies OFF cache policy keeps system as a plain string and emits no cache_control. */
    @Test
    void offCachePolicyUsesPlainSystemStringAndOmitsCacheControl() throws Exception {
        enqueueMinimalCompletion();
        CompletionRequest req = CompletionRequest.builder()
                .model(anthropic(server))
                .systemPrompt("Be concise")
                .addMessage(UserMessage.text("first"))
                .addMessage(assistantMessage(TextContent.of("ok"), StopReason.STOP))
                .addMessage(UserMessage.text("second"))
                .addTool(toolDefinition("alpha"))
                .addTool(toolDefinition("beta"))
                .cachePolicy(PromptCachePolicy.off())
                .build();

        awaitCompletion(req);
        JsonObject body = CODEC.parseObject(takeRequest(server).getBody().readUtf8());

        JsonString system = assertInstanceOf(JsonString.class, body.get("system"));
        assertEquals("Be concise", system.value());
        assertEquals(0, countCacheControl(body));
    }

    /**
     * Verifies EPHEMERAL policy caches only the stable system block, the last tool, and the last
     * non-final tool-result message while staying at three breakpoints total.
     */
    @Test
    void ephemeralCachePolicyEncodesSystemToolAndToolResultBreakpoints() throws Exception {
        enqueueMinimalCompletion();
        CompletionRequest req = CompletionRequest.builder()
                .model(anthropic(server))
                .systemPrompt("Stable instructions")
                .dynamicContextPrompt("Current time: 2026-12-22T06:00:00Z")
                .addMessage(UserMessage.text("Check weather"))
                .addMessage(assistantMessage(
                        ToolCall.of("call-1", "alpha", JsonObject.empty()), StopReason.TOOL_USE))
                .addMessage(ToolResultMessage.text("call-1", "alpha", "Sunny"))
                .addMessage(UserMessage.text("Summarize"))
                .addTool(toolDefinition("alpha"))
                .addTool(toolDefinition("beta"))
                .cachePolicy(PromptCachePolicy.ephemeral("tenant-a"))
                .build();

        awaitCompletion(req);
        JsonObject body = CODEC.parseObject(takeRequest(server).getBody().readUtf8());

        JsonArray system = assertInstanceOf(JsonArray.class, body.get("system"));
        assertEquals(2, system.size());
        JsonObject stableBlock = assertInstanceOf(JsonObject.class, system.get(0));
        assertEquals("text", stableBlock.getString("type"));
        assertEquals("Stable instructions", stableBlock.getString("text"));
        JsonObject systemControl = stableBlock.getObject("cache_control");
        assertEquals("ephemeral", systemControl.getString("type"));
        assertNull(systemControl.get("ttl"));
        JsonObject dynamicBlock = assertInstanceOf(JsonObject.class, system.get(1));
        assertEquals("text", dynamicBlock.getString("type"));
        assertEquals("Current time: 2026-12-22T06:00:00Z", dynamicBlock.getString("text"));
        assertFalse(dynamicBlock.containsKey("cache_control"));

        JsonArray tools = body.getArray("tools");
        assertEquals(2, tools.size());
        assertFalse(assertInstanceOf(JsonObject.class, tools.get(0)).containsKey("cache_control"));
        JsonObject lastToolControl = assertInstanceOf(JsonObject.class, tools.get(1))
                .getObject("cache_control");
        assertEquals("ephemeral", lastToolControl.getString("type"));
        assertNull(lastToolControl.get("ttl"));

        JsonArray messages = body.getArray("messages");
        assertEquals(4, messages.size());
        assertInstanceOf(JsonString.class,
                assertInstanceOf(JsonObject.class, messages.get(0)).get("content"));
        assertFalse(containsCacheControl(messages.get(1)));
        JsonArray toolResultContent = assertInstanceOf(JsonObject.class, messages.get(2))
                .getArray("content");
        JsonObject toolResultControl = assertInstanceOf(JsonObject.class, toolResultContent.get(0))
                .getObject("cache_control");
        assertEquals("ephemeral", toolResultControl.getString("type"));
        assertEquals("Summarize", assertInstanceOf(JsonString.class,
                assertInstanceOf(JsonObject.class, messages.get(3)).get("content")).value());
        assertEquals(3, countCacheControl(body));
    }

    /**
     * Verifies EXTENDED policy with 1h retention attaches ttl=1h and promotes a plain-string
     * non-final user message into a cached content block.
     */
    @Test
    void extendedCachePolicyWithOneHourRetentionSetsTtlAndPromotesUserMessage() throws Exception {
        enqueueMinimalCompletion();
        CompletionRequest req = CompletionRequest.builder()
                .model(anthropic(server))
                .systemPrompt("Stable instructions")
                .dynamicContextPrompt("Dynamic context")
                .addMessage(UserMessage.text("Earlier question"))
                .addMessage(assistantMessage(TextContent.of("Earlier answer"), StopReason.STOP))
                .addMessage(UserMessage.text("Follow up"))
                .addTool(toolDefinition("alpha"))
                .cachePolicy(PromptCachePolicy.extended("tenant-b", "1h"))
                .build();

        awaitCompletion(req);
        JsonObject body = CODEC.parseObject(takeRequest(server).getBody().readUtf8());

        JsonObject stableBlock = assertInstanceOf(JsonObject.class,
                body.getArray("system").get(0));
        assertEquals("ephemeral", stableBlock.getObject("cache_control").getString("type"));
        assertEquals("1h", stableBlock.getObject("cache_control").getString("ttl"));
        assertFalse(assertInstanceOf(JsonObject.class, body.getArray("system").get(1))
                .containsKey("cache_control"));

        JsonObject toolControl = assertInstanceOf(JsonObject.class, body.getArray("tools").get(0))
                .getObject("cache_control");
        assertEquals("ephemeral", toolControl.getString("type"));
        assertEquals("1h", toolControl.getString("ttl"));

        JsonArray messages = body.getArray("messages");
        JsonArray firstUserContent = assertInstanceOf(JsonObject.class, messages.get(0))
                .getArray("content");
        assertEquals(1, firstUserContent.size());
        JsonObject firstUserBlock = assertInstanceOf(JsonObject.class, firstUserContent.get(0));
        assertEquals("text", firstUserBlock.getString("type"));
        assertEquals("Earlier question", firstUserBlock.getString("text"));
        assertEquals("ephemeral", firstUserBlock.getObject("cache_control").getString("type"));
        assertEquals("1h", firstUserBlock.getObject("cache_control").getString("ttl"));
        assertFalse(containsCacheControl(messages.get(1)));
        assertEquals("Follow up", assertInstanceOf(JsonString.class,
                assertInstanceOf(JsonObject.class, messages.get(2)).get("content")).value());
        assertEquals(3, countCacheControl(body));
    }

    /** Verifies AUTO policy caches system and tools without adding a history breakpoint. */
    @Test
    void autoCachePolicyOmitsHistoryBreakpoint() throws Exception {
        enqueueMinimalCompletion();
        CompletionRequest req = CompletionRequest.builder()
                .model(anthropic(server))
                .systemPrompt("Stable instructions")
                .addMessage(UserMessage.text("First"))
                .addMessage(assistantMessage(TextContent.of("Answer"), StopReason.STOP))
                .addMessage(UserMessage.text("Second"))
                .addTool(toolDefinition("alpha"))
                .cachePolicy(PromptCachePolicy.auto("tenant-c"))
                .build();

        awaitCompletion(req);
        JsonObject body = CODEC.parseObject(takeRequest(server).getBody().readUtf8());

        assertInstanceOf(JsonArray.class, body.get("system"));
        assertTrue(assertInstanceOf(JsonObject.class, body.getArray("tools").get(0))
                .containsKey("cache_control"));
        assertFalse(containsCacheControl(body.get("messages")));
        assertEquals(2, countCacheControl(body));
    }

    /** Verifies Anthropic cache read/write usage remains additive for promptTokensForApi. */
    @Test
    void preservesAnthropicCacheReadAndWriteUsageAccounting() throws Exception {
        enqueueSse(""
                + sse("{\"type\":\"message_start\",\"message\":{\"id\":\"msg-cache\",\"usage\":{"
                        + "\"input_tokens\":120,\"cache_read_input_tokens\":800,"
                        + "\"cache_creation_input_tokens\":400}}}")
                + sse("{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},"
                        + "\"usage\":{\"output_tokens\":55}}")
                + sse("{\"type\":\"message_stop\"}"));

        AssistantMessage message = awaitCompletion(request(anthropic(server)));

        assertEquals(120, message.usage().inputTokens());
        assertEquals(55, message.usage().outputTokens());
        assertEquals(800, message.usage().cacheReadTokens());
        assertEquals(400, message.usage().cacheWriteTokens());
        assertEquals(175, message.usage().totalTokens());
        assertEquals(1_320, message.usage().promptTokensForApi(ModelApi.ANTHROPIC_MESSAGES));
        assertEquals(120, message.usage().promptTokensForApi(ModelApi.OPENAI_RESPONSES));
    }

    /** Enqueues a minimal valid Anthropic SSE completion for request-encoding tests. */
    private void enqueueMinimalCompletion() {
        enqueueSse(""
                + sse("{\"type\":\"message_start\",\"message\":{\"id\":\"msg-req\",\"usage\":{}}}")
                + sse("{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},"
                        + "\"usage\":{}}")
                + sse("{\"type\":\"message_stop\"}"));
    }

    /** Executes one request to terminal completion and awaits callback delivery. */
    private AssistantMessage awaitCompletion(CompletionRequest req) throws Exception {
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                req, CancellationToken.none());
        Collector collector = new Collector().attach(stream);
        try {
            AssistantMessage message = stream.result().toCompletableFuture()
                    .get(5, TimeUnit.SECONDS);
            collector.awaitTerminal();
            return message;
        } finally {
            collector.close();
        }
    }

    /** Builds a minimal tool definition for request-encoding assertions. */
    private static ToolDefinition toolDefinition(String name) {
        return new ToolDefinition(name, name + " tool", JsonObject.builder()
                .put("type", "object")
                .build());
    }

    /** Builds a synthetic assistant message for multi-turn request fixtures. */
    private static AssistantMessage assistantMessage(
            io.github.kongweiguang.ja.ai.domain.model.ContentBlock block, StopReason reason) {
        return new AssistantMessage(
                List.of(block),
                ModelApi.ANTHROPIC_MESSAGES,
                "test",
                "test-model",
                "msg-prev",
                Usage.ZERO,
                reason,
                null,
                Instant.EPOCH,
                Duration.ZERO);
    }

    /** Returns whether any nested JSON object carries a {@code cache_control} field. */
    private static boolean containsCacheControl(JsonValue value) {
        return countCacheControl(value) > 0;
    }

    /** Counts every {@code cache_control} field across a serialized JSON request tree. */
    private static int countCacheControl(JsonValue value) {
        if (value instanceof JsonObject object) {
            int count = object.containsKey("cache_control") ? 1 : 0;
            for (JsonValue nested : object.fields().values()) {
                count += countCacheControl(nested);
            }
            return count;
        }
        if (value instanceof JsonArray array) {
            int count = 0;
            for (JsonValue nested : array.values()) {
                count += countCacheControl(nested);
            }
            return count;
        }
        return 0;
    }
}
