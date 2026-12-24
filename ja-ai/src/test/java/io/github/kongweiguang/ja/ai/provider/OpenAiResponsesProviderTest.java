/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.provider;

import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.CODEC;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.CREDENTIALS;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.request;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.responses;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.sse;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.takeRequest;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * MockWebServer verification for Responses text, reasoning, function calls, usage, and failures.
 *
 * @author kongweiguang
 */
class OpenAiResponsesProviderTest {
    private MockWebServer server;
    private OkHttpTransport transport;
    private OpenAiResponsesProvider provider;

    /** Starts an isolated local Responses endpoint. */
    @BeforeEach
    void setUp() throws Exception {
        server = new MockWebServer();
        server.start();
        transport = new OkHttpTransport();
        provider = new OpenAiResponsesProvider(transport, CODEC, CREDENTIALS, RetryPolicy.none());
    }

    /** Releases local client and server resources. */
    @AfterEach
    void tearDown() throws Exception {
        transport.close();
        server.shutdown();
    }

    /** Verifies output text deltas, response id, usage details, and the real request. */
    @Test
    void streamsTextAndSummarizesUsage() throws Exception {
        enqueueSse(""
                + sse("{\"type\":\"response.created\",\"response\":{\"id\":\"resp-1\"}}")
                + sse("{\"type\":\"response.output_text.delta\",\"item_id\":\"msg-1\",\"delta\":\"Hel\"}")
                + sse("{\"type\":\"response.output_text.delta\",\"item_id\":\"msg-1\",\"delta\":\"lo\"}")
                + sse("{\"type\":\"response.output_text.done\",\"item_id\":\"msg-1\",\"text\":\"Hello\"}")
                + sse("{\"type\":\"response.completed\",\"response\":{\"id\":\"resp-1\","
                        + "\"status\":\"completed\",\"usage\":{\"input_tokens\":4,\"output_tokens\":2,"
                        + "\"total_tokens\":6,\"input_tokens_details\":{\"cached_tokens\":1},"
                        + "\"output_tokens_details\":{\"reasoning_tokens\":0}}}}"));
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request(responses(server)), CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        AssistantMessage message = stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        collector.awaitTerminal();

        assertEquals("Hello", message.text());
        assertEquals("resp-1", message.responseId());
        assertEquals(StopReason.STOP, message.stopReason());
        assertEquals(4, message.usage().inputTokens());
        assertEquals(2, message.usage().outputTokens());
        assertEquals(1, message.usage().cacheReadTokens());
        assertEquals(6, message.usage().totalTokens());
        RecordedRequest recorded = takeRequest(server);
        assertEquals("/v1/responses", recorded.getPath());
        assertEquals("Bearer test-key", recorded.getHeader("Authorization"));
        var body = CODEC.parseObject(recorded.getBody().readUtf8());
        assertEquals(true, body.getBoolean("stream"));
        assertFalse(body.containsKey("stream_options"));
        assertEquals("Be concise", body.getString("instructions"));
        assertTrue(body.getArray("input").size() > 0);
        collector.close();
    }

    /** Verifies Responses omits stream_options even when supportsStreamUsage is explicitly enabled. */
    @Test
    void omitsStreamOptionsEvenWhenSupportsStreamUsageIsEnabled() throws Exception {
        enqueueSse(""
                + sse("{\"type\":\"response.output_text.delta\",\"item_id\":\"msg-1\",\"delta\":\"ok\"}")
                + sse("{\"type\":\"response.completed\",\"response\":{\"id\":\"resp-no-stream-opts\"}}"));
        ModelRef model = responses(server).withCompatibility(CompatibilityProfile.standard());
        assertTrue(model.compatibility().supportsStreamUsage());
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request(model), CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        collector.awaitTerminal();

        JsonObject body = CODEC.parseObject(takeRequest(server).getBody().readUtf8());
        assertFalse(body.containsKey("stream_options"));
        collector.close();
    }

