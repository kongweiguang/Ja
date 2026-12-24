/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.provider;

import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.CODEC;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.request;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.sse;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.takeRequest;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.http.OkHttpTransport;
import io.github.kongweiguang.ja.ai.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.model.CompatibilityProfile;
import io.github.kongweiguang.ja.ai.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.model.ModelApi;
import io.github.kongweiguang.ja.ai.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.provider.google.GoogleGeminiProvider;
import io.github.kongweiguang.ja.ai.spi.Credentials;
import io.github.kongweiguang.ja.ai.spi.RetryPolicy;
import io.github.kongweiguang.ja.ai.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.stream.EventStream;
import io.github.kongweiguang.ja.ai.support.ProviderTestSupport.Collector;
import java.net.URI;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Verifies explicit keyless routes omit authentication headers while unconfigured routes fail fast.
 *
 * @author kongweiguang
 */
class KeylessProviderAuthTest {
    private MockWebServer server;
    private OkHttpTransport transport;
    private final Credentials noCredentials = Credentials.ofMap(Map.of());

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

    /** Verifies OpenAI chat-completions keyless streams omit Authorization and complete cleanly. */
    @Test
    void openAiCompletionsKeylessOmitsAuthorization() throws Exception {
        enqueueSse(""
                + sse("{\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}")
                + sse("{\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}")
                + "data: [DONE]\n\n");
        ModelRef model = ModelRef.openAi("qwen3", server.url("/v1").toString())
                .withoutCredential();
        OpenAiCompletionsProvider provider = new OpenAiCompletionsProvider(
                transport, noCredentials, RetryPolicy.none());
        AssistantMessage message = complete(provider, model);

        assertEquals("ok", message.text());
        RecordedRequest recorded = takeRequest(server);
        assertNull(recorded.getHeader("Authorization"));
        assertEquals("/v1/chat/completions", recorded.getPath());
    }

    /** Verifies OpenAI Responses keyless streams omit Authorization and complete cleanly. */
    @Test
    void openAiResponsesKeylessOmitsAuthorization() throws Exception {
        enqueueSse(""
                + sse("{\"type\":\"response.output_text.delta\",\"item_id\":\"msg-1\",\"delta\":\"ok\"}")
                + sse("{\"type\":\"response.completed\",\"response\":{\"id\":\"resp-1\","
                        + "\"usage\":{\"input_tokens\":1,\"output_tokens\":1,\"total_tokens\":2}}}"));
        ModelRef model = ModelRef.openAiResponses("gpt-5", server.url("/v1").toString())
                .withoutCredential();
        OpenAiResponsesProvider provider = new OpenAiResponsesProvider(
                transport, noCredentials, RetryPolicy.none());
        AssistantMessage message = complete(provider, model);

        assertEquals("ok", message.text());
        RecordedRequest recorded = takeRequest(server);
        assertNull(recorded.getHeader("Authorization"));
        assertEquals("/v1/responses", recorded.getPath());
    }

    /** Verifies Anthropic keyless streams omit x-api-key and complete cleanly. */
    @Test
    void anthropicKeylessOmitsApiKey() throws Exception {
        enqueueSse(""
                + sse("{\"type\":\"message_start\",\"message\":{\"id\":\"msg-1\","
                        + "\"usage\":{\"input_tokens\":1,\"output_tokens\":0}}}")
                + sse("{\"type\":\"content_block_start\",\"index\":0,"
                        + "\"content_block\":{\"type\":\"text\",\"text\":\"\"}}")
                + sse("{\"type\":\"content_block_delta\",\"index\":0,"
                        + "\"delta\":{\"type\":\"text_delta\",\"text\":\"ok\"}}")
                + sse("{\"type\":\"content_block_stop\",\"index\":0}")
                + sse("{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},"
                        + "\"usage\":{\"output_tokens\":1}}")
                + sse("{\"type\":\"message_stop\"}"));
        ModelRef model = ModelRef.anthropic("claude-sonnet-4", server.url("/v1").toString())
                .withoutCredential();
        AnthropicMessagesProvider provider = new AnthropicMessagesProvider(
                transport, noCredentials, RetryPolicy.none());
        AssistantMessage message = complete(provider, model);

        assertEquals("ok", message.text());
        RecordedRequest recorded = takeRequest(server);
        assertNull(recorded.getHeader("x-api-key"));
        assertEquals("/v1/messages", recorded.getPath());
    }

