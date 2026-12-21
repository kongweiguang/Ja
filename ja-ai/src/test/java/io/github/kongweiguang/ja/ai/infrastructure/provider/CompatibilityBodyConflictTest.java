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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonNumber;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.AttachmentLimits;
import io.github.kongweiguang.ja.ai.domain.model.CompatibilityProfile;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.MediaModality;
import io.github.kongweiguang.ja.ai.domain.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.domain.model.ResponseFormat;
import io.github.kongweiguang.ja.ai.domain.spi.RetryPolicy;
import io.github.kongweiguang.ja.ai.domain.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.domain.stream.EventStream;
import io.github.kongweiguang.ja.ai.infrastructure.http.OkHttpTransport;
import io.github.kongweiguang.ja.ai.support.ProviderTestSupport.Collector;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Verifies CompatibilityProfile extraBody cannot overwrite protected protocol or format fields.
 *
 * @author kongweiguang
 */
class CompatibilityBodyConflictTest {
    private MockWebServer server;
    private OkHttpTransport transport;
    private OpenAiCompletionsProvider completionsProvider;
    private OpenAiResponsesProvider responsesProvider;
    private AnthropicMessagesProvider anthropicProvider;

    /** Starts an isolated local server and providers for each test. */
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

    /** Verifies every protected top-level protocol field fails before any HTTP call. */
    @Test
    void protectedTopLevelFieldsAreRejectedOnCompletions() throws Exception {
        for (String field : List.of(
                "model",
                "messages",
                "input",
                "tools",
                "tool_choice",
                "response_format",
                "stream")) {
            CompatibilityProfile profile = CompatibilityProfile.builder()
                    .extraBodyParam(field, "conflict")
                    .build();
            CompletionRequest request = request(
                    completions(server).withCompatibility(profile));
            assertConflict(completionsProvider, request, field);
        }
    }

    /** Verifies protected protocol fields are rejected consistently by all three providers. */
    @Test
    void protectedFieldsAreRejectedAcrossProviders() throws Exception {
        CompatibilityProfile profile = CompatibilityProfile.builder()
                .extraBodyParam("response_format", "conflict")
                .build();
        assertConflict(
                completionsProvider,
                request(completions(server).withCompatibility(profile)),
                "response_format");
        assertConflict(
                responsesProvider,
                request(responses(server).withCompatibility(profile)),
                "response_format");
        assertConflict(
                anthropicProvider,
                request(anthropic(server).withCompatibility(profile)),
                "response_format");
    }

    /** Verifies nested format fields are protected even when no response format was requested. */
    @Test
    void nestedFormatFieldsAreProtected() throws Exception {
        CompatibilityProfile textConflict = CompatibilityProfile.builder()
                .extraBodyParam("text", Map.of("format", Map.of("type", "json_schema")))
                .build();
        assertConflict(
                completionsProvider,
                request(completions(server).withCompatibility(textConflict)),
                "text.format");
        assertConflict(
                responsesProvider,
                request(responses(server).withCompatibility(textConflict)),
                "text.format");

        CompatibilityProfile outputConfigConflict = CompatibilityProfile.builder()
                .extraBodyParam(
                        "output_config", Map.of("format", Map.of("type", "json_schema")))
                .build();
        assertConflict(
                anthropicProvider,
                request(anthropic(server).withCompatibility(outputConfigConflict)),
                "output_config.format");
    }

    /** Verifies an unformatted extension cannot clobber a framework-populated format container. */
    @Test
    void extraTextOrOutputConfigCannotClobberExistingFormatContainer() throws Exception {
        ResponseFormat format = new ResponseFormat("report_v1", objectSchema(), true);
        CompatibilityProfile textProfile = CompatibilityProfile.builder()
                .extraBodyParam("text", Map.of("verbosity", "low"))
                .build();
        CompletionRequest responsesRequest = CompletionRequest.Builder.from(request(
                        responses(server).withCompatibility(textProfile)))
                .responseFormat(format)
                .build();
        assertConflict(responsesProvider, responsesRequest, "text.format");

        CompatibilityProfile outputConfigProfile = CompatibilityProfile.builder()
                .extraBodyParam("output_config", Map.of("unexpected", true))
                .build();
        CompletionRequest anthropicRequest = CompletionRequest.Builder.from(request(
                        anthropic(server)
                                .withCapabilities(nativeSchemaCapabilities())
                                .withCompatibility(outputConfigProfile)))
                .responseFormat(format)
                .build();
        assertConflict(anthropicProvider, anthropicRequest, "output_config.format");
    }