    /** Verifies reasoning summary deltas are normalized to thinking content. */
    @Test
    void streamsReasoningSummaryAsThinking() throws Exception {
        enqueueSse(""
                + sse("{\"type\":\"response.reasoning_summary_text.delta\","
                        + "\"item_id\":\"reason-1\",\"delta\":\"Sum\"}")
                + sse("{\"type\":\"response.reasoning_summary_text.done\",\"item_id\":\"reason-1\"}")
                + sse("{\"type\":\"response.output_text.delta\",\"item_id\":\"msg-1\",\"delta\":\"Answer\"}")
                + sse("{\"type\":\"response.completed\",\"response\":{\"id\":\"resp-2\"}}"));
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request(responses(server)), CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        AssistantMessage message = stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        collector.awaitTerminal();

        assertEquals("Sum", message.thinking());
        assertEquals("Answer", message.text());
        assertTrue(collector.payloads().stream().anyMatch(AssistantMessageEvent.ThinkingDelta.class::isInstance));
        collector.close();
    }

    /** Verifies item-correlated function fragments and authoritative arguments.done parsing. */
    @Test
    void assemblesFunctionCallArgumentsByItemId() throws Exception {
        enqueueSse(""
                + sse("{\"type\":\"response.output_item.added\",\"item\":{\"id\":\"item-1\","
                        + "\"type\":\"function_call\",\"call_id\":\"call-1\",\"name\":\"weather\",\"arguments\":\"\"}}")
                + sse("{\"type\":\"response.function_call_arguments.delta\","
                        + "\"item_id\":\"item-1\",\"delta\":\"{\\\"ci\"}")
                + sse("{\"type\":\"response.function_call_arguments.delta\","
                        + "\"item_id\":\"item-1\",\"delta\":\"ty\\\":\\\"Paris\\\"}\"}")
                + sse("{\"type\":\"response.function_call_arguments.done\","
                        + "\"item_id\":\"item-1\",\"arguments\":\"{\\\"city\\\":\\\"Paris\\\"}\"}")
                + sse("{\"type\":\"response.completed\",\"response\":{\"id\":\"resp-3\"}}"));
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request(responses(server)), CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        AssistantMessage message = stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        collector.awaitTerminal();

        assertEquals(StopReason.TOOL_USE, message.stopReason());
        assertEquals(1, message.toolCalls().size());
        ToolCall call = message.toolCalls().get(0);
        assertEquals("call-1", call.id());
        assertEquals("weather", call.name());
        assertEquals("Paris", call.arguments().getString("city"));
        assertEquals(1, collector.payloads().stream()
                .filter(AssistantMessageEvent.ToolCallEnd.class::isInstance)
                .count());
        collector.close();
    }

    /** Verifies response.failed becomes a structured Error event and exceptional result. */
    @Test
    void mapsFailedResponseToErrorEvent() throws Exception {
        enqueueSse(sse("{\"type\":\"response.failed\",\"response\":{\"id\":\"resp-4\","
                + "\"error\":{\"message\":\"boom\",\"code\":\"server_error\"}}}"));
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request(responses(server)), CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        collector.awaitTerminal();

        assertInstanceOf(JaException.class, failure.getCause());
        assertEquals(JaErrorCode.PROVIDER_ERROR, ((JaException) failure.getCause()).errorCode());
        AssistantMessageEvent.Error error = (AssistantMessageEvent.Error) collector.payloads()
                .get(collector.payloads().size() - 1);
        assertEquals(StopReason.ERROR, error.reason());
        assertTrue(error.errorMessage().errorMessage().contains("boom"));
        collector.close();
    }

    /** Verifies max_output_tokens is the only incomplete reason mapped to LENGTH. */
    @Test
    void mapsMaxOutputTokensIncompleteResponseToLength() throws Exception {
        enqueueSse(""
                + sse("{\"type\":\"response.output_text.delta\",\"item_id\":\"msg-1\",\"delta\":\"partial\"}")
                + sse("{\"type\":\"response.incomplete\",\"response\":{\"id\":\"resp-5\","
                        + "\"incomplete_details\":{\"reason\":\"max_output_tokens\"}}}"));
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request(responses(server)), CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        AssistantMessage message = stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        collector.awaitTerminal();

        assertEquals(StopReason.LENGTH, message.stopReason());
        assertEquals("partial", message.text());
        collector.close();
    }

