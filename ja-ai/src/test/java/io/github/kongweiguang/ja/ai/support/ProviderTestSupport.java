/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.support;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.json.JsonCodec;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.CompatibilityProfile;
import io.github.kongweiguang.ja.ai.domain.model.ModelApi;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.ai.domain.spi.CredentialResolver;
import io.github.kongweiguang.ja.ai.domain.spi.Credentials;
import io.github.kongweiguang.ja.ai.domain.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.domain.stream.EventStream;
import io.github.kongweiguang.ja.ai.domain.stream.EventSubscriber;
import io.github.kongweiguang.ja.ai.domain.stream.SequencedEvent;
import io.github.kongweiguang.ja.ai.infrastructure.json.JacksonJsonCodec;
import java.net.URI;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;

/**
 * Shared deterministic fixtures and terminal-aware event collection for provider tests.
 *
 * @author kongweiguang
 */
public final class ProviderTestSupport {
    /** Shared thread-safe codec. */
    public static final JsonCodec CODEC = new JacksonJsonCodec();
    /** Fixed non-production credential. */
    public static final CredentialResolver CREDENTIALS = Credentials.fixed("test-key");

    /** Prevents instantiation. */
    private ProviderTestSupport() {
    }

    /** Creates a completions model pointing at the supplied local server. */
    public static ModelRef completions(ModelRef model, MockWebServer server) {
        return model.withEndpoint(uri(server, "/v1/chat/completions"));
    }

    /** Creates a completions model with standard compatibility. */
    public static ModelRef completions(MockWebServer server) {
        return completions(uri(server, "/v1/chat/completions"));
    }

    /** Creates a completions model with standard compatibility at an explicit endpoint. */
    public static ModelRef completions(URI endpoint) {
        return model(ModelApi.OPENAI_COMPLETIONS, endpoint);
    }

    /** Creates a responses model pointing at the supplied local server. */
    public static ModelRef responses(MockWebServer server) {
        return responses(uri(server, "/v1/responses"));
    }

    /** Creates a responses model with standard compatibility at an explicit endpoint. */
    public static ModelRef responses(URI endpoint) {
        return model(ModelApi.OPENAI_RESPONSES, endpoint);
    }

    /** Creates an Anthropic model pointing at the supplied local server. */
    public static ModelRef anthropic(MockWebServer server) {
        return anthropic(uri(server, "/v1/messages"));
    }

    /** Creates an Anthropic model with standard compatibility at an explicit endpoint. */
    public static ModelRef anthropic(URI endpoint) {
        return model(ModelApi.ANTHROPIC_MESSAGES, endpoint);
    }

    /** Creates a standard-compatibility test model for one local endpoint. */
    private static ModelRef model(String api, URI endpoint) {
        return new ModelRef(
                "test", "test-model", api, endpoint, "test-key", CompatibilityProfile.standard());
    }

    /** Creates a basic request with system, user, and one tool schema. */
    public static CompletionRequest request(ModelRef model) {
        return CompletionRequest.builder()
                .model(model)
                .systemPrompt("Be concise")
                .addMessage(UserMessage.text("Hello"))
                .addTool(new ToolDefinition("weather", "Gets weather", JsonObject.builder()
                        .put("type", "object")
                        .build()))
                .build();
    }

    /** Takes one local request with a bounded wait. */
    public static RecordedRequest takeRequest(MockWebServer server) throws InterruptedException {
        RecordedRequest request = server.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull(request, "Expected a local HTTP request");
        return request;
    }

    /** Converts a local HttpUrl to a JDK URI without adding a checked fixture exception. */
    private static URI uri(MockWebServer server, String path) {
        return URI.create(server.url(path).toString());
    }

    /** Wraps one JSON payload as an SSE data frame. */
    public static String sse(String json) {
        return "data: " + json + "\n\n";
    }

    /**
     * Terminal-aware collector which avoids racing the stream result against virtual-thread callbacks.
     *
     * @author kongweiguang
     */
    public static final class Collector implements EventSubscriber<AssistantMessageEvent>, AutoCloseable {
        private final List<SequencedEvent<AssistantMessageEvent>> events = new CopyOnWriteArrayList<>();
        private final CountDownLatch terminal = new CountDownLatch(1);
        private volatile Throwable error;
        private AutoCloseable subscription;

        /** Attaches this collector to a stream and retains the unsubscribe handle. */
        public Collector attach(EventStream<AssistantMessageEvent, ?> stream) {
            subscription = stream.subscribe(this);
            return this;
        }

        /** Records events in sequence order. */
        @Override
        public void onEvent(SequencedEvent<AssistantMessageEvent> event) {
            events.add(event);
        }

        /** Records terminal failure and releases awaiters. */
        @Override
        public void onError(Throwable error) {
            this.error = error;
            terminal.countDown();
        }

        /** Releases awaiters on normal completion. */
        @Override
        public void onComplete() {
            terminal.countDown();
        }

        /** Waits until terminal callback delivery, not merely result completion. */
        public Collector awaitTerminal() throws InterruptedException {
            assertTrue(terminal.await(5, TimeUnit.SECONDS), "Timed out waiting for terminal callback");
            return this;
        }

        /** Returns an immutable event snapshot. */
        public List<SequencedEvent<AssistantMessageEvent>> events() {
            return List.copyOf(events);
        }

        /** Returns payloads without envelopes. */
        public List<AssistantMessageEvent> payloads() {
            return events.stream().map(SequencedEvent::event).toList();
        }

        /** Returns the terminal callback failure, if any. */
        public Throwable error() {
            return error;
        }

        /** Unsubscribes without affecting other collectors. */
        @Override
        public void close() throws Exception {
            if (subscription != null) {
                subscription.close();
            }
        }
    }
}
