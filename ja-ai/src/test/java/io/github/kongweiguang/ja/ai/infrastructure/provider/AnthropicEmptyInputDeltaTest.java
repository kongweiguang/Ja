/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.infrastructure.provider;

import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.CODEC;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.CREDENTIALS;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.anthropic;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.request;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.sse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Regression tests for Anthropic tool_use initial input versus streamed input_json_delta assembly.
 *
 * @author kongweiguang
 */
class AnthropicEmptyInputDeltaTest {
    private MockWebServer server;
    private OkHttpTransport transport;
    private AnthropicMessagesProvider provider;

    /** Starts an isolated local Anthropic endpoint for each test. */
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

    /** Verifies an empty placeholder input is replaced by the streamed fragments without concatenation. */
    @Test
    void emptyInitialInputUsesOnlyStreamedDeltas() throws Exception {
        enqueueSse(""
                + sse("{\"type\":\"message_start\",\"message\":{\"id\":\"msg-1\",\"usage\":{}}}")
                + sse("{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{"
                        + "\"type\":\"tool_use\",\"id\":\"call-1\",\"name\":\"submit\",\"input\":{}}}")
                + sse("{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{"
                        + "\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"title\\\":\\\"Ex\"}}")
                + sse("{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{"
                        + "\"type\":\"input_json_delta\",\"partial_json\":\"ample\\\"}\"}}")
                + sse("{\"type\":\"content_block_stop\",\"index\":0}")
                + sse("{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\"},"
                        + "\"usage\":{}}")
                + sse("{\"type\":\"message_stop\"}"));
        Collector collector = new Collector();
        AssistantMessage message = await(collector);

        assertEquals(StopReason.TOOL_USE, message.stopReason());
        ToolCall call = message.toolCalls().get(0);
        assertEquals("call-1", call.id());
        assertEquals("submit", call.name());
        assertFalse(call.hasArgumentsError());
        assertEquals("Example", call.arguments().getString("title"));
        assertEquals("{\"title\":\"Example\"}", String.join("", deltas(collector)));
        collector.close();
    }

    /** Verifies a complete initial object without deltas is emitted once when the block stops. */
    @Test
    void populatedInitialInputWithoutDeltasIsEmittedOnStop() throws Exception {
        enqueueSse(""
                + sse("{\"type\":\"message_start\",\"message\":{\"id\":\"msg-2\",\"usage\":{}}}")
                + sse("{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{"
                        + "\"type\":\"tool_use\",\"id\":\"call-2\",\"name\":\"lookup\","
                        + "\"input\":{\"city\":\"Paris\"}}}")
                + sse("{\"type\":\"content_block_stop\",\"index\":0}")
                + sse("{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\"},"
                        + "\"usage\":{}}")
                + sse("{\"type\":\"message_stop\"}"));
        Collector collector = new Collector();
        AssistantMessage message = await(collector);

        ToolCall call = message.toolCalls().get(0);
        assertFalse(call.hasArgumentsError());
        assertEquals("Paris", call.arguments().getString("city"));
        List<String> deltas = deltas(collector);
        assertEquals(List.of("{\"city\":\"Paris\"}"), deltas);
        collector.close();
    }

    /** Verifies an empty object without deltas still produces valid empty tool arguments. */
    @Test
    void emptyInitialInputWithoutDeltasProducesEmptyArguments() throws Exception {
        enqueueSse(""
                + sse("{\"type\":\"message_start\",\"message\":{\"id\":\"msg-3\",\"usage\":{}}}")
                + sse("{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{"
                        + "\"type\":\"tool_use\",\"id\":\"call-3\",\"name\":\"ping\",\"input\":{}}}")
                + sse("{\"type\":\"content_block_stop\",\"index\":0}")
                + sse("{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\"},"
                        + "\"usage\":{}}")
                + sse("{\"type\":\"message_stop\"}"));
        Collector collector = new Collector();
        AssistantMessage message = await(collector);

        ToolCall call = message.toolCalls().get(0);
        assertFalse(call.hasArgumentsError());
        assertEquals(0, call.arguments().size());
        assertEquals(List.of("{}"), deltas(collector));
        collector.close();
    }

    /** Verifies duplicate keys in an initial tool_use.input object invalidate only that tool call. */
    @Test
    void duplicateKeysInInitialToolInputBecomeBoundedArgumentsError() throws Exception {
        enqueueSse(""
                + sse("{\"type\":\"message_start\",\"message\":{\"id\":\"msg-5\",\"usage\":{}}}")
                + sse("{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{"
                        + "\"type\":\"tool_use\",\"id\":\"call-5\",\"name\":\"submit\","
                        + "\"input\":{\"city\":\"Paris\",\"city\":\"London\"}}}")
                + sse("{\"type\":\"content_block_stop\",\"index\":0}")
                + sse("{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\"},"
                        + "\"usage\":{}}")
                + sse("{\"type\":\"message_stop\"}"));
        Collector collector = new Collector();
        AssistantMessage message = await(collector);

        ToolCall call = message.toolCalls().get(0);
        assertTrue(call.hasArgumentsError());
        assertTrue(call.arguments().fields().isEmpty());
        assertTrue(call.argumentsError().contains("raw length="));
        assertFalse(call.argumentsError().contains("Paris"));
        assertFalse(call.argumentsError().contains("London"));
        collector.close();
    }

    /** Verifies conflicting populated initial input and streamed deltas fail as a protocol error. */
    @Test
    void conflictingPopulatedInitialInputAndDeltaFails() throws Exception {
        enqueueSse(""
                + sse("{\"type\":\"message_start\",\"message\":{\"id\":\"msg-4\",\"usage\":{}}}")
                + sse("{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{"
                        + "\"type\":\"tool_use\",\"id\":\"call-4\",\"name\":\"lookup\","
                        + "\"input\":{\"city\":\"Paris\"}}}")
                + sse("{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{"
                        + "\"type\":\"input_json_delta\","
                        + "\"partial_json\":\"{\\\"city\\\":\\\"London\\\"}\"}}")
                + sse("{\"type\":\"content_block_stop\",\"index\":0}")
                + sse("{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\"},"
                        + "\"usage\":{}}")
                + sse("{\"type\":\"message_stop\"}"));
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request(anthropic(server)), CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        collector.awaitTerminal();

        JaException error = (JaException) failure.getCause();
        assertEquals(JaErrorCode.PROTOCOL_ERROR, error.errorCode());
        assertEquals(
                "Conflicting Anthropic tool_use initial input and input_json_delta",
                error.getMessage());
        collector.close();
    }

    /** Streams the current server response and returns the completed assistant message. */
    private AssistantMessage await(Collector collector) throws Exception {
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request(anthropic(server)), CancellationToken.none());
        collector.attach(stream);
        AssistantMessage message = stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        collector.awaitTerminal();
        return message;
    }

    /** Returns all streamed tool argument deltas in event order. */
    private static List<String> deltas(Collector collector) {
        return collector.payloads().stream()
                .filter(AssistantMessageEvent.ToolCallDelta.class::isInstance)
                .map(AssistantMessageEvent.ToolCallDelta.class::cast)
                .map(AssistantMessageEvent.ToolCallDelta::delta)
                .toList();
    }

    /** Enqueues one successful SSE response. */
    private void enqueueSse(String body) {
        server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(body));
    }
}