    /** Verifies unrelated compatibility body parameters still merge into the real request. */
    @Test
    void nonConflictingExtrasStillMergeIntoCompletionsBody() throws Exception {
        CompatibilityProfile profile = CompatibilityProfile.builder()
                .extraBodyParam("seed", 42)
                .extraBodyParam("top_p", 0.9)
                .extraBodyParam("metadata", Map.of("trace", "abc"))
                .build();
        enqueueCompletionsSuccess();
        CompletionRequest request = request(
                completions(server).withCompatibility(profile));
        streamSucceeded(completionsProvider, request);

        JsonObject body = CODEC.parseObject(takeRequest(server).getBody().readUtf8());
        assertEquals(42, body.getInt("seed"));
        JsonNumber topP = (JsonNumber) body.get("top_p");
        assertEquals(0.9, topP.value().doubleValue(), 0.0001);
        assertEquals("abc", body.getObject("metadata").getString("trace"));
        assertEquals("test-model", body.getString("model"));
    }

    /** Verifies a text extension without the protected format key remains usable on Responses. */
    @Test
    void nonFormatTextExtensionIsAllowedOnResponses() throws Exception {
        CompatibilityProfile profile = CompatibilityProfile.builder()
                .extraBodyParam("text", Map.of("verbosity", "low"))
                .build();
        server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sse("{\"type\":\"response.completed\",\"response\":{\"id\":\"resp-1\"}}")));
        streamSucceeded(
                responsesProvider,
                request(responses(server).withCompatibility(profile)));

        JsonObject body = CODEC.parseObject(takeRequest(server).getBody().readUtf8());
        assertEquals("low", body.getObject("text").getString("verbosity"));
    }

    /** Streams a request and asserts the protected-field client error without HTTP traffic. */
    private void assertConflict(
            AbstractStreamingProvider provider,
            CompletionRequest request,
            String expectedField) throws Exception {
        EventStream<AssistantMessageEvent, AssistantMessage> stream =
                provider.stream(request, CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        collector.awaitTerminal();

        assertInstanceOf(JaException.class, failure.getCause());
        JaException error = (JaException) failure.getCause();
        assertEquals(JaErrorCode.INVALID_ARGUMENT, error.errorCode());
        assertEquals(
                "Compatibility extraBody conflicts with protected protocol field: " + expectedField,
                error.getMessage());
        assertEquals(0, server.getRequestCount());
        collector.close();
    }

    /** Completes a streaming request and waits for its terminal callbacks. */
    private static void streamSucceeded(
            AbstractStreamingProvider provider, CompletionRequest request) throws Exception {
        EventStream<AssistantMessageEvent, AssistantMessage> stream =
                provider.stream(request, CancellationToken.none());
        Collector collector = new Collector().attach(stream);
        stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        collector.awaitTerminal();
        collector.close();
    }

    /** Enqueues one successful chat-completions SSE response. */
    private void enqueueCompletionsSuccess() {
        server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sse("{\"choices\":[{\"delta\":{\"content\":\"ok\"},"
                        + "\"finish_reason\":\"stop\"}]}") + "data: [DONE]\n\n"));
    }

    /** Declares native schema support for Anthropic overwrite-protection tests. */
    private static ModelCapabilities nativeSchemaCapabilities() {
        return new ModelCapabilities(
                true,
                true,
                true,
                true,
                Set.of(
                        MediaModality.TEXT,
                        MediaModality.IMAGE,
                        MediaModality.PDF,
                        MediaModality.TEXT_DOCUMENT),
                AttachmentLimits.defaults().allowedMimeTypes(),
                AttachmentLimits.defaults());
    }

    /** Provides a representative strict object schema for structured-output request tests. */
    private static JsonObject objectSchema() {
        return JsonObject.builder()
                .put("type", "object")
                .put("properties", JsonObject.builder()
                        .put("title", JsonObject.builder().put("type", "string").build())
                        .build())
                .put("required", JsonArray.of(new JsonString("title")))
                .put("additionalProperties", false)
                .build();
    }
}
