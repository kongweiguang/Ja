/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.provider.google;

import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.CODEC;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.CREDENTIALS;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.sse;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.takeRequest;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JsonArray;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.json.JsonString;
import io.github.kongweiguang.ja.ai.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.model.ModelApi;
import io.github.kongweiguang.ja.ai.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.ResponseFormat;
import io.github.kongweiguang.ja.ai.model.StopReason;
import io.github.kongweiguang.ja.ai.model.ThinkingContent;
import io.github.kongweiguang.ja.ai.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.model.ToolCall;
import io.github.kongweiguang.ja.ai.model.ToolChoice;
import io.github.kongweiguang.ja.ai.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.model.UserMessage;
import io.github.kongweiguang.ja.ai.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.spi.ProviderRegistry;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * MockWebServer integration tests for native Google Gemini SSE streaming, tool calling, schemas,
 * headers, finish reasons, context overflow classification, and cancellation.
 *
 * @author kongweiguang
 */
class GoogleGeminiProviderTest {
    private MockWebServer server;
    private OkHttpTransport transport;
    private GoogleGeminiProvider provider;

    /** Starts an isolated local Gemini SSE endpoint. */
    @BeforeEach
    void setUp() throws Exception {
        server = new MockWebServer();
        server.start();
        transport = new OkHttpTransport();
        provider = new GoogleGeminiProvider(transport, CODEC, CREDENTIALS, RetryPolicy.none());
    }

    /** Releases local client and server resources. */
    @AfterEach
    void tearDown() throws Exception {
        transport.close();
        server.shutdown();
    }

    /** Verifies default registry resolution routes native Gemini models to {@link GoogleGeminiProvider}. */
    @Test
    void registeredInDefaultProviderRegistry() {
        ProviderRegistry registry = ProviderRegistry.createDefault(transport, CODEC, CREDENTIALS, RetryPolicy.none());
        ModelRef model = ModelRef.gemini("gemini-2.5-flash", baseUri());
        ModelProvider resolved = registry.resolve(model);

        assertInstanceOf(GoogleGeminiProvider.class, resolved);
        assertEquals(ModelApi.GOOGLE_GEMINI, resolved.api());
        assertTrue(resolved.supports(model));
        assertFalse(resolved.supports(ModelRef.openAi("gpt-4.1")));
    }

