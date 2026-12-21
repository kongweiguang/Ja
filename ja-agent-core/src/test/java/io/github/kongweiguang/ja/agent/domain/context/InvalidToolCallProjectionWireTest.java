/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.context;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonCodec;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.CompatibilityProfile;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.ContentBlock;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.ModelApi;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.StopReason;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.ai.domain.spi.Credentials;
import io.github.kongweiguang.ja.ai.domain.spi.RetryPolicy;
import io.github.kongweiguang.ja.ai.domain.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.domain.stream.EventStream;
import io.github.kongweiguang.ja.ai.infrastructure.http.OkHttpTransport;
import io.github.kongweiguang.ja.ai.infrastructure.json.JacksonJsonCodec;
import io.github.kongweiguang.ja.ai.infrastructure.provider.AnthropicMessagesProvider;
import io.github.kongweiguang.ja.ai.infrastructure.provider.OpenAiCompletionsProvider;
import io.github.kongweiguang.ja.ai.infrastructure.provider.OpenAiResponsesProvider;
import io.github.kongweiguang.ja.agent.domain.session.EntryType;
import io.github.kongweiguang.ja.agent.domain.session.MessageCodec;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.domain.session.SessionTree;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * JA-HOLISTIC-R3 #5: true cross-module projection-to-wire regression test.
 *
 * <p>Unlike {@code InvalidToolCallReplaySerializationTest} in {@code ja-ai} — which cannot depend
 * on {@code ja-agent-core} and therefore manually simulated the projection sanitization — this
 * test lives in {@code ja-agent-core} (which depends on {@code ja-ai}) and exercises the REAL
 * production {@link ContextProjection#project(SessionTree)} output fed directly into all three
 * provider wire serializers. No manual sanitization simulation exists anywhere.
 *
 * @author kongweiguang
 */
class InvalidToolCallProjectionWireTest {
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private static final JsonCodec CODEC = new JacksonJsonCodec();

    private MockWebServer server;
    private OkHttpTransport transport;

    /** Starts an isolated local server and transport for each test. */
    @BeforeEach
    void setUp() throws Exception {
        server = new MockWebServer();
        server.start();
        transport = new OkHttpTransport();
    }

    /** Releases client and server resources after each test. */
    @AfterEach
    void tearDown() throws Exception {
        transport.close();
        server.shutdown();
    }

    /**
     * Verifies the REAL ContextProjection output — a historical invalid tool call sanitized to a
     * protocol-valid empty-argument call — serializes correctly through OpenAiCompletionsProvider:
     * tool_calls[0].id, function.name, function.arguments == "{}", tool_call_id correlation.
     */
    @Test
    void openAiCompletionsSerializesRealProjectionOutput() throws Exception {
        List<Message> projected = realProjectedMessages();
        enqueueMinimalCompletionsSse();

        OpenAiCompletionsProvider provider = new OpenAiCompletionsProvider(
                transport, CODEC, Credentials.fixed("test-key"), RetryPolicy.none());
        CompletionRequest request = CompletionRequest.builder()
                .model(model(ModelApi.OPENAI_COMPLETIONS, "/v1/chat/completions"))
                .messages(projected)
                .build();

        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request, CancellationToken.none());
        stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS);

        RecordedRequest recorded = takeRequest();
        JsonObject body = CODEC.parseObject(recorded.getBody().readUtf8());
        JsonArray messages = body.getArray("messages");

        JsonObject assistantMsg = null;
        JsonObject toolMsg = null;
        for (JsonValue value : messages.values()) {
            JsonObject msg = (JsonObject) value;
            String role = msg.getString("role");
            if ("assistant".equals(role) && msg.get("tool_calls") != null) {
                assistantMsg = msg;
            } else if ("tool".equals(role)) {
                toolMsg = msg;
            }
        }
        assertNotNull(assistantMsg, "Expected assistant message with tool_calls");
        assertNotNull(toolMsg, "Expected tool result message");

        JsonArray toolCalls = assistantMsg.getArray("tool_calls");
        assertEquals(1, toolCalls.size());
        JsonObject call = (JsonObject) toolCalls.get(0);
        assertEquals("call-bad", call.getString("id"));
        assertEquals("function", call.getString("type"));
        JsonObject function = call.getObject("function");
        assertEquals("weather", function.getString("name"));
        assertEquals("{}", function.getString("arguments"));

        assertEquals("tool", toolMsg.getString("role"));
        assertEquals("call-bad", toolMsg.getString("tool_call_id"));
    }

    /**
     * Verifies the REAL ContextProjection output serializes correctly through
     * OpenAiResponsesProvider: function_call with call_id, name, arguments == "{}", followed by
     * function_call_output with matching call_id.
     */
    @Test
    void openAiResponsesSerializesRealProjectionOutput() throws Exception {
        List<Message> projected = realProjectedMessages();
        enqueueMinimalResponsesSse();

        OpenAiResponsesProvider provider = new OpenAiResponsesProvider(
                transport, CODEC, Credentials.fixed("test-key"), RetryPolicy.none());
        CompletionRequest request = CompletionRequest.builder()
                .model(model(ModelApi.OPENAI_RESPONSES, "/v1/responses"))
                .messages(projected)
                .build();

        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request, CancellationToken.none());
        stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS);

        RecordedRequest recorded = takeRequest();
        JsonObject body = CODEC.parseObject(recorded.getBody().readUtf8());
        JsonArray input = body.getArray("input");

        JsonObject functionCall = null;
        JsonObject functionOutput = null;
        for (JsonValue value : input.values()) {
            JsonObject item = (JsonObject) value;
            String type = item.getString("type");
            if ("function_call".equals(type)) {
                functionCall = item;
            } else if ("function_call_output".equals(type)) {
                functionOutput = item;
            }
        }
        assertNotNull(functionCall, "Expected function_call item");
        assertNotNull(functionOutput, "Expected function_call_output item");

        assertEquals("call-bad", functionCall.getString("call_id"));
        assertEquals("weather", functionCall.getString("name"));
        assertEquals("{}", functionCall.getString("arguments"));
        assertEquals("call-bad", functionOutput.getString("call_id"));
    }

    /**
     * Verifies the REAL ContextProjection output serializes correctly through
     * AnthropicMessagesProvider: tool_use with id, name, input == {}, followed by tool_result
     * with matching tool_use_id.
     */
    @Test
    void anthropicMessagesSerializesRealProjectionOutput() throws Exception {
        List<Message> projected = realProjectedMessages();
        enqueueMinimalAnthropicSse();

        AnthropicMessagesProvider provider = new AnthropicMessagesProvider(
                transport, CODEC, Credentials.fixed("test-key"), RetryPolicy.none());
        CompletionRequest request = CompletionRequest.builder()
                .model(model(ModelApi.ANTHROPIC_MESSAGES, "/v1/messages"))
                .messages(projected)
                .build();

        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request, CancellationToken.none());
        stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS);

        RecordedRequest recorded = takeRequest();
        JsonObject body = CODEC.parseObject(recorded.getBody().readUtf8());
        JsonArray messages = body.getArray("messages");

        JsonObject assistantMsg = null;
        JsonObject toolResultBlock = null;
        for (JsonValue value : messages.values()) {
            JsonObject msg = (JsonObject) value;
            String role = msg.getString("role");
            if ("assistant".equals(role)) {
                assistantMsg = msg;
            } else if ("user".equals(role)) {
                JsonValue content = msg.get("content");
                if (content instanceof JsonArray arr && arr.size() > 0) {
                    JsonObject first = (JsonObject) arr.get(0);
                    if ("tool_result".equals(first.getString("type"))) {
                        toolResultBlock = first;
                    }
                }
            }
        }
        assertNotNull(assistantMsg, "Expected assistant message");
        assertNotNull(toolResultBlock, "Expected tool_result block");

        JsonArray content = assistantMsg.getArray("content");
        JsonObject toolUse = null;
        for (JsonValue value : content.values()) {
            JsonObject block = (JsonObject) value;
            if ("tool_use".equals(block.getString("type"))) {
                toolUse = block;
                break;
            }
        }
        assertNotNull(toolUse, "Expected tool_use block in assistant content");
        assertEquals("call-bad", toolUse.getString("id"));
        assertEquals("weather", toolUse.getString("name"));
        assertEquals(JsonObject.empty(), toolUse.getObject("input"));

        assertEquals("tool_result", toolResultBlock.getString("type"));
        assertEquals("call-bad", toolResultBlock.getString("tool_use_id"));
    }

    /**
     * Builds a real SessionEntry history containing an AssistantMessage with a REAL
     * {@link ToolCall#invalid} followed by a matching {@link ToolResultMessage}, then calls the
     * REAL production {@link ContextProjection#project(SessionTree)} to obtain the projected
     * message list. This is the exact output fed into all three providers above.
     */
    private static List<Message> realProjectedMessages() {
        // Durable history: a REAL invalid tool call (malformed arguments) + matching error result.
        ToolCall invalid = ToolCall.invalid("call-bad", "weather", "malformed");
        List<ContentBlock> assistantContent = new ArrayList<>();
        assistantContent.add(TextContent.of("I'll check the weather."));
        assistantContent.add(invalid);
        AssistantMessage durableAssistant = new AssistantMessage(
                assistantContent,
                "test",
                "test",
                "test-model",
                null,
                Usage.ZERO,
                StopReason.TOOL_USE,
                null,
                NOW,
                Duration.ZERO);
        ToolResultMessage errorResult = new ToolResultMessage(
                "call-bad",
                "weather",
                List.of(TextContent.of("Tool call rejected: malformed arguments")),
                true,
                NOW.plusSeconds(1),
                Duration.ZERO);

        SessionEntry userEntry = messageEntry("e1", null, 1, UserMessage.text("weather?"));
        SessionEntry assistantEntry = messageEntry("e2", "e1", 2, durableAssistant);
        SessionEntry errorEntry = messageEntry("e3", "e2", 3, errorResult);
        SessionEntry nextUser = messageEntry("e4", "e3", 4, UserMessage.text("next question"));
        SessionTree tree = tree(userEntry, assistantEntry, errorEntry, nextUser);

        // REAL production projection — no manual sanitization simulation.
        List<Message> projected = new ContextProjection().project(tree);

        // Sanity: the projection must have sanitized the invalid call (zero argumentsError).
        long invalidCount = projected.stream()
                .filter(AssistantMessage.class::isInstance)
                .map(AssistantMessage.class::cast)
                .flatMap(a -> a.toolCalls().stream())
                .filter(ToolCall::hasArgumentsError)
                .count();
        assertEquals(0, invalidCount,
                "Real ContextProjection must sanitize all invalid tool calls before wire serialization");

        return projected;
    }

    /** Creates a persisted message entry. */
    private static SessionEntry messageEntry(
            String id, String parentId, long revision, Message message) {
        return new SessionEntry(
                id,
                "s",
                parentId,
                revision,
                EntryType.MESSAGE,
                MessageCodec.toJson(message),
                NOW.plusSeconds(revision));
    }

    /** Builds a Snapshot and tree for session {@code s}. */
    private static SessionTree tree(SessionEntry... entries) {
        List<SessionEntry> list = List.of(entries);
        SessionSnapshot snapshot = new SessionSnapshot(
                SessionKey.of("s"),
                list.size(),
                list.getLast().id(),
                "title",
                Map.of(),
                NOW,
                NOW.plusSeconds(list.size()));
        return new SessionTree(snapshot, list);
    }

    /** Creates a standard-compatibility test model for one local endpoint. */
    private ModelRef model(String api, String path) {
        URI endpoint = URI.create(server.url(path).toString());
        return new ModelRef(
                "test", "test-model", api, endpoint, "test-key", CompatibilityProfile.standard());
    }

    /** Takes one local request with a bounded wait. */
    private RecordedRequest takeRequest() throws InterruptedException {
        RecordedRequest request = server.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull(request, "Expected a local HTTP request");
        return request;
    }

    /** Wraps one JSON payload as an SSE data frame. */
    private static String sse(String json) {
        return "data: " + json + "\n\n";
    }

    /** Enqueues a minimal successful completions SSE response. */
    private void enqueueMinimalCompletionsSse() {
        server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sse("{\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}")
                        + sse("{\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}")
                        + "data: [DONE]\n\n"));
    }

    /** Enqueues a minimal successful Responses SSE response. */
    private void enqueueMinimalResponsesSse() {
        server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sse("{\"type\":\"response.completed\",\"response\":{\"id\":\"resp-1\"}}")));
    }

    /** Enqueues a minimal successful Anthropic SSE response. */
    private void enqueueMinimalAnthropicSse() {
        server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sse("{\"type\":\"message_start\",\"message\":{\"id\":\"msg-1\"}}")
                        + sse("{\"type\":\"content_block_start\",\"index\":0,"
                                + "\"content_block\":{\"type\":\"text\",\"text\":\"\"}}")
                        + sse("{\"type\":\"content_block_delta\",\"index\":0,"
                                + "\"delta\":{\"type\":\"text_delta\",\"text\":\"ok\"}}")
                        + sse("{\"type\":\"content_block_stop\",\"index\":0}")
                        + sse("{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"}}")
                        + sse("{\"type\":\"message_stop\"}")));
    }
}