    /** Verifies Gemini keyless streams omit x-goog-api-key and complete cleanly. */
    @Test
    void geminiKeylessOmitsApiKey() throws Exception {
        enqueueSse(""
                + sse("{\"candidates\":[{\"content\":{\"role\":\"model\","
                        + "\"parts\":[{\"text\":\"ok\"}]},\"finishReason\":\"STOP\"}],"
                        + "\"usageMetadata\":{\"promptTokenCount\":1,"
                        + "\"candidatesTokenCount\":1,\"totalTokenCount\":2}}"));
        ModelRef model = ModelRef.gemini(
                        "gemini-2.5-flash", server.url("/v1beta").toString())
                .withoutCredential();
        GoogleGeminiProvider provider = new GoogleGeminiProvider(
                transport, noCredentials, RetryPolicy.none());
        AssistantMessage message = complete(provider, model);

        assertEquals("ok", message.text());
        RecordedRequest recorded = takeRequest(server);
        assertNull(recorded.getHeader("x-goog-api-key"));
        assertEquals(
                "/v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=sse",
                recorded.getPath());
    }

    /** Verifies null credential ids fail fast as UNAUTHORIZED before any HTTP attempt. */
    @Test
    void missingCredentialIdFailsBeforeHttp() throws Exception {
        ModelRef model = ModelRef.openAi("qwen3", server.url("/v1").toString());
        assertNull(model.credentialId());
        assertFalse(model.isAnonymous());
        OpenAiCompletionsProvider provider = new OpenAiCompletionsProvider(
                transport, noCredentials, RetryPolicy.none());
        EventStream<AssistantMessageEvent, AssistantMessage> stream =
                provider.stream(request(model), CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        ExecutionException failure = assertThrows(
                ExecutionException.class,
                () -> stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        collector.awaitTerminal();

        JaException error = (JaException) failure.getCause();
        assertEquals(JaErrorCode.UNAUTHORIZED, error.errorCode());
        assertEquals(0, server.getRequestCount());
        assertFalse(collector.payloads().stream()
                .anyMatch(AssistantMessageEvent.Start.class::isInstance));
    }

    /** Verifies Gemini consumes the resolved endpoint path and only normalizes missing alt=sse. */
    @Test
    void geminiConsumesResolvedEndpointWithoutReexpansion() throws Exception {
        enqueueSse(""
                + sse("{\"candidates\":[{\"content\":{\"role\":\"model\","
                        + "\"parts\":[{\"text\":\"ok\"}]},\"finishReason\":\"STOP\"}]}"));
        ModelRef model = new ModelRef(
                "google",
                "gemini-2.5-flash",
                ModelApi.GOOGLE_GEMINI,
                URI.create(server.url(
                        "/custom/models/gemini-2.5-flash:streamGenerateContent").toString()),
                "test-key",
                CompatibilityProfile.standard(),
                ModelCapabilities.conservative());
        GoogleGeminiProvider provider = new GoogleGeminiProvider(
                transport, Credentials.fixed("test-key"), RetryPolicy.none());
        EventStream<AssistantMessageEvent, AssistantMessage> stream =
                provider.stream(request(model), CancellationToken.none());
        Collector collector = new Collector().attach(stream);
        AssistantMessage message = stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        collector.awaitTerminal();

        assertEquals("ok", message.text());
        RecordedRequest recorded = takeRequest(server);
        assertEquals("test-key", recorded.getHeader("x-goog-api-key"));
        assertEquals(
                "/custom/models/gemini-2.5-flash:streamGenerateContent?alt=sse",
                recorded.getPath());
    }

    /** Streams one basic request and returns the terminal assistant message. */
    private static AssistantMessage complete(
            AbstractStreamingProvider provider, ModelRef model) throws Exception {
        CompletionRequest request = request(model);
        EventStream<AssistantMessageEvent, AssistantMessage> stream =
                provider.stream(request, CancellationToken.none());
        Collector collector = new Collector().attach(stream);
        AssistantMessage message = stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        collector.awaitTerminal();
        collector.close();
        return message;
    }

    /** Enqueues one successful SSE response. */
    private void enqueueSse(String body) {
        server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(body));
    }
}
