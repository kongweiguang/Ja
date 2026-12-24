/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.spi;

import io.github.kongweiguang.ja.ai.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.stream.EventStream;
import io.github.kongweiguang.ja.ai.stream.ModelEventSink;
import java.util.Optional;

/**
 * Open strategy port for model protocols; new providers require no registry modification.
 *
 * @author kongweiguang
 */
public interface ModelProvider {
    /** Returns the primary protocol identifier handled by this provider. */
    String api();

    /** Returns whether this provider accepts the supplied model route. */
    default boolean supports(ModelRef model) {
        return api().equals(model.api());
    }

    /** Returns whether dispatching {@code model} requires a resolved credential. */
    default boolean requiresCredential(ModelRef model) {
        return false;
    }

    /**
     * Reports whether this concrete provider can resolve a non-blank credential for {@code model}
     * without exposing secret values.
     *
     * <p>Returns {@link Optional#empty()} when credential ownership is managed externally by the
     * caller/runtime rather than inside this provider implementation.
     */
    default Optional<Boolean> hasCredential(ModelRef model) {
        return Optional.empty();
    }

    /**
     * Returns the capabilities this provider can support for the supplied route.
     *
     * <p>The default delegates to the model reference so providers without protocol-specific
     * tightening inherit the caller's declaration; a null reference exposes only text support.
     */
    default ModelCapabilities capabilities(ModelRef model) {
        return model == null ? ModelCapabilities.textOnly() : model.capabilities();
    }

    /**
     * Starts one asynchronous streaming completion with a synchronous internal event sink.
     *
     * <p>Providers must invoke {@code sink.accept(event)} in exact emission order (including the
     * terminal event) before completing {@link EventStream#result()}, keeping core runtime state
     * decoupled from bounded external subscriber queues.
     */
    EventStream<AssistantMessageEvent, AssistantMessage> stream(
            CompletionRequest request, CancellationToken cancellation, ModelEventSink sink);

    /** Starts one asynchronous streaming completion without an internal event sink. */
    default EventStream<AssistantMessageEvent, AssistantMessage> stream(
            CompletionRequest request, CancellationToken cancellation) {
        return stream(request, cancellation, ModelEventSink.noop());
    }
}
