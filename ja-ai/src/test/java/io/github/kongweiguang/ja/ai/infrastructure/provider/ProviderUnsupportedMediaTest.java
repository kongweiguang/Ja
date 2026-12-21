/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.infrastructure.provider;

import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.CODEC;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.CREDENTIALS;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.anthropic;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.completions;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.responses;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.AttachmentLimits;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.DocumentContent;
import io.github.kongweiguang.ja.ai.domain.model.ImageContent;
import io.github.kongweiguang.ja.ai.domain.model.MediaModality;
import io.github.kongweiguang.ja.ai.domain.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.ai.domain.spi.RetryPolicy;
import io.github.kongweiguang.ja.ai.domain.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.domain.stream.EventStream;
import io.github.kongweiguang.ja.ai.infrastructure.http.OkHttpTransport;
import io.github.kongweiguang.ja.ai.support.ProviderTestSupport.Collector;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Verifies unsupported attachments fail early with A0415, zero HTTP requests, and redacted errors.
 *
 * @author kongweiguang
 */
class ProviderUnsupportedMediaTest {
    private static final String SECRET_PAYLOAD = "c2VjcmV0LWF0dGFjaG1lbnQtYm9keS1zZWNyZXQ=";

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

    /** Verifies a text-only completions model rejects an image before any HTTP request. */
    @Test
    void completionsRejectsImageOnTextOnlyModel() throws Exception {
        assertUnsupportedMedia(
                completionsProvider,
                userRequest(completions(server), new ImageContent(SECRET_PAYLOAD, "image/png")),
                SECRET_PAYLOAD);
    }

    /** Verifies a text-only completions model rejects a PDF before any HTTP request. */
    @Test
    void completionsRejectsPdfOnTextOnlyModel() throws Exception {
        assertUnsupportedMedia(
                completionsProvider,
                userRequest(
                        completions(server),
                        new DocumentContent(SECRET_PAYLOAD, "application/pdf", "report.pdf")),
                SECRET_PAYLOAD);
    }

    /** Verifies modality support alone is insufficient when the MIME type is not allowed. */
    @Test
    void completionsRejectsTextDocumentWhenMimeTypeIsNotAllowed() throws Exception {
        ModelCapabilities capabilities = new ModelCapabilities(
                true,
                true,
                true,
                true,
                Set.of(MediaModality.TEXT, MediaModality.TEXT_DOCUMENT),
                Set.of("text/plain"),
                AttachmentLimits.defaults());
        ModelRef model = completions(server).withCapabilities(capabilities);
        assertUnsupportedMedia(
                completionsProvider,
                userRequest(model, new DocumentContent(SECRET_PAYLOAD, "text/csv", "rows.csv")),
                SECRET_PAYLOAD);
    }

    /** Verifies Responses rejects an unsupported image MIME type before any HTTP request. */
    @Test
    void responsesRejectsUnsupportedImageMimeType() throws Exception {
        assertUnsupportedMedia(
                responsesProvider,
                userRequest(
                        responses(server),
                        new ImageContent(SECRET_PAYLOAD, "image/svg+xml")),
                SECRET_PAYLOAD);
    }

    /** Verifies Responses rejects PDF when the model declaration is text only. */
    @Test
    void responsesRejectsPdfOnTextOnlyModel() throws Exception {
        ModelRef model = responses(server).withCapabilities(ModelCapabilities.builderDefaults());
        assertUnsupportedMedia(
                responsesProvider,
                userRequest(model, new DocumentContent(SECRET_PAYLOAD, "application/pdf", "report.pdf")),
                SECRET_PAYLOAD);
    }

    /** Verifies Anthropic rejects attachments when the model declares text-only input. */
    @Test
    void anthropicRejectsImageOnTextOnlyModel() throws Exception {
        ModelRef model = anthropic(server).withCapabilities(ModelCapabilities.builderDefaults());
        assertUnsupportedMedia(
                anthropicProvider,
                userRequest(model, new ImageContent(SECRET_PAYLOAD, "image/png")),
                SECRET_PAYLOAD);
    }

    /** Verifies tool-result attachments fail explicitly instead of being silently dropped as text. */
    @Test
    void toolResultAttachmentIsRejectedInsteadOfSilentlyDropped() throws Exception {
        ModelRef model = completions(server).withCapabilities(fullCapabilities());
        ToolResultMessage toolResult = new ToolResultMessage(
                "call-1",
                "lookup",
                List.of(
                        TextContent.of("plain text"),
                        new ImageContent(SECRET_PAYLOAD, "image/png")),
                false,
                Instant.now(),
                Duration.ZERO);
        CompletionRequest request = CompletionRequest.builder()
                .model(model)
                .addMessage(UserMessage.text("Run lookup"))
                .addMessage(toolResult)
                .build();

        JaException error = assertUnsupportedMedia(completionsProvider, request, SECRET_PAYLOAD);
        assertTrue(error.getMessage().contains("tool results"));
    }

    /** Streams the request, asserts A0415 with no HTTP traffic, and returns the safe exception. */
    private JaException assertUnsupportedMedia(
            AbstractStreamingProvider provider,
            CompletionRequest request,
            String secret) throws Exception {
        EventStream<AssistantMessageEvent, AssistantMessage> stream =
                provider.stream(request, CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        collector.awaitTerminal();

        assertInstanceOf(JaException.class, failure.getCause());
        JaException error = (JaException) failure.getCause();
        assertEquals(JaErrorCode.UNSUPPORTED_MEDIA, error.errorCode());
        assertEquals("A0415", error.code());
        assertFalse(error.getMessage().contains(secret));
        AssistantMessageEvent.Error terminal = (AssistantMessageEvent.Error) collector.payloads()
                .get(collector.payloads().size() - 1);
        assertEquals(JaErrorCode.UNSUPPORTED_MEDIA, terminal.cause().errorCode());
        assertFalse(terminal.errorMessage().errorMessage().contains(secret));
        assertEquals(0, server.getRequestCount());
        collector.close();
        return error;
    }

    /** Creates a request with one user message carrying the supplied content block. */
    private static CompletionRequest userRequest(ModelRef model, io.github.kongweiguang.ja.ai.domain.model.ContentBlock block) {
        return CompletionRequest.builder()
                .model(model)
                .addMessage(new UserMessage(List.of(block)))
                .build();
    }

    /** Declares every modality and MIME type supported by the protocol ceilings. */
    private static ModelCapabilities fullCapabilities() {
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
}
