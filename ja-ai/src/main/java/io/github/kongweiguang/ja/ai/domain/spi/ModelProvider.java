/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.spi;

import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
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

    /** Starts one asynchronous streaming completion. */
    EventStream<AssistantMessageEvent, AssistantMessage> stream(
            CompletionRequest request, CancellationToken cancellation);
}
