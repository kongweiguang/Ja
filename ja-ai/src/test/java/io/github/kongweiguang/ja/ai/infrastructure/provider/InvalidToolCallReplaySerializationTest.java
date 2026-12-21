/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.infrastructure.provider;

import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.CODEC;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.CREDENTIALS;
import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.completions;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.StopReason;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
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
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * P1-01 provider-boundary guard verification: all three provider request mappers must reject a
 * raw unsanitized {@link ToolCall#invalid} at the direct provider boundary. The sanitization of
 * historical invalid calls is the responsibility of {@code ContextProjection} in
 * {@code ja-agent-core}, verified end-to-end by {@code InvalidToolCallProjectionWireTest}.
 *
 * <p>JA-HOLISTIC-R3 #5: the misleading manual-sanitization simulation tests were removed from
 * {@code ja-ai} — {@code ja-ai} cannot depend on {@code ja-agent-core}, so any projection
 * simulation here would be fake. Zero simulated-projection tests exist.
 *
 * @author kongweiguang
 */
class InvalidToolCallReplaySerializationTest {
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
     * Verifies the provider guard rejects a fresh/unprojected invalid tool call at the direct
     * provider boundary — ContextProjection is responsible for sanitizing history, not the
     * provider. A raw {@link ToolCall#invalid} must never reach the wire.
     */
    @Test
    void providerGuardStillRejectsFreshInvalidToolCall() throws Exception {
        ToolCall invalid = ToolCall.invalid("call-bad", "weather", "Malformed JSON object");
        AssistantMessage assistant = new AssistantMessage(
                List.of(invalid),
                "test",
                "test",
                "test-model",
                null,
                Usage.ZERO,
                StopReason.TOOL_USE,
                null,
                Instant.now(),
                Duration.ZERO);
        CompletionRequest request = CompletionRequest.builder()
                .model(completions(server))
                .addMessage(UserMessage.text("hi"))
                .addMessage(assistant)
                .build();

        OpenAiCompletionsProvider provider = new OpenAiCompletionsProvider(
                transport, CODEC, CREDENTIALS, RetryPolicy.none());
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request, CancellationToken.none());
        Collector collector = new Collector().attach(stream);

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        collector.awaitTerminal();

        assertTrue(failure.getCause() instanceof JaException);
        JaException error = (JaException) failure.getCause();
        assertEquals(JaErrorCode.INVALID_ARGUMENT, error.errorCode());
        assertTrue(error.getMessage().contains("Cannot replay invalid tool call arguments"));
        try {
            collector.close();
        } catch (Exception ignored) {
            // Best-effort cleanup.
        }
    }
}
