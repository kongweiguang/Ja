/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.infrastructure.provider;

import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.CODEC;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.CREDENTIALS;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.responses;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.sse;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.takeRequest;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.domain.model.ResponseFormat;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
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
 * Verifies OpenAI Responses native JSON Schema wire encoding and capability preflight.
 *
 * @author kongweiguang
 */
class OpenAiResponsesStructuredOutputTest {
    private MockWebServer server;
    private OkHttpTransport transport;
    private OpenAiResponsesProvider provider;

    /** Starts an isolated local Responses endpoint for each test. */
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

    /** Verifies text.format json_schema is encoded in the Responses request body. */
    @Test
    void sendsNativeJsonSchemaTextFormat() throws Exception {
        server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sse("{\"type\":\"response.completed\",\"response\":{\"id\":\"resp-1\"}}")));
        JsonObject schema = objectSchema();
        CompletionRequest request = CompletionRequest.builder()
                .model(responses(server))
                .addMessage(UserMessage.text("Generate a report"))
                .responseFormat(new ResponseFormat("incident_report_v1", schema, true))
                .build();
        EventStream<AssistantMessageEvent, AssistantMessage> stream =
                provider.stream(request, CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        collector.awaitTerminal();

        RecordedRequest recorded = takeRequest(server);
        JsonObject body = CODEC.parseObject(recorded.getBody().readUtf8());
        JsonObject format = body.getObject("text").getObject("format");
        assertEquals("json_schema", format.getString("type"));
        assertEquals("incident_report_v1", format.getString("name"));
        assertEquals(true, format.getBoolean("strict"));
        assertEquals(schema, format.getObject("schema"));
        assertNull(body.get("tool_choice"));
        collector.close();
    }

    /** Verifies the Responses route rejects native schema when the model declaration disables it. */
    @Test
    void rejectsNativeJsonSchemaWhenEffectiveCapabilitiesDoNotSupportIt() throws Exception {
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                CompletionRequest.builder()
                        .model(responses(server).withCapabilities(ModelCapabilities.builderDefaults()))
                        .addMessage(UserMessage.text("Generate a report"))
                        .responseFormat(new ResponseFormat("incident_report_v1", objectSchema(), true))
                        .build(),
                CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        collector.awaitTerminal();

        assertEquals(JaErrorCode.INVALID_ARGUMENT, ((JaException) failure.getCause()).errorCode());
        assertEquals(0, server.getRequestCount());
        collector.close();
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
