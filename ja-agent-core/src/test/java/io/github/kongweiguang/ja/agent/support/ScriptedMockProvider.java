/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.support;

import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.model.ModelApi;
import io.github.kongweiguang.ja.ai.model.Usage;
import io.github.kongweiguang.ja.ai.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.stream.EventStream;
import io.github.kongweiguang.ja.ai.stream.ModelEventSink;
import io.github.kongweiguang.ja.ai.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.provider.MockModelProvider;
import java.time.Duration;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Request-scoped MockModelProvider scripts for deterministic multi-turn tests without network access.
 *
 * @author kongweiguang
 */
public final class ScriptedMockProvider implements ModelProvider {
    private final Queue<MockModelProvider> scripts = new ConcurrentLinkedQueue<>();

    /** Creates an empty script which returns empty assistant responses when exhausted. */
    public ScriptedMockProvider() {
    }

    /** Adds one request script containing a single text response. */
    public ScriptedMockProvider enqueueText(String... chunks) {
        return enqueue(new MockModelProvider().enqueueText(chunks));
    }

    /** Adds one request script containing a tool call. */
    public ScriptedMockProvider enqueueToolCall(String id, String name, JsonObject arguments) {
        return enqueue(new MockModelProvider().enqueueToolCall(id, name, arguments));
    }

    /** Adds one request script containing an invalid tool call. */
    public ScriptedMockProvider enqueueInvalidToolCall(String id, String name, String error) {
        return enqueue(new MockModelProvider().enqueueInvalidToolCall(id, name, error));
    }

    /** Adds one request script containing a cancellation-responsive delay. */
    public ScriptedMockProvider enqueueDelay(Duration delay) {
        return enqueue(new MockModelProvider().enqueueDelay(delay));
    }

    /** Adds one request script containing a provider error. */
    public ScriptedMockProvider enqueueError(JaException error) {
        return enqueue(new MockModelProvider().enqueueError(error));
    }

    /** Adds one request script containing explicit usage. */
    public ScriptedMockProvider enqueueUsage(Usage usage) {
        return enqueue(new MockModelProvider().enqueueUsage(usage));
    }

    /** Adds one fully customized request-scoped mock script. */
    public ScriptedMockProvider enqueue(MockModelProvider provider) {
        scripts.add(Objects.requireNonNull(provider, "provider"));
        return this;
    }

    /** Returns the mock protocol identifier. */
    @Override
    public String api() {
        return ModelApi.MOCK;
    }

    /** Delegates each request to a different mock so scripts map to turns rather than content blocks. */
    @Override
    public EventStream<AssistantMessageEvent, AssistantMessage> stream(
            CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
        MockModelProvider script = scripts.poll();
        if (script == null) {
            script = new MockModelProvider();
        }
        return script.stream(request, cancellation, sink);
    }
}
