/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.infrastructure.provider;

import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.CODEC;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.CREDENTIALS;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.anthropic;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.completions;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.responses;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.sse;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.takeRequest;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.AttachmentLimits;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.DocumentContent;
import io.github.kongweiguang.ja.ai.domain.model.ImageContent;
import io.github.kongweiguang.ja.ai.domain.model.MediaModality;
import io.github.kongweiguang.ja.ai.domain.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.ai.domain.spi.RetryPolicy;
import io.github.kongweiguang.ja.ai.domain.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.domain.stream.EventStream;
import io.github.kongweiguang.ja.ai.application.media.MediaTestFixtures;
import io.github.kongweiguang.ja.ai.infrastructure.http.OkHttpTransport;
import io.github.kongweiguang.ja.ai.support.ProviderTestSupport.Collector;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Verifies native image, PDF, and text-document request mappings plus protocol capability ceilings.
 *
 * @author kongweiguang
 */
class ProviderMultimodalTest {
    private static final String DOCUMENT_TEXT = "hello world";
    private static final String PDF_BASE64 = Base64.getEncoder()
            .encodeToString(MediaTestFixtures.minimalPdf());
    private static final String IMAGE_BASE64 = Base64.getEncoder()
            .encodeToString(MediaTestFixtures.png(2, 2));

    private MockWebServer server;
    private OkHttpTransport transport;

    /** Starts an isolated local server for each provider request test. */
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

