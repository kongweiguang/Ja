/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.infrastructure.provider;

import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.CODEC;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.CREDENTIALS;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.anthropic;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.completions;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.request;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.responses;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.sse;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.takeRequest;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.domain.model.ToolChoice;
import io.github.kongweiguang.ja.ai.domain.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.ai.domain.spi.RetryPolicy;
import io.github.kongweiguang.ja.ai.domain.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.domain.stream.EventStream;
import io.github.kongweiguang.ja.ai.infrastructure.http.OkHttpTransport;
import io.github.kongweiguang.ja.ai.support.ProviderTestSupport.Collector;
import java.util.concurrent.TimeUnit;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Verifies provider-neutral tool selection maps to each protocol's exact wire shape and thinking rules.
 *
 * @author kongweiguang
 */
class ProviderToolChoiceTest {
    private MockWebServer server;
    private OkHttpTransport transport;
    private OpenAiCompletionsProvider completionsProvider;
    private OpenAiResponsesProvider responsesProvider;
    private AnthropicMessagesProvider anthropicProvider;

    /** Starts an isolated local server and all three protocol providers. */
    @BeforeEach
    void setUp() throws Exception {
        server = new MockWebServer();
        server.start();
        transport = new OkHttpTransport();
        RetryPolicy retryPolicy = RetryPolicy.none();
        completionsProvider =
                new OpenAiCompletionsProvider(transport, CODEC, CREDENTIALS, retryPolicy);
        responsesProvider =
                new OpenAiResponsesProvider(transport, CODEC, CREDENTIALS, retryPolicy);
        anthropicProvider =
                new AnthropicMessagesProvider(transport, CODEC, CREDENTIALS, retryPolicy);
    }

    /** Releases client and server resources after each test. */
    @AfterEach
    void tearDown() throws Exception {
        transport.close();
        server.shutdown();
    }

    /** Verifies all four tool-choice modes on OpenAI chat completions. */
    @Test
    void completionsEncodesToolChoiceModes() throws Exception {
        ModelRef model = completions(server);
        assertNull(completionsBody(model, ToolChoice.auto()).get("tool_choice"));
        assertEquals("none", completionsBody(model, ToolChoice.none()).getString("tool_choice"));
        assertEquals(
                "required", completionsBody(model, ToolChoice.required()).getString("tool_choice"));
        JsonObject named = completionsBody(model, ToolChoice.named("weather")).getObject("tool_choice");
        assertEquals("function", named.getString("type"));
        assertEquals("weather", named.getObject("function").getString("name"));
    }

    /** Verifies all four tool-choice modes on the OpenAI Responses API. */
    @Test
    void responsesEncodesToolChoiceModes() throws Exception {
        ModelRef model = responses(server);
        assertNull(responsesBody(model, ToolChoice.auto()).get("tool_choice"));
        assertEquals("none", responsesBody(model, ToolChoice.none()).getString("tool_choice"));
        assertEquals("required", responsesBody(model, ToolChoice.required()).getString("tool_choice"));
        JsonObject named = responsesBody(model, ToolChoice.named("weather")).getObject("tool_choice");
        assertEquals("function", named.getString("type"));
        assertEquals("weather", named.getString("name"));
    }

    /** Verifies Anthropic modes and that forced tool choice omits incompatible thinking blocks. */
    @Test
    void anthropicEncodesToolChoiceAndOmitsThinkingWhenForced() throws Exception {
        ModelRef model = anthropic(server);
        JsonObject autoBody = anthropicBody(model, ToolChoice.auto());
        assertNull(autoBody.get("tool_choice"));
        assertTrue(autoBody.containsKey("thinking"));

        JsonObject noneBody = anthropicBody(model, ToolChoice.none());
        assertEquals("none", noneBody.getObject("tool_choice").getString("type"));
        assertTrue(noneBody.containsKey("thinking"));

        JsonObject requiredBody = anthropicBody(model, ToolChoice.required());
        assertEquals("any", requiredBody.getObject("tool_choice").getString("type"));
        assertFalse(requiredBody.containsKey("thinking"));

        JsonObject namedBody = anthropicBody(model, ToolChoice.named("weather"));
        JsonObject named = namedBody.getObject("tool_choice");
        assertEquals("tool", named.getString("type"));
        assertEquals("weather", named.getString("name"));
        assertFalse(namedBody.containsKey("thinking"));
    }

    /** Sends one completions request and returns its parsed body. */
    private JsonObject completionsBody(ModelRef model, ToolChoice toolChoice) throws Exception {
        server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sse("{\"choices\":[{\"delta\":{\"content\":\"ok\"},"
                        + "\"finish_reason\":\"stop\"}]}") + "data: [DONE]\n\n"));
        CompletionRequest request = CompletionRequest.Builder.from(request(model))
                .toolChoice(toolChoice)
                .build();
        await(completionsProvider, request);
        RecordedRequest recorded = takeRequest(server);
        return CODEC.parseObject(recorded.getBody().readUtf8());
    }

    /** Sends one Responses request and returns its parsed body. */
    private JsonObject responsesBody(ModelRef model, ToolChoice toolChoice) throws Exception {
        server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sse("{\"type\":\"response.completed\",\"response\":{\"id\":\"resp-1\"}}")));
        CompletionRequest request = CompletionRequest.Builder.from(request(model))
                .toolChoice(toolChoice)
                .build();
        await(responsesProvider, request);
        RecordedRequest recorded = takeRequest(server);
        return CODEC.parseObject(recorded.getBody().readUtf8());
    }

    /** Sends one Anthropic request with thinking requested and returns its parsed body. */
    private JsonObject anthropicBody(ModelRef model, ToolChoice toolChoice) throws Exception {
        server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(""
                        + sse("{\"type\":\"message_start\",\"message\":{\"id\":\"msg-1\",\"usage\":{}}}")
                        + sse("{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},"
                                + "\"usage\":{}}")
                        + sse("{\"type\":\"message_stop\"}")));
        CompletionRequest request = CompletionRequest.builder()
                .model(model)
                .addMessage(UserMessage.text("Hello"))
                .addTool(new ToolDefinition("weather", "Gets weather", JsonObject.builder()
                        .put("type", "object")
                        .build()))
                .thinkingLevel(ThinkingLevel.HIGH)
                .maxTokens(20_000)
                .toolChoice(toolChoice)
                .build();
        await(anthropicProvider, request);
        RecordedRequest recorded = takeRequest(server);
        return CODEC.parseObject(recorded.getBody().readUtf8());
    }

    /** Waits for a streamed request to finish so the test can inspect the sent HTTP body. */
    private static void await(AbstractStreamingProvider provider, CompletionRequest request)
            throws Exception {
        EventStream<AssistantMessageEvent, AssistantMessage> stream =
                provider.stream(request, CancellationToken.none());
        Collector collector = new Collector().attach(stream);
        stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        collector.awaitTerminal();
        collector.close();
    }
}