    /** Verifies thinking deltas, text streaming, full usageMetadata, header auth, and systemInstruction parts. */
    @Test
    void streamsThinkingTextUsageAndHeaderAuth() throws Exception {
        enqueueSse(""
                + sse("{\"responseId\":\"resp-1\",\"candidates\":[{\"content\":{\"role\":\"model\","
                        + "\"parts\":[{\"thought\":true,\"text\":\"Plan \"}]}}]}")
                + sse("{\"candidates\":[{\"content\":{\"role\":\"model\","
                        + "\"parts\":[{\"thought\":true,\"text\":\"step\",\"thoughtSignature\":\"sig-g1\"},"
                        + "{\"text\":\"Hello \"}]}}]}")
                + sse("{\"candidates\":[{\"content\":{\"role\":\"model\","
                        + "\"parts\":[{\"text\":\"world\"}]},\"finishReason\":\"STOP\"}],"
                        + "\"usageMetadata\":{\"promptTokenCount\":100,\"candidatesTokenCount\":20,"
                        + "\"cachedContentTokenCount\":40,\"thoughtsTokenCount\":15,\"totalTokenCount\":135}}"));

        ModelRef model = ModelRef.gemini("gemini-2.5-pro", baseUri())
                .withCredentialId("GEMINI_API_KEY");
        CompletionRequest req = CompletionRequest.builder()
                .model(model)
                .systemPrompt("Stable instructions")
                .dynamicContextPrompt("Current date: 2026-12-22")
                .thinkingLevel(ThinkingLevel.LOW)
                .temperature(0.25)
                .maxTokens(512)
                .addMessage(UserMessage.text("Hi"))
                .build();

        EventStream<AssistantMessageEvent, AssistantMessage> stream =
                provider.stream(req, CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        AssistantMessage message = stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        collector.awaitTerminal();

        assertEquals("resp-1", message.responseId());
        assertEquals("Plan step", message.thinking());
        ThinkingContent thinking = assertInstanceOf(ThinkingContent.class, message.content().get(0));
        assertEquals("sig-g1", thinking.thinkingSignature());
        assertEquals("Hello world", message.text());
        assertEquals(StopReason.STOP, message.stopReason());
        assertEquals(100L, message.usage().inputTokens());
        assertEquals(20L, message.usage().outputTokens());
        assertEquals(40L, message.usage().cacheReadTokens());
        assertEquals(0L, message.usage().cacheWriteTokens());
        assertEquals(15L, message.usage().reasoningTokens());
        assertEquals(135L, message.usage().totalTokens());

        RecordedRequest recorded = takeRequest(server);
        assertEquals("test-key", recorded.getHeader("x-goog-api-key"));
        String path = recorded.getPath();
        assertNotNull(path);
        assertTrue(path.endsWith("/v1beta/models/gemini-2.5-pro:streamGenerateContent?alt=sse"),
                "Unexpected path: " + path);
        assertFalse(path.contains("key="), "API key must never appear in query string: " + path);
        assertFalse(path.contains("test-key"), "API key value must never appear in URL: " + path);
        assertFalse(path.contains("?alt=sse?alt=sse"), "Must not duplicate alt=sse");

        JsonObject body = CODEC.parseObject(recorded.getBody().readUtf8());
        assertFalse(body.containsKey("stream_options"));
        JsonArray systemParts = body.getObject("systemInstruction").getArray("parts");
        assertEquals(2, systemParts.size());
        assertEquals("Stable instructions", ((JsonObject) systemParts.get(0)).getString("text"));
        assertEquals("Current date: 2026-12-22", ((JsonObject) systemParts.get(1)).getString("text"));
        JsonObject generationConfig = body.getObject("generationConfig");
        assertEquals(Integer.valueOf(512), generationConfig.getInt("maxOutputTokens"));
        assertEquals(Integer.valueOf(2_048), generationConfig.getObject("thinkingConfig").getInt("thinkingBudget"));
        collector.close();
    }

    /** Verifies missing functionCall IDs receive deterministic synthetic IDs and replay as functionResponse. */
    @Test
    void handlesFunctionCallSyntheticIdsAndRoundTripResponse() throws Exception {
        enqueueSse(sse("{\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":["
                + "{\"functionCall\":{\"name\":\"get_weather\",\"args\":{\"city\":\"Tokyo\"}}},"
                + "{\"functionCall\":{\"id\":\"srv-2\",\"name\":\"get_time\",\"args\":{\"tz\":\"JST\"}}}"
                + "]},\"finishReason\":\"STOP\"}],\"usageMetadata\":{\"promptTokenCount\":12,"
                + "\"candidatesTokenCount\":8,\"totalTokenCount\":20}}"));

        ModelRef model = ModelRef.gemini("gemini-2.5-flash", baseUri())
                .withCredentialId("GEMINI_API_KEY");
        ToolDefinition weatherTool = new ToolDefinition(
                "get_weather",
                "Gets weather",
                JsonObject.builder()
                        .put("$schema", "https://json-schema.org/draft/2020-12/schema")
                        .put("type", "object")
                        .put("additionalProperties", false)
                        .put("properties", JsonObject.builder()
                                .put("city", JsonObject.builder().put("type", "string").build())
                                .build())
                        .put("required", new JsonArray(List.of(new JsonString("city"))))
                        .build());

        CompletionRequest firstReq = CompletionRequest.builder()
                .model(model)
                .addTool(weatherTool)
                .toolChoice(ToolChoice.named("get_weather"))
                .addMessage(UserMessage.text("Weather in Tokyo?"))
                .build();

        EventStream<AssistantMessageEvent, AssistantMessage> firstStream =
                provider.stream(firstReq, CancellationToken.none());
        Collector firstCollector = new Collector().attach(firstStream);
        AssistantMessage firstMessage = firstStream.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        firstCollector.awaitTerminal();

        assertEquals(StopReason.TOOL_USE, firstMessage.stopReason());
        assertEquals(2, firstMessage.toolCalls().size());
        ToolCall firstCall = firstMessage.toolCalls().get(0);
        ToolCall secondCall = firstMessage.toolCalls().get(1);
        assertEquals("gemini-call-0", firstCall.id());
        assertEquals("get_weather", firstCall.name());
        assertEquals("Tokyo", firstCall.arguments().getString("city"));
        assertEquals("srv-2", secondCall.id());
        assertEquals("get_time", secondCall.name());

        RecordedRequest firstRecorded = takeRequest(server);
        JsonObject firstBody = CODEC.parseObject(firstRecorded.getBody().readUtf8());
        JsonObject decl = (JsonObject) ((JsonObject) firstBody.getArray("tools").get(0))
                .getArray("functionDeclarations").get(0);
        JsonObject params = decl.getObject("parameters");
        assertNull(params.get("$schema"));
        assertNull(params.get("additionalProperties"));
        assertEquals("object", params.getString("type"));
        JsonObject fnConfig = firstBody.getObject("toolConfig").getObject("functionCallingConfig");
        assertEquals("ANY", fnConfig.getString("mode"));
        assertEquals("get_weather", ((JsonString) fnConfig.getArray("allowedFunctionNames").get(0)).value());
        firstCollector.close();

        // Round-trip assistant functionCall + user functionResponse (one ok, one error).
        enqueueSse(sse("{\"candidates\":[{\"content\":{\"role\":\"model\","
                + "\"parts\":[{\"text\":\"Sunny in Tokyo.\"}]},\"finishReason\":\"STOP\"}]}"));
        CompletionRequest secondReq = CompletionRequest.builder()
                .model(model)
                .addMessage(UserMessage.text("Weather in Tokyo?"))
                .addMessage(firstMessage)
                .addMessage(ToolResultMessage.text(firstCall.id(), firstCall.name(), "22C Sunny"))
                .addMessage(ToolResultMessage.error(secondCall.id(), secondCall.name(), "timeout"))
                .build();

        EventStream<AssistantMessageEvent, AssistantMessage> secondStream =
                provider.stream(secondReq, CancellationToken.none());
        Collector secondCollector = new Collector().attach(secondStream);
        AssistantMessage secondMessage = secondStream.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        secondCollector.awaitTerminal();
        assertEquals("Sunny in Tokyo.", secondMessage.text());

        RecordedRequest secondRecorded = takeRequest(server);
        JsonObject secondBody = CODEC.parseObject(secondRecorded.getBody().readUtf8());
        JsonArray contents = secondBody.getArray("contents");
        assertEquals(4, contents.size());

        JsonObject modelContent = (JsonObject) contents.get(1);
        assertEquals("model", modelContent.getString("role"));
        JsonObject replayedCall = ((JsonObject) modelContent.getArray("parts").get(0)).getObject("functionCall");
        assertEquals("get_weather", replayedCall.getString("name"));
        assertEquals("Tokyo", replayedCall.getObject("args").getString("city"));

        JsonObject okContent = (JsonObject) contents.get(2);
        assertEquals("user", okContent.getString("role"));
        JsonObject okResponse = ((JsonObject) okContent.getArray("parts").get(0)).getObject("functionResponse");
        assertEquals("get_weather", okResponse.getString("name"));
        assertEquals("gemini-call-0", okResponse.getString("id"));
        assertEquals("22C Sunny", okResponse.getObject("response").getString("result"));

        JsonObject errContent = (JsonObject) contents.get(3);
        JsonObject errResponse = ((JsonObject) errContent.getArray("parts").get(0)).getObject("functionResponse");
        assertEquals("get_time", errResponse.getString("name"));
        assertEquals("timeout", errResponse.getObject("response").getString("error"));
        secondCollector.close();
    }

    /** Verifies native JSON Schema maps to {@code responseMimeType} and sanitized {@code responseSchema}. */
    @Test
    void encodesNativeJsonSchemaInGenerationConfig() throws Exception {
        enqueueSse(sse("{\"candidates\":[{\"content\":{\"role\":\"model\","
                + "\"parts\":[{\"text\":\"{\\\"ok\\\":true}\"}]},\"finishReason\":\"STOP\"}]}"));

        JsonObject schema = JsonObject.builder()
                .put("$schema", "https://json-schema.org/draft/2020-12/schema")
                .put("type", "object")
                .put("additionalProperties", false)
                .put("properties", JsonObject.builder()
                        .put("ok", JsonObject.builder().put("type", "boolean").build())
                        .build())
                .build();

        ModelRef model = ModelRef.gemini("gemini-2.5-flash", baseUri())
                .withCapabilities(ModelCapabilities.geminiOfficialDefaults())
                .withCredentialId("GEMINI_API_KEY");
        CompletionRequest req = CompletionRequest.builder()
                .model(model)
                .responseFormat(new ResponseFormat("status_check", schema, true))
                .addMessage(UserMessage.text("Return status"))
                .build();

        EventStream<AssistantMessageEvent, AssistantMessage> stream =
                provider.stream(req, CancellationToken.none());
        Collector collector = new Collector().attach(stream);
        AssistantMessage message = stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        collector.awaitTerminal();

        assertEquals("{\"ok\":true}", message.text());
        RecordedRequest recorded = takeRequest(server);
        JsonObject body = CODEC.parseObject(recorded.getBody().readUtf8());
        JsonObject generationConfig = body.getObject("generationConfig");
        assertEquals("application/json", generationConfig.getString("responseMimeType"));
        JsonObject responseSchema = generationConfig.getObject("responseSchema");
        assertEquals("object", responseSchema.getString("type"));
        assertNull(responseSchema.get("$schema"));
        assertNull(responseSchema.get("additionalProperties"));
        collector.close();
    }

    /** Verifies {@code MAX_TOKENS} maps cleanly to {@link StopReason#LENGTH}. */
    @Test
    void mapsMaxTokensToLengthStopReason() throws Exception {
        enqueueSse(sse("{\"candidates\":[{\"content\":{\"role\":\"model\","
                + "\"parts\":[{\"text\":\"Partial\"}]},\"finishReason\":\"MAX_TOKENS\"}]}"));

        ModelRef model = ModelRef.gemini("gemini-2.5-flash", baseUri())
                .withCredentialId("GEMINI_API_KEY");
        EventStream<AssistantMessageEvent, AssistantMessage> stream =
                provider.stream(CompletionRequest.of(model, "Write essay"), CancellationToken.none());
        Collector collector = new Collector().attach(stream);
        AssistantMessage message = stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        collector.awaitTerminal();

        assertEquals(StopReason.LENGTH, message.stopReason());
        assertEquals("Partial", message.text());
        collector.close();
    }

    /** Verifies blocking finish reasons produce structured non-retryable provider errors. */
    @ParameterizedTest
    @ValueSource(strings = {"SAFETY", "RECITATION", "BLOCKLIST", "PROHIBITED_CONTENT", "MALFORMED_FUNCTION_CALL"})
    void blockingFinishReasonsFailWithStructuredError(String reason) throws Exception {
        enqueueSse(sse("{\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[]},"
                + "\"finishReason\":\"" + reason + "\"}]}"));

        ModelRef model = ModelRef.gemini("gemini-2.5-flash", baseUri())
                .withCredentialId("GEMINI_API_KEY");
        EventStream<AssistantMessageEvent, AssistantMessage> stream =
                provider.stream(CompletionRequest.of(model, "Hi"), CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        collector.awaitTerminal();

        JaException error = assertInstanceOf(JaException.class, failure.getCause());
        assertEquals(JaErrorCode.PROVIDER_ERROR, error.errorCode());
        assertFalse(error.retryable());
        assertTrue(error.getMessage().contains(reason), "Expected finishReason in: " + error.getMessage());
        AssistantMessageEvent.Error terminal = assertInstanceOf(
                AssistantMessageEvent.Error.class,
                collector.payloads().get(collector.payloads().size() - 1));
        assertEquals(StopReason.ERROR, terminal.reason());
        collector.close();
    }

    /** Verifies HTTP 400 context overflow payloads classify as {@link JaErrorCode#CONTEXT_LENGTH_EXCEEDED}. */
    @Test
    void classifiesHttp400ContextOverflow() throws Exception {
        server.enqueue(new MockResponse()
                .setResponseCode(400)
                .setHeader("Content-Type", "application/json")
                .setBody("{\"error\":{\"code\":400,"
                        + "\"message\":\"The input token count exceeds the maximum number of tokens allowed 1048576.\","
                        + "\"status\":\"INVALID_ARGUMENT\"}}"));

        ModelRef model = ModelRef.gemini("gemini-2.5-flash", baseUri())
                .withCredentialId("GEMINI_API_KEY");
        EventStream<AssistantMessageEvent, AssistantMessage> stream =
                provider.stream(CompletionRequest.of(model, "Huge prompt"), CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        collector.awaitTerminal();

        JaException error = assertInstanceOf(JaException.class, failure.getCause());
        assertEquals(JaErrorCode.CONTEXT_LENGTH_EXCEEDED, error.errorCode());
        assertEquals("C0212", error.code());
        assertEquals(Integer.valueOf(400), error.httpStatus());
        assertFalse(error.retryable());
        collector.close();
    }

    /** Verifies external cancellation aborts an open Gemini SSE stream promptly with CANCELLED/ABORTED. */
    @Test
    void cancellationInterruptsOpenSseStream() throws Exception {
        String payload = sse("{\"candidates\":[{\"content\":{\"role\":\"model\","
                + "\"parts\":[{\"text\":\"streaming\"}]}}]}");
        try (StreamingSseServer openServer = new StreamingSseServer(payload);
             CancellationTokenSource cancellation = new CancellationTokenSource();
             Collector collector = new Collector()) {
            ModelRef model = ModelRef.gemini(
                    "gemini-2.5-flash",
                    openServer.uri("/v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=sse"))
                    .withCredentialId("GEMINI_API_KEY");
            EventStream<AssistantMessageEvent, AssistantMessage> stream =
                    provider.stream(CompletionRequest.of(model, "Stream"), cancellation);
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
            cancellation.cancel("user-cancel");
            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            collector.awaitTerminal();

            assertTrue(elapsedMillis < 3_000L, "Cancellation took " + elapsedMillis + "ms");
            JaException error = assertInstanceOf(JaException.class, failure.getCause());
            assertEquals(JaErrorCode.CANCELLED, error.errorCode());
            AssistantMessageEvent.Error terminal = assertInstanceOf(
                    AssistantMessageEvent.Error.class,
                    collector.payloads().get(collector.payloads().size() - 1));
            assertEquals(StopReason.ABORTED, terminal.reason());
            openServer.verifyNoServerFailure();
        }
    }

    /** Verifies premature EOF without finishReason fails with C0200 and invalidates any emitted tool calls. */
    @Test
    void prematureEofWithoutFinishReasonFailsWithProtocolErrorAndNoExecutableToolCalls() throws Exception {
        enqueueSse(sse("{\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":["
                + "{\"text\":\"Working...\"},"
                + "{\"thoughtSignature\":\"sig-partial\",\"functionCall\":"
                + "{\"name\":\"delete_file\",\"args\":{\"path\":\"/tmp/a\"}}}"
                + "]}}]}"));

        ModelRef model = ModelRef.gemini("gemini-2.5-flash", baseUri())
                .withCredentialId("GEMINI_API_KEY");
        EventStream<AssistantMessageEvent, AssistantMessage> stream =
                provider.stream(CompletionRequest.of(model, "Delete"), CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        collector.awaitTerminal();

        JaException error = assertInstanceOf(JaException.class, failure.getCause());
        assertEquals(JaErrorCode.PROTOCOL_ERROR, error.errorCode());
        assertEquals("C0200", error.code());
        assertFalse(error.retryable());

        AssistantMessageEvent.Error terminal = assertInstanceOf(
                AssistantMessageEvent.Error.class,
                collector.payloads().get(collector.payloads().size() - 1));
        assertEquals(StopReason.ERROR, terminal.reason());
        assertFalse(terminal.errorMessage().toolCalls().isEmpty());
        assertTrue(terminal.errorMessage().toolCalls().stream().allMatch(ToolCall::hasArgumentsError),
                "Premature EOF must never leave executable tool calls");
        collector.close();
    }

    /** Verifies FINISH_REASON_UNSPECIFIED alone is rejected as a missing terminal finishReason. */
    @Test
    void unspecifiedFinishReasonWithoutTerminalMarkerFailsWithProtocolError() throws Exception {
        enqueueSse(sse("{\"candidates\":[{\"content\":{\"role\":\"model\","
                + "\"parts\":[{\"text\":\"Partial\"}]},\"finishReason\":\"FINISH_REASON_UNSPECIFIED\"}]}"));

        ModelRef model = ModelRef.gemini("gemini-2.5-flash", baseUri())
                .withCredentialId("GEMINI_API_KEY");
        EventStream<AssistantMessageEvent, AssistantMessage> stream =
                provider.stream(CompletionRequest.of(model, "Hi"), CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        collector.awaitTerminal();

        JaException error = assertInstanceOf(JaException.class, failure.getCause());
        assertEquals(JaErrorCode.PROTOCOL_ERROR, error.errorCode());
        assertEquals("C0200", error.code());
        collector.close();
    }

    /** Verifies functionCall thoughtSignature is captured, redacted in toString, and replayed next turn. */
    @Test
    void capturesAndReplaysFunctionCallThoughtSignature() throws Exception {
        String sig = "opaque-fc-sig-9f8e7d";
        enqueueSse(sse("{\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":["
                + "{\"thoughtSignature\":\"" + sig + "\",\"functionCall\":"
                + "{\"id\":\"fc-1\",\"name\":\"lookup\",\"args\":{\"id\":\"42\"}}},"
                + "{\"functionCall\":{\"id\":\"fc-2\",\"name\":\"ping\",\"args\":{}}}"
                + "]},\"finishReason\":\"STOP\"}]}"));

        ModelRef model = ModelRef.gemini("gemini-2.5-pro", baseUri())
                .withCredentialId("GEMINI_API_KEY");
        EventStream<AssistantMessageEvent, AssistantMessage> firstStream =
                provider.stream(CompletionRequest.of(model, "Lookup 42"), CancellationToken.none());
        Collector firstCollector = new Collector().attach(firstStream);
        AssistantMessage firstMessage = firstStream.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        firstCollector.awaitTerminal();
        takeRequest(server);

        ToolCall signedCall = firstMessage.toolCalls().get(0);
        ToolCall unsignedCall = firstMessage.toolCalls().get(1);
        assertEquals(sig, signedCall.thoughtSignature());
        assertFalse(signedCall.toString().contains(sig));
        assertNull(unsignedCall.thoughtSignature());
        for (AssistantMessageEvent event : firstCollector.payloads()) {
            if (event instanceof AssistantMessageEvent.ToolCallStart start) {
                assertFalse(start.toolCallId().contains(sig));
                assertFalse(start.toolName().contains(sig));
            } else if (event instanceof AssistantMessageEvent.ToolCallDelta delta) {
                assertFalse(delta.delta().contains(sig));
            }
        }
        firstCollector.close();

        // Replay turn 2 and verify thoughtSignature is sent on the signed part only.
        enqueueSse(sse("{\"candidates\":[{\"content\":{\"role\":\"model\","
                + "\"parts\":[{\"text\":\"Done\"}]},\"finishReason\":\"STOP\"}]}"));
        CompletionRequest secondReq = CompletionRequest.builder()
                .model(model)
                .addMessage(UserMessage.text("Lookup 42"))
                .addMessage(firstMessage)
                .addMessage(ToolResultMessage.text("fc-1", "lookup", "ok"))
                .addMessage(ToolResultMessage.text("fc-2", "ping", "pong"))
                .build();
        EventStream<AssistantMessageEvent, AssistantMessage> secondStream =
                provider.stream(secondReq, CancellationToken.none());
        Collector secondCollector = new Collector().attach(secondStream);
        secondStream.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        secondCollector.awaitTerminal();

        RecordedRequest secondRecorded = takeRequest(server);
        JsonObject secondBody = CODEC.parseObject(secondRecorded.getBody().readUtf8());
        JsonArray modelParts = ((JsonObject) secondBody.getArray("contents").get(1)).getArray("parts");
        JsonObject signedPart = (JsonObject) modelParts.get(0);
        JsonObject unsignedPart = (JsonObject) modelParts.get(1);
        assertEquals(sig, signedPart.getString("thoughtSignature"));
        assertNull(unsignedPart.get("thoughtSignature"));
        secondCollector.close();
    }

    /** Returns the MockWebServer base URI for Gemini v1beta routes. */
    private URI baseUri() {
        return URI.create(server.url("/v1beta").toString());
    }

    /** Enqueues one local SSE response. */
    private void enqueueSse(String body) {
        server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(body));
    }
}
