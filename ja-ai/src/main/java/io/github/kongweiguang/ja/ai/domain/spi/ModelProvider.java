/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.spi;

import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.domain.stream.EventStream;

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

    /**
     * Returns the capabilities this provider can support for the supplied route.
     *
     * <p>The default delegates to the model reference so providers without protocol-specific
     * tightening inherit the caller's declaration; a null reference exposes only text support.
     */
    default ModelCapabilities capabilities(ModelRef model) {
        return model == null ? ModelCapabilities.textOnly() : model.capabilities();
    }

    /** Starts one asynchronous streaming completion. */
    EventStream<AssistantMessageEvent, AssistantMessage> stream(
            CompletionRequest request, CancellationToken cancellation);
}
