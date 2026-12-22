/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.support;

import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.model.ModelApi;
import io.github.kongweiguang.ja.ai.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.stream.EventStream;
import io.github.kongweiguang.ja.ai.stream.ModelEventSink;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Routes one shared runtime's mock scripts by explicit session metadata for concurrency isolation tests.
 *
 * @author kongweiguang
 */
public final class RoutingMockProvider implements ModelProvider {
    private final Map<String, ScriptedMockProvider> providers = new ConcurrentHashMap<>();

    /** Creates an empty session router. */
    public RoutingMockProvider() {
    }

    /** Registers the independent request scripts for one known session id. */
    public RoutingMockProvider register(String sessionId, ScriptedMockProvider provider) {
        providers.put(sessionId, Objects.requireNonNull(provider, "provider"));
        return this;
    }

    /** Returns the shared mock protocol identifier. */
    @Override
    public String api() {
        return ModelApi.MOCK;
    }

    /** Selects scripts using request metadata assembled by RequestPlanner, never thread-local state. */
    @Override
    public EventStream<AssistantMessageEvent, AssistantMessage> stream(
            CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
        Object sessionId = request.metadata().get("sessionId");
        ScriptedMockProvider provider = providers.get(sessionId);
        if (provider == null) {
            throw JaException.invalidArgument("No mock script registered for session: " + sessionId);
        }
        return provider.stream(request, cancellation, sink);
    }
}
