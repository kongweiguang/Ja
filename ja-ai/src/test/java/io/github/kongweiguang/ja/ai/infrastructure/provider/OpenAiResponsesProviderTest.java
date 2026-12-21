/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.infrastructure.provider;

import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.CODEC;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.CREDENTIALS;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.request;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.responses;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.sse;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.takeRequest;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.StopReason;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.ai.domain.spi.RetryPolicy;
import io.github.kongweiguang.ja.ai.domain.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.domain.stream.EventStream;
import io.github.kongweiguang.ja.ai.infrastructure.http.OkHttpTransport;
import io.github.kongweiguang.ja.ai.support.ProviderTestSupport.Collector;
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
        assertEquals("Be concise", body.getString("instructions"));
        assertTrue(body.getArray("input").size() > 0);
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

    /** Verifies response.incomplete maps to LENGTH rather than a generic provider failure. */
    @Test
    void mapsIncompleteResponseToLength() throws Exception {
        enqueueSse(""
                + sse("{\"type\":\"response.output_text.delta\",\"item_id\":\"msg-1\",\"delta\":\"partial\"}")
                + sse("{\"type\":\"response.incomplete\",\"response\":{\"id\":\"resp-5\"}}"));
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request(responses(server)), CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        AssistantMessage message = stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        collector.awaitTerminal();

        assertEquals(StopReason.LENGTH, message.stopReason());
        assertEquals("partial", message.text());
        collector.close();
    }

    /** Enqueues one local SSE response. */
    private void enqueueSse(String body) {
        server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(body));
    }
}