    /** Verifies content_filter incomplete responses fail explicitly instead of masquerading as LENGTH. */
    @Test
    void mapsContentFilterIncompleteResponseToError() throws Exception {
        enqueueSse(""
                + sse("{\"type\":\"response.output_text.delta\",\"item_id\":\"msg-1\",\"delta\":\"partial\"}")
                + sse("{\"type\":\"response.incomplete\",\"response\":{\"id\":\"resp-6\","
                        + "\"incomplete_details\":{\"reason\":\"content_filter\"}}}"));
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request(responses(server)), CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        collector.awaitTerminal();

        JaException error = (JaException) failure.getCause();
        assertEquals(JaErrorCode.PROVIDER_ERROR, error.errorCode());
        AssistantMessageEvent.Error terminal = (AssistantMessageEvent.Error) collector.payloads()
                .get(collector.payloads().size() - 1);
        assertEquals(StopReason.ERROR, terminal.reason());
        collector.close();
    }

    /** Verifies incomplete responses without a reason are protocol errors, never LENGTH. */
    @Test
    void mapsMissingIncompleteReasonToProtocolError() throws Exception {
        enqueueSse(""
                + sse("{\"type\":\"response.output_text.delta\",\"item_id\":\"msg-1\",\"delta\":\"partial\"}")
                + sse("{\"type\":\"response.incomplete\",\"response\":{\"id\":\"resp-7\"}}"));
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request(responses(server)), CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        collector.awaitTerminal();

        JaException error = (JaException) failure.getCause();
        assertEquals(JaErrorCode.PROTOCOL_ERROR, error.errorCode());
        AssistantMessageEvent.Error terminal = (AssistantMessageEvent.Error) collector.payloads()
                .get(collector.payloads().size() - 1);
        assertEquals(StopReason.ERROR, terminal.reason());
        collector.close();
    }

