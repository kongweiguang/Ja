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
import io.github.kongweiguang.ja.ai.spi.CredentialResolver;
import io.github.kongweiguang.ja.ai.spi.Credentials;
import io.github.kongweiguang.ja.ai.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.spi.RetryPolicy;
import io.github.kongweiguang.ja.ai.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.stream.EventStream;
import io.github.kongweiguang.ja.ai.support.ProviderTestSupport.Collector;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

    /** Verifies anonymous routes never invoke CredentialResolver across all four protocols. */
    @Test
    void anonymousRoutesNeverInvokeCredentialResolver() throws Exception {
        CredentialResolver failingResolver = credentialId -> {
            throw new AssertionError("CredentialResolver must not be called for anonymous route: " + credentialId);
        };
        OpenAiCompletionsProvider completions = new OpenAiCompletionsProvider(
                transport, failingResolver, RetryPolicy.none());
        OpenAiResponsesProvider responses = new OpenAiResponsesProvider(
                transport, failingResolver, RetryPolicy.none());
        AnthropicMessagesProvider anthropic = new AnthropicMessagesProvider(
                transport, failingResolver, RetryPolicy.none());
        GoogleGeminiProvider gemini = new GoogleGeminiProvider(
                transport, failingResolver, RetryPolicy.none());

        enqueueSse(sse("{\"choices\":[{\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}")
                + "data: [DONE]\n\n");
        assertEquals("ok", complete(completions,
                ModelRef.openAi("qwen3", server.url("/v1").toString()).withoutCredential()).text());
        assertNull(takeRequest(server).getHeader("Authorization"));

        enqueueSse(sse("{\"type\":\"response.output_text.delta\",\"item_id\":\"m1\",\"delta\":\"ok\"}")
                + sse("{\"type\":\"response.completed\",\"response\":{\"id\":\"r1\"}}"));
        assertEquals("ok", complete(responses,
                ModelRef.openAiResponses("gpt-5", server.url("/v1").toString()).withoutCredential()).text());
        assertNull(takeRequest(server).getHeader("Authorization"));

        enqueueSse(sse("{\"type\":\"message_start\",\"message\":{\"id\":\"m1\",\"usage\":{}}}")
                + sse("{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}")
                + sse("{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"ok\"}}")
                + sse("{\"type\":\"content_block_stop\",\"index\":0}")
                + sse("{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{}}")
                + sse("{\"type\":\"message_stop\"}"));
        assertEquals("ok", complete(anthropic,
                ModelRef.anthropic("claude", server.url("/v1").toString()).withoutCredential()).text());
        assertNull(takeRequest(server).getHeader("x-api-key"));

        enqueueSse(sse("{\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"text\":\"ok\"}]},\"finishReason\":\"STOP\"}]}"));
        assertEquals("ok", complete(gemini,
                ModelRef.gemini("gemini-2.5-flash", server.url("/v1beta").toString()).withoutCredential()).text());
        assertNull(takeRequest(server).getHeader("x-goog-api-key"));
    }

    /** Verifies anonymous routes reject auth headers (mixed case) in extraHeaders and request headers. */
    @Test
    void anonymousRoutesRejectAuthenticationHeadersAcrossAllFourProtocols() throws Exception {
        CredentialResolver failingResolver = credentialId -> {
            throw new AssertionError("CredentialResolver must not be called");
        };
        List<AbstractStreamingProvider> providers = List.of(
                new OpenAiCompletionsProvider(transport, failingResolver, RetryPolicy.none()),
                new OpenAiResponsesProvider(transport, failingResolver, RetryPolicy.none()),
                new AnthropicMessagesProvider(transport, failingResolver, RetryPolicy.none()),
                new GoogleGeminiProvider(transport, failingResolver, RetryPolicy.none()));
        List<ModelRef> models = List.of(
                ModelRef.openAi("m", server.url("/v1").toString()).withoutCredential(),
                ModelRef.openAiResponses("m", server.url("/v1").toString()).withoutCredential(),
                ModelRef.anthropic("m", server.url("/v1").toString()).withoutCredential(),
                ModelRef.gemini("gemini-2.5-flash", server.url("/v1beta").toString()).withoutCredential());
        List<String> authHeaders = List.of(
                "aUtHoRiZaTiOn",
                "X-API-KEY",
                "X-Goog-Api-Key",
                "Api-Key",
                "api_key",
                "Proxy-Authorization",
                "proxy_authorization",
                "Cookie",
                "Set-Cookie",
                "set_cookie",
                "X-Auth-Token",
                "x_auth_token",
                "Auth-Token",
                "access_token",
                "X-Client-Secret");

        for (int index = 0; index < providers.size(); index++) {
            AbstractStreamingProvider provider = providers.get(index);
            ModelRef base = models.get(index);
            for (String header : authHeaders) {
                String secret = "secret-hdr-" + header;
                CompatibilityProfile profile = CompatibilityProfile.builder()
                        .extraHeader(header, secret)
                        .build();
                assertAnonymousRejected(
                        provider,
                        request(base.withCompatibility(profile)),
                        secret);

                CompletionRequest withRequestHeader = CompletionRequest.Builder.from(request(base))
                        .headers(Map.of(header, secret))
                        .build();
                assertAnonymousRejected(provider, withRequestHeader, secret);
            }
        }
        assertEquals(0, server.getRequestCount());
    }

    /** Verifies anonymous routes reject credential query params including percent-encoded names. */
    @Test
    void anonymousRoutesRejectCredentialQueryParamsAcrossAllFourProtocols() throws Exception {
        CredentialResolver failingResolver = credentialId -> {
            throw new AssertionError("CredentialResolver must not be called");
        };
        List<AbstractStreamingProvider> providers = List.of(
                new OpenAiCompletionsProvider(transport, failingResolver, RetryPolicy.none()),
                new OpenAiResponsesProvider(transport, failingResolver, RetryPolicy.none()),
                new AnthropicMessagesProvider(transport, failingResolver, RetryPolicy.none()),
                new GoogleGeminiProvider(transport, failingResolver, RetryPolicy.none()));
        List<String> queries = List.of(
                "key=sk-secret-1",
                "API_KEY=sk-secret-2",
                "api-key=sk-secret-2b",
                "apikey=sk-secret-3",
                "access_token=sk-secret-4",
                "access-token=sk-secret-4b",
                "token=sk-secret-5",
                "cookie=sk-secret-cookie",
                "set-cookie=sk-secret-set-cookie",
                "proxy-authorization=sk-secret-proxy",
                "x-auth-token=sk-secret-xauth",
                "%6b%65%79=sk-secret-6",
                "%61ccess_%74oken=sk-secret-7",
                "%63%6f%6f%6b%69%65=sk-secret-8");

        for (String query : queries) {
            String secret = query.substring(query.indexOf('=') + 1);
            List<ModelRef> models = List.of(
                    ModelRef.openAi("m", server.url("/v1?" + query).toString()).withoutCredential(),
                    ModelRef.openAiResponses("m", server.url("/v1?" + query).toString()).withoutCredential(),
                    ModelRef.anthropic("m", server.url("/v1?" + query).toString()).withoutCredential(),
                    ModelRef.gemini("gemini-2.5-flash", server.url("/v1beta?" + query).toString()).withoutCredential());
            for (int index = 0; index < providers.size(); index++) {
                assertAnonymousRejected(providers.get(index), request(models.get(index)), secret);
            }
        }
        assertEquals(0, server.getRequestCount());
    }

    /** Verifies anonymous routes allow legitimate non-credential headers across all four protocols. */
    @Test
    void anonymousRoutesAllowLegitimateNonCredentialHeadersAcrossAllFourProtocols() throws Exception {
        CredentialResolver failingResolver = credentialId -> {
            throw new AssertionError("CredentialResolver must not be called");
        };
        Map<String, String> legitimateHeaders = Map.of(
                "X-Request-Id", "req-123",
                "X-Trace-Id", "trace-456",
                "Anthropic-Version", "2023-06-01",
                "Anthropic-Beta", "prompt-caching-2024-07-31",
                "OpenAI-Beta", "responses=v1",
                "OpenAI-Organization", "org-123",
                "OpenAI-Project", "proj-456",
                "X-Tenant", "tenant-a");
        CompatibilityProfile profile = CompatibilityProfile.builder()
                .extraHeader("X-Request-Id", "req-123")
                .extraHeader("X-Trace-Id", "trace-456")
                .extraHeader("Anthropic-Version", "2023-06-01")
                .extraHeader("Anthropic-Beta", "prompt-caching-2024-07-31")
                .extraHeader("OpenAI-Beta", "responses=v1")
                .extraHeader("OpenAI-Organization", "org-123")
                .extraHeader("OpenAI-Project", "proj-456")
                .extraHeader("X-Tenant", "tenant-a")
                .build();

        List<AbstractStreamingProvider> providers = List.of(
                new OpenAiCompletionsProvider(transport, failingResolver, RetryPolicy.none()),
                new OpenAiResponsesProvider(transport, failingResolver, RetryPolicy.none()),
                new AnthropicMessagesProvider(transport, failingResolver, RetryPolicy.none()),
                new GoogleGeminiProvider(transport, failingResolver, RetryPolicy.none()));
        List<ModelRef> models = List.of(
                ModelRef.openAi("m", server.url("/v1").toString()).withoutCredential(),
                ModelRef.openAiResponses("m", server.url("/v1").toString()).withoutCredential(),
                ModelRef.anthropic("m", server.url("/v1").toString()).withoutCredential(),
                ModelRef.gemini("gemini-2.5-flash", server.url("/v1beta").toString()).withoutCredential());
        List<String> sseBodies = List.of(
                sse("{\"choices\":[{\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}")
                        + "data: [DONE]\n\n",
                sse("{\"type\":\"response.output_text.delta\",\"item_id\":\"m1\",\"delta\":\"ok\"}")
                        + sse("{\"type\":\"response.completed\",\"response\":{\"id\":\"r1\"}}"),
                sse("{\"type\":\"message_start\",\"message\":{\"id\":\"m1\",\"usage\":{}}}")
                        + sse("{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}")
                        + sse("{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"ok\"}}")
                        + sse("{\"type\":\"content_block_stop\",\"index\":0}")
                        + sse("{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{}}")
                        + sse("{\"type\":\"message_stop\"}"),
                sse("{\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"text\":\"ok\"}]},\"finishReason\":\"STOP\"}]}"));

        for (int index = 0; index < providers.size(); index++) {
            enqueueSse(sseBodies.get(index));
            CompletionRequest req = CompletionRequest.Builder.from(
                            request(models.get(index).withCompatibility(profile)))
                    .headers(Map.of(
                            "Accept", "text/event-stream",
                            "User-Agent", "ja-test-agent",
                            "Content-Type", "application/json"))
                    .build();
            EventStream<AssistantMessageEvent, AssistantMessage> stream =
                    providers.get(index).stream(req, CancellationToken.none());
            Collector collector = new Collector().attach(stream);
            AssistantMessage message = stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            collector.awaitTerminal();
            collector.close();

            assertEquals("ok", message.text());
            RecordedRequest recorded = takeRequest(server);
            for (Map.Entry<String, String> entry : legitimateHeaders.entrySet()) {
                assertEquals(entry.getValue(), recorded.getHeader(entry.getKey()));
            }
            assertNull(recorded.getHeader("Authorization"));
            assertNull(recorded.getHeader("x-api-key"));
            assertNull(recorded.getHeader("x-goog-api-key"));
            assertNull(recorded.getHeader("Cookie"));
        }
    }

    /** Verifies requiresCredential reflects mock, anonymous, and credentialed built-in routes. */
    @Test
    void requiresCredentialMatchesRouteAuthenticationContract() {
        OpenAiCompletionsProvider openAi = new OpenAiCompletionsProvider(
                transport, noCredentials, RetryPolicy.none());
        ModelRef mock = ModelRef.mock("m");
        ModelRef anonymous = ModelRef.openAi("m", server.url("/v1").toString()).withoutCredential();
        ModelRef credentialed = ModelRef.openAi("m");

        assertFalse(openAi.requiresCredential(null));
        assertFalse(openAi.requiresCredential(mock));
        assertFalse(openAi.requiresCredential(anonymous));
        assertTrue(openAi.requiresCredential(credentialed));

        ModelProvider customDefault = new ModelProvider() {
            @Override
            public String api() {
                return "custom";
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest req,
                    CancellationToken cancellation,
                    io.github.kongweiguang.ja.ai.stream.ModelEventSink sink) {
                throw new UnsupportedOperationException();
            }
        };
        assertFalse(customDefault.requiresCredential(credentialed));
        assertFalse(customDefault.requiresCredential(null));
    }

    /** Asserts an anonymous route request fails with INVALID_ARGUMENT without leaking secrets. */
    private void assertAnonymousRejected(
            AbstractStreamingProvider provider,
            CompletionRequest req,
            String secret) throws Exception {
        EventStream<AssistantMessageEvent, AssistantMessage> stream =
                provider.stream(req, CancellationToken.none());
        Collector collector = new Collector().attach(stream);
        ExecutionException failure = assertThrows(
                ExecutionException.class,
                () -> stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        collector.awaitTerminal();
        collector.close();

        JaException error = (JaException) failure.getCause();
        assertEquals(JaErrorCode.INVALID_ARGUMENT, error.errorCode());
        assertFalse(error.getMessage().contains(secret),
                "Secret leaked in error message: " + error.getMessage());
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