    /** Verifies OpenAI chat completions encodes file, delimited text, and image blocks natively. */
    @Test
    void completionsEncodesPdfTextDocumentAndImage() throws Exception {
        OpenAiCompletionsProvider provider =
                new OpenAiCompletionsProvider(transport, CODEC, CREDENTIALS, RetryPolicy.none());
        server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sse("{\"choices\":[{\"delta\":{\"content\":\"ok\"},"
                        + "\"finish_reason\":\"stop\"}]}") + "data: [DONE]\n\n"));
        CompletionRequest request = multimodalRequest(
                completions(server).withCapabilities(fullCapabilities()));
        await(provider, request);

        JsonObject body = CODEC.parseObject(takeRequest(server).getBody().readUtf8());
        JsonArray blocks = userBlocks(body.getArray("messages").get(0));
        assertEquals(4, blocks.size());
        assertEquals("Analyze", ((JsonObject) blocks.get(0)).getString("text"));

        JsonObject file = (JsonObject) blocks.get(1);
        assertEquals("file", file.getString("type"));
        JsonObject filePayload = file.getObject("file");
        assertEquals("report.pdf", filePayload.getString("filename"));
        assertEquals(
                "data:application/pdf;base64," + pdfBase64(),
                filePayload.getString("file_data"));

        JsonObject documentText = (JsonObject) blocks.get(2);
        assertEquals("text", documentText.getString("type"));
        assertEquals(
                "<document filename=\"notes.txt\" mime=\"text/plain\">\n"
                        + DOCUMENT_TEXT + "\n</document>",
                documentText.getString("text"));

        JsonObject image = (JsonObject) blocks.get(3);
        assertEquals("image_url", image.getString("type"));
        assertEquals(
                "data:image/png;base64," + IMAGE_BASE64,
                image.getObject("image_url").getString("url"));
    }

    /** Verifies OpenAI Responses encodes input_file, delimited input_text, and input_image blocks. */
    @Test
    void responsesEncodesPdfTextDocumentAndImage() throws Exception {
        OpenAiResponsesProvider provider =
                new OpenAiResponsesProvider(transport, CODEC, CREDENTIALS, RetryPolicy.none());
        server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sse("{\"type\":\"response.completed\",\"response\":{\"id\":\"resp-1\"}}")));
        CompletionRequest request = multimodalRequest(
                responses(server).withCapabilities(fullCapabilities()));
        await(provider, request);

        JsonObject body = CODEC.parseObject(takeRequest(server).getBody().readUtf8());
        JsonObject userItem = (JsonObject) body.getArray("input").get(0);
        JsonArray blocks = userItem.getArray("content");
        assertEquals(4, blocks.size());
        JsonObject textBlock = (JsonObject) blocks.get(0);
        assertEquals("input_text", textBlock.getString("type"));
        assertEquals("Analyze", textBlock.getString("text"));

        JsonObject file = (JsonObject) blocks.get(1);
        assertEquals("input_file", file.getString("type"));
        assertEquals("report.pdf", file.getString("filename"));
        assertEquals(
                "data:application/pdf;base64," + pdfBase64(),
                file.getString("file_data"));

        JsonObject documentText = (JsonObject) blocks.get(2);
        assertEquals("input_text", documentText.getString("type"));
        assertEquals(
                "<document filename=\"notes.txt\" mime=\"text/plain\">\n"
                        + DOCUMENT_TEXT + "\n</document>",
                documentText.getString("text"));

        JsonObject image = (JsonObject) blocks.get(3);
        assertEquals("input_image", image.getString("type"));
        assertEquals(
                "data:image/png;base64," + IMAGE_BASE64,
                image.getString("image_url"));
    }

    /** Verifies Anthropic encodes base64 PDF, native text document, and base64 image blocks. */
    @Test
    void anthropicEncodesPdfTextDocumentAndImage() throws Exception {
        AnthropicMessagesProvider provider =
                new AnthropicMessagesProvider(transport, CODEC, CREDENTIALS, RetryPolicy.none());
        server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(""
                        + sse("{\"type\":\"message_start\",\"message\":{\"id\":\"msg-1\",\"usage\":{}}}")
                        + sse("{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},"
                                + "\"usage\":{}}")
                        + sse("{\"type\":\"message_stop\"}")));
        CompletionRequest request = multimodalRequest(
                anthropic(server).withCapabilities(fullCapabilities()));
        await(provider, request);

        JsonObject body = CODEC.parseObject(takeRequest(server).getBody().readUtf8());
        JsonArray blocks = userBlocks(body.getArray("messages").get(0));
        assertEquals(4, blocks.size());
        JsonObject textBlock = (JsonObject) blocks.get(0);
        assertEquals("text", textBlock.getString("type"));
        assertEquals("Analyze", textBlock.getString("text"));

        JsonObject pdf = (JsonObject) blocks.get(1);
        assertEquals("document", pdf.getString("type"));
        assertEquals("report.pdf", pdf.getString("title"));
        JsonObject pdfSource = pdf.getObject("source");
        assertEquals("base64", pdfSource.getString("type"));
        assertEquals("application/pdf", pdfSource.getString("media_type"));
        assertEquals(pdfBase64(), pdfSource.getString("data"));

        JsonObject document = (JsonObject) blocks.get(2);
        assertEquals("document", document.getString("type"));
        assertEquals("notes.txt", document.getString("title"));
        JsonObject textSource = document.getObject("source");
        assertEquals("text", textSource.getString("type"));
        assertEquals("text/plain", textSource.getString("media_type"));
        assertEquals(DOCUMENT_TEXT, textSource.getString("data"));

        JsonObject image = (JsonObject) blocks.get(3);
        assertEquals("image", image.getString("type"));
        JsonObject imageSource = image.getObject("source");
        assertEquals("base64", imageSource.getString("type"));
        assertEquals("image/png", imageSource.getString("media_type"));
        assertEquals(IMAGE_BASE64, imageSource.getString("data"));
    }

    /** Verifies provider ceilings narrow model declarations and never expand conservative routes. */
    @Test
    void protocolCapabilitiesIntersectModelDeclarations() {
        OpenAiCompletionsProvider completionsProvider =
                new OpenAiCompletionsProvider(transport, CODEC, CREDENTIALS, RetryPolicy.none());
        OpenAiResponsesProvider responsesProvider =
                new OpenAiResponsesProvider(transport, CODEC, CREDENTIALS, RetryPolicy.none());
        AnthropicMessagesProvider anthropicProvider =
                new AnthropicMessagesProvider(transport, CODEC, CREDENTIALS, RetryPolicy.none());
        MockModelProvider mockProvider = new MockModelProvider(CODEC);

        ModelCapabilities openAi =
                completionsProvider.capabilities(ModelRef.openAi("gpt-test"));
        assertTrue(openAi.tools());
        assertTrue(openAi.nativeJsonSchema());
        assertTrue(openAi.nativeJsonSchemaWithTools());
        assertTrue(openAi.namedToolChoice());
        assertTrue(openAi.supportsModality(MediaModality.IMAGE));
        assertTrue(openAi.supportsModality(MediaModality.PDF));
        assertFalse(openAi.supportsModality(MediaModality.TEXT_DOCUMENT));
        assertTrue(openAi.supportsMimeType("image/png"));
        assertTrue(openAi.supportsMimeType("application/pdf"));
        assertFalse(openAi.supportsMimeType("text/plain"));

        ModelCapabilities conservative = completionsProvider.capabilities(
                ModelRef.openAiCompatible("vendor", "model", "http://localhost", "credential"));
        assertFalse(conservative.nativeJsonSchema());
        assertEquals(Set.of(MediaModality.TEXT), conservative.inputModalities());
        assertEquals(Set.of(), conservative.allowedMimeTypes());

        ModelCapabilities responses =
                responsesProvider.capabilities(ModelRef.openAiResponses("gpt-test"));
        assertTrue(responses.nativeJsonSchema());
        assertTrue(responses.nativeJsonSchemaWithTools());
        assertTrue(responses.supportsModality(MediaModality.PDF));
        assertFalse(responses.supportsModality(MediaModality.TEXT_DOCUMENT));

        ModelCapabilities anthropic =
                anthropicProvider.capabilities(ModelRef.anthropic("claude-test"));
        assertFalse(anthropic.nativeJsonSchema());
        assertTrue(anthropic.namedToolChoice());
        assertTrue(anthropic.supportsModality(MediaModality.TEXT_DOCUMENT));
        assertTrue(anthropic.supportsMimeType("text/markdown"));
        assertTrue(anthropicProvider
                .capabilities(ModelRef.anthropic("claude-test").withCapabilities(fullCapabilities()))
                .nativeJsonSchema());

        ModelRef mockModel = ModelRef.mock("mock-test");
        assertEquals(mockModel.capabilities(), mockProvider.capabilities(mockModel));
        assertEquals(ModelCapabilities.textOnly(), mockProvider.capabilities(null));
    }

    /** Verifies direct provider calls reject forged media before any HTTP request is attempted. */
    @Test
    void rejectsForgedAttachmentContentBeforeAnyHttpRequest() throws Exception {
        OpenAiCompletionsProvider provider =
                new OpenAiCompletionsProvider(transport, CODEC, CREDENTIALS, RetryPolicy.none());
        byte[] headerOnlyPng = Arrays.copyOf(MediaTestFixtures.png(2, 2), 29);
        CompletionRequest request = CompletionRequest.builder()
                .model(completions(server).withCapabilities(fullCapabilities()))
                .addMessage(new UserMessage(List.of(
                        new ImageContent(
                                Base64.getEncoder().encodeToString(headerOnlyPng),
                                "image/png"))))
                .build();
        EventStream<AssistantMessageEvent, AssistantMessage> stream =
                provider.stream(request, CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        ExecutionException failure = org.junit.jupiter.api.Assertions.assertThrows(
                ExecutionException.class,
                () -> stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        collector.awaitTerminal();

        JaException error = (JaException) failure.getCause();
        assertEquals(JaErrorCode.INVALID_ATTACHMENT, error.errorCode());
        assertEquals(0, server.getRequestCount());
        collector.close();
    }

    /** Builds one user message carrying text, PDF, text document, and image blocks in order. */
    private static CompletionRequest multimodalRequest(ModelRef model) {
        return CompletionRequest.builder()
                .model(model)
                .addMessage(new UserMessage(List.of(
                        TextContent.of("Analyze"),
                        new DocumentContent(pdfBase64(), "application/pdf", "report.pdf"),
                        new DocumentContent(
                                Base64.getEncoder().encodeToString(
                                        DOCUMENT_TEXT.getBytes(StandardCharsets.UTF_8)),
                                "text/plain",
                                "notes.txt"),
                        new ImageContent(IMAGE_BASE64, "image/png"))))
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

    /** Returns the base64 encoding of the structurally valid PDF fixture. */
    private static String pdfBase64() {
        return PDF_BASE64;
    }

    /** Extracts the user content array from a JSON message object. */
    private static JsonArray userBlocks(io.github.kongweiguang.ja.ai.domain.json.JsonValue message) {
        return ((JsonObject) message).getArray("content");
    }

    /** Waits for a streamed request to finish so its HTTP request can be inspected. */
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