    /** Verifies external cancellation interrupts an open Responses stream as CANCELLED/ABORTED. */
    @Test
    void cancellationInterruptsOpenSseStream() throws Exception {
        try (StreamingSseServer openServer = new StreamingSseServer(sse(
                     "{\"type\":\"response.output_text.delta\","
                             + "\"item_id\":\"msg-1\",\"delta\":\"waiting\"}"));
             CancellationTokenSource cancellation = new CancellationTokenSource();
             Collector collector = new Collector()) {
            EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                    request(responses(openServer.uri("/v1/responses"))), cancellation);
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
     * P1-05A: missing call_id must NOT fall back to item.id — the stream fails with a
     * protocol error because item.id and call_id are different protocol identifiers.
     */
    @Test
    void missingCallIdDoesNotFallBackToItemId() throws Exception {
        enqueueSse(""
                + sse("{\"type\":\"response.output_item.added\",\"item\":{\"id\":\"item-1\","
                        + "\"type\":\"function_call\",\"name\":\"weather\",\"arguments\":\"\"}}")
                + sse("{\"type\":\"response.completed\",\"response\":{\"id\":\"resp-1\"}}"));
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request(responses(server)), CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        collector.awaitTerminal();

        JaException error = (JaException) failure.getCause();
        assertEquals(JaErrorCode.PROTOCOL_ERROR, error.errorCode());
        assertTrue(error.getMessage().contains("call_id"),
                "Error must mention the missing call_id: " + error.getMessage());
        collector.close();
    }

    /**
     * P1-05A: duplicate response.output_item.added for an already-allocated item id is
     * rejected with a protocol error BEFORE mutating maps or emitting events.
     */
    @Test
    void duplicateOutputItemAddedIsRejected() throws Exception {
        enqueueSse(""
                + sse("{\"type\":\"response.output_item.added\",\"item\":{\"id\":\"item-1\","
                        + "\"type\":\"function_call\",\"call_id\":\"call-1\",\"name\":\"weather\",\"arguments\":\"\"}}")
                + sse("{\"type\":\"response.output_item.added\",\"item\":{\"id\":\"item-1\","
                        + "\"type\":\"function_call\",\"call_id\":\"call-1\",\"name\":\"weather\",\"arguments\":\"\"}}")
                + sse("{\"type\":\"response.completed\",\"response\":{\"id\":\"resp-1\"}}"));
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request(responses(server)), CancellationToken.none());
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
     * P1-05A: conflicting call_id in response.output_item.done AFTER
     * response.function_call_arguments.done finalized arguments is rejected.
     */
    @Test
    void conflictingCallIdInOutputItemDoneAfterArgumentsDoneIsRejected() throws Exception {
        enqueueSse(""
                + sse("{\"type\":\"response.output_item.added\",\"item\":{\"id\":\"item-1\","
                        + "\"type\":\"function_call\",\"call_id\":\"call-1\",\"name\":\"weather\",\"arguments\":\"\"}}")
                + sse("{\"type\":\"response.function_call_arguments.done\","
                        + "\"item_id\":\"item-1\",\"arguments\":\"{\\\"city\\\":\\\"Paris\\\"}\"}")
                + sse("{\"type\":\"response.output_item.done\",\"item\":{\"id\":\"item-1\","
                        + "\"type\":\"function_call\",\"call_id\":\"call-DIFFERENT\",\"name\":\"weather\","
                        + "\"arguments\":\"{\\\"city\\\":\\\"Paris\\\"}\"}}")
                + sse("{\"type\":\"response.completed\",\"response\":{\"id\":\"resp-1\"}}"));
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request(responses(server)), CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        collector.awaitTerminal();

        JaException error = (JaException) failure.getCause();
        assertEquals(JaErrorCode.PROTOCOL_ERROR, error.errorCode());
        assertTrue(error.getMessage().contains("Conflicting"),
                "Error must mention the conflict: " + error.getMessage());
        collector.close();
    }

    /**
     * P1-05A: conflicting name in response.output_item.done AFTER
     * response.function_call_arguments.done finalized arguments is rejected.
     */
    @Test
    void conflictingNameInOutputItemDoneAfterArgumentsDoneIsRejected() throws Exception {
        enqueueSse(""
                + sse("{\"type\":\"response.output_item.added\",\"item\":{\"id\":\"item-1\","
                        + "\"type\":\"function_call\",\"call_id\":\"call-1\",\"name\":\"weather\",\"arguments\":\"\"}}")
                + sse("{\"type\":\"response.function_call_arguments.done\","
                        + "\"item_id\":\"item-1\",\"arguments\":\"{\\\"city\\\":\\\"Paris\\\"}\"}")
                + sse("{\"type\":\"response.output_item.done\",\"item\":{\"id\":\"item-1\","
                        + "\"type\":\"function_call\",\"call_id\":\"call-1\",\"name\":\"different_tool\","
                        + "\"arguments\":\"{\\\"city\\\":\\\"Paris\\\"}\"}}")
                + sse("{\"type\":\"response.completed\",\"response\":{\"id\":\"resp-1\"}}"));
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request(responses(server)), CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        collector.awaitTerminal();

        JaException error = (JaException) failure.getCause();
        assertEquals(JaErrorCode.PROTOCOL_ERROR, error.errorCode());
        assertTrue(error.getMessage().contains("Conflicting"),
                "Error must mention the conflict: " + error.getMessage());
        collector.close();
    }

    /** Verifies response.failed overflow events emit non-retryable C0212 instead of PROVIDER_ERROR. */
    @Test
    void classifiesFailedResponseContextOverflow() throws Exception {
        enqueueSse(sse("{\"type\":\"response.failed\",\"response\":{\"id\":\"resp-overflow\","
                + "\"error\":{\"code\":\"context_length_exceeded\","
                + "\"message\":\"Your input exceeds the context window of this model.\"}}}"));
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request(responses(server)), CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        collector.awaitTerminal();

        JaException error = assertInstanceOf(JaException.class, failure.getCause());
        assertEquals(JaErrorCode.CONTEXT_LENGTH_EXCEEDED, error.errorCode());
        assertEquals("C0212", error.code());
        assertTrue(!error.retryable());
        collector.close();
    }

    /** Verifies extended prompt cache fields, developer dynamic context, and cache token usage. */
    @Test
    void encodesExtendedPromptCachePolicyAndSeparatesDynamicContext() throws Exception {
        enqueueSse(""
                + sse("{\"type\":\"response.created\",\"response\":{\"id\":\"resp-cache\"}}")
                + sse("{\"type\":\"response.output_text.delta\",\"item_id\":\"msg-1\",\"delta\":\"Cached\"}")
                + sse("{\"type\":\"response.output_text.done\",\"item_id\":\"msg-1\",\"text\":\"Cached\"}")
                + sse("{\"type\":\"response.completed\",\"response\":{\"id\":\"resp-cache\","
                        + "\"status\":\"completed\",\"usage\":{\"input_tokens\":20,\"output_tokens\":4,"
                        + "\"total_tokens\":24,"
                        + "\"input_tokens_details\":{\"cached_tokens\":12,\"cache_write_tokens\":5}}}}"));
        CompletionRequest req = CompletionRequest.builder()
                .model(responses(server))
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
        JsonObject body = CODEC.parseObject(takeRequest(server).getBody().readUtf8());
        assertEquals("tenant-a:session-1", body.getString("prompt_cache_key"));
        assertEquals("24h", body.getString("prompt_cache_retention"));
        assertEquals("Stable instructions", body.getString("instructions"));
        var input = body.getArray("input");
        assertEquals(2, input.size());
        JsonObject user = assertInstanceOf(JsonObject.class, input.get(0));
        JsonObject dynamic = assertInstanceOf(JsonObject.class, input.get(1));
        assertEquals("user", user.getString("role"));
        assertEquals("Hello", user.getString("content"));
        assertEquals("developer", dynamic.getString("role"));
        assertEquals("Current time: 12:00", dynamic.getString("content"));
        collector.close();
    }

    /** Verifies auto prompt cache policy emits prompt_cache_key without retention. */
    @Test
    void encodesAutoPromptCachePolicyWithoutRetention() throws Exception {
        enqueueSse(""
                + sse("{\"type\":\"response.output_text.delta\",\"item_id\":\"msg-1\",\"delta\":\"ok\"}")
                + sse("{\"type\":\"response.completed\",\"response\":{\"id\":\"resp-auto\"}}"));
        CompletionRequest req = CompletionRequest.builder()
                .model(responses(server))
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
        enqueueSse(""
                + sse("{\"type\":\"response.output_text.delta\",\"item_id\":\"msg-1\",\"delta\":\"ok\"}")
                + sse("{\"type\":\"response.completed\",\"response\":{\"id\":\"resp-off\"}}"));
        CompletionRequest req = CompletionRequest.builder()
                .model(responses(server))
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
        assertEquals("Stable instructions", body.getString("instructions"));
        assertEquals(1, body.getArray("input").size());
        collector.close();
    }

    /** Verifies multi-turn history and instructions remain ahead of trailing developer context. */
    @Test
    void preservesStablePrefixAcrossTurnsWithDynamicContext() throws Exception {
        enqueueSse(""
                + sse("{\"type\":\"response.output_text.delta\",\"item_id\":\"msg-1\",\"delta\":\"ok\"}")
                + sse("{\"type\":\"response.completed\",\"response\":{\"id\":\"resp-multi\"}}"));
        AssistantMessage priorReply = new AssistantMessage(
                List.of(TextContent.of("Reply")),
                ModelApi.OPENAI_RESPONSES,
                "test",
                "test-model",
                "resp-prev",
                Usage.ZERO,
                StopReason.STOP,
                null,
                Instant.EPOCH,
                Duration.ZERO);
        CompletionRequest req = CompletionRequest.builder()
                .model(responses(server))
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
        assertEquals("Stable instructions", body.getString("instructions"));
        var input = body.getArray("input");
        assertEquals(4, input.size());
        assertEquals("user", assertInstanceOf(JsonObject.class, input.get(0)).getString("role"));
        assertEquals("assistant", assertInstanceOf(JsonObject.class, input.get(1)).getString("role"));
        assertEquals("user", assertInstanceOf(JsonObject.class, input.get(2)).getString("role"));
        JsonObject dynamic = assertInstanceOf(JsonObject.class, input.get(3));
        assertEquals("developer", dynamic.getString("role"));
        assertEquals("Turn 2 context", dynamic.getString("content"));
        collector.close();
    }

    /** Verifies explicit extraBodyParams can still override prompt_cache_retention. */
    @Test
    void allowsExtraBodyToOverridePromptCacheRetention() throws Exception {
        enqueueSse(""
                + sse("{\"type\":\"response.output_text.delta\",\"item_id\":\"msg-1\",\"delta\":\"ok\"}")
                + sse("{\"type\":\"response.completed\",\"response\":{\"id\":\"resp-override\"}}"));
        CompatibilityProfile overrideProfile = CompatibilityProfile.builder()
                .supportsStreamUsage(true)
                .extraBodyParam("prompt_cache_retention", "in_memory")
                .build();
        ModelRef model = new ModelRef(
                "test",
                "test-model",
                ModelApi.OPENAI_RESPONSES,
                URI.create(server.url("/v1/responses").toString()),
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
        collector.close();
    }
}
