/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.spi;

import static io.github.kongweiguang.ja.ai.support.ProviderTestSupport.CREDENTIALS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.http.OkHttpTransportOptions;
import io.github.kongweiguang.ja.ai.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.model.CompatibilityProfile;
import io.github.kongweiguang.ja.ai.model.ModelApi;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.StopReason;
import io.github.kongweiguang.ja.ai.model.Usage;
import io.github.kongweiguang.ja.ai.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.stream.DefaultEventStream;
import io.github.kongweiguang.ja.ai.stream.EventStream;
import io.github.kongweiguang.ja.ai.stream.ModelEventSink;
import io.github.kongweiguang.ja.ai.provider.AnthropicMessagesProvider;
import io.github.kongweiguang.ja.ai.provider.MockModelProvider;
import io.github.kongweiguang.ja.ai.provider.OpenAiCompletionsProvider;
import io.github.kongweiguang.ja.ai.provider.OpenAiResponsesProvider;
import io.github.kongweiguang.ja.ai.provider.ProviderRegistryFactory;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;

/**
 * Verifies open provider extension, strategy-based routing, precedence, and built-in composition.
 *
 * @author kongweiguang
 */
class ProviderRegistryTest {
    /** Verifies a new protocol works through registration alone, without registry modification. */
    @Test
    void routesCustomProviderByApi() {
        ProviderRegistry registry = new ProviderRegistry();
        CustomProvider custom = new CustomProvider("custom-api");
        registry.register(custom);

        assertSame(custom, registry.resolve(model("custom-api")));
        assertEquals(1, registry.providers().size());
    }

    /** Verifies the newest matching extension wins deterministically. */
    @Test
    void newestMatchingProviderWins() {
        ProviderRegistry registry = new ProviderRegistry();
        CustomProvider first = new CustomProvider("custom-api");
        CustomProvider second = new CustomProvider("custom-api");
        registry.register(first).register(second);

        assertSame(second, registry.resolve(model("custom-api")));
    }

    /** Verifies supports remains an open strategy rather than being locked to api equality. */
    @Test
    void supportsCanExtendRoutingBeyondApiEquality() {
        ProviderRegistry registry = new ProviderRegistry();
        CustomProvider custom = new CustomProvider("base-api") {
            @Override
            public boolean supports(ModelRef model) {
                return "special-provider".equals(model.provider());
            }
        };
        registry.register(custom);
        ModelRef model = new ModelRef(
                "special-provider",
                "model",
                "another-api",
                URI.create("http://localhost/custom"),
                null,
                CompatibilityProfile.standard());

        assertSame(custom, registry.resolve(model));
    }

    /** Verifies missing routes use the stable system error code. */
    @Test
    void missingProviderHasStableErrorCode() {
        ProviderRegistry registry = new ProviderRegistry();

        JaException error = assertThrows(JaException.class, () -> registry.resolve(model("missing")));

        assertEquals(JaErrorCode.PROVIDER_NOT_FOUND, error.errorCode());
        assertEquals("B0300", error.code());
    }

    /** Verifies the composition root registers every built-in protocol and the mock. */
    @Test
    void defaultFactoryRegistersBuiltInProviders() {
        ProviderRegistry registry = ProviderRegistryFactory.createDefault(
                new OkHttpClient(), CREDENTIALS, RetryPolicy.none());

        assertInstanceOf(OpenAiCompletionsProvider.class, registry.resolve(ModelRef.openAi("model")));
        assertInstanceOf(OpenAiResponsesProvider.class, registry.resolve(ModelRef.openAiResponses("model")));
        assertInstanceOf(AnthropicMessagesProvider.class, registry.resolve(ModelRef.anthropic("model")));
        assertInstanceOf(io.github.kongweiguang.ja.ai.provider.google.GoogleGeminiProvider.class,
                registry.resolve(ModelRef.gemini("model")));
        assertInstanceOf(MockModelProvider.class, registry.resolve(ModelRef.mock("model")));
        assertEquals(5, registry.providers().size());
    }

    /** Verifies domain-facing defaults use ServiceLoader without vendor types in the registry API. */
    @Test
    void domainFactoryLoadsInfrastructureComposition() {
        try (ProviderRegistry registry = ProviderRegistry.createDefault(CREDENTIALS)) {
            assertInstanceOf(OpenAiCompletionsProvider.class, registry.resolve(ModelRef.openAi("model")));
            assertInstanceOf(io.github.kongweiguang.ja.ai.provider.google.GoogleGeminiProvider.class,
                    registry.resolve(ModelRef.gemini("model")));
            assertInstanceOf(MockModelProvider.class, registry.resolve(ModelRef.mock("model")));
            assertEquals(5, registry.providers().size());
        }
    }

    /** Verifies custom transport options factory builds a closeable registry and closes owned resources once. */
    @Test
    void defaultFactoryWithTransportOptionsAndOwnedResourceClose() {
        OkHttpTransportOptions options = OkHttpTransportOptions.builder()
                .maxRequests(32)
                .maxRequestsPerHost(16)
                .maxIdleConnections(8)
                .build();
        AtomicInteger closedCount = new AtomicInteger();
        ProviderRegistry registry = ProviderRegistry.createDefault(CREDENTIALS, options);
        registry.ownResource(closedCount::incrementAndGet);

        assertEquals(5, registry.providers().size());
        registry.close();
        registry.close();

        assertEquals(1, closedCount.get());
    }

    /** Creates a model reference for routing tests. */
    private static ModelRef model(String api) {
        return new ModelRef(
                "test",
                "model",
                api,
                URI.create("http://localhost/custom"),
                null,
                CompatibilityProfile.standard());
    }

    /**
     * Minimal real custom provider used to prove third-party extension without production changes.
     *
     * @author kongweiguang
     */
    private static class CustomProvider implements ModelProvider {
        private final String api;

        /** Creates a custom route identifier. */
        CustomProvider(String api) {
            this.api = api;
        }

        /** Returns the custom route. */
        @Override
        public String api() {
            return api;
        }

        /** Returns a real empty successful stream for extension smoke tests. */
        @Override
        public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
            DefaultEventStream<AssistantMessageEvent, AssistantMessage> stream = new DefaultEventStream<>();
            AssistantMessage message = new AssistantMessage(
                    List.of(),
                    request.model().api(),
                    request.model().provider(),
                    request.model().model(),
                    null,
                    Usage.ZERO,
                    StopReason.STOP,
                    null,
                    Instant.now(),
                    Duration.ZERO);
            AssistantMessageEvent.Done done = new AssistantMessageEvent.Done(StopReason.STOP, message);
            sink.accept(done);
            stream.complete(done, message);
            return stream;
        }
    }
}
