/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.context;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.ai.domain.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletionException;

/**
 * Model-backed summary strategy with an explicit provider port and deterministic empty-response fallback.
 *
 * @author kongweiguang
 */
public final class ModelSummaryGenerator implements SummaryGenerator {
    private final ModelProvider provider;
    private final ModelRef model;
    private final ThinkingLevel thinkingLevel;

    /** Creates a model-backed generator with explicit routing and reasoning policy. */
    public ModelSummaryGenerator(ModelProvider provider, ModelRef model, ThinkingLevel thinkingLevel) {
        this.provider = Objects.requireNonNull(provider, "provider");
        this.model = Objects.requireNonNull(model, "model");
        this.thinkingLevel = Objects.requireNonNull(thinkingLevel, "thinkingLevel");
    }

    /** Requests one bounded summarization completion and falls back only when its visible text is blank. */
    @Override
    public String summarize(List<Message> messages) {
        return summarize(messages, CancellationToken.none());
    }

    /** Uses the caller's cancellation token so abort also stops an in-flight summary request. */
    @Override
    public String summarize(List<Message> messages, CancellationToken cancellation) {
        Objects.requireNonNull(messages, "messages");
        Objects.requireNonNull(cancellation, "cancellation");
        CompletionRequest request = CompletionRequest.builder()
                .model(model)
                .systemPrompt("Summarize the conversation for continuation. Preserve tool-call outcomes and decisions.")
                .addMessage(UserMessage.text(DeterministicSummaryGenerator.render(messages)))
                .thinkingLevel(thinkingLevel)
                .build();
        try {
            AssistantMessage result = provider.stream(request, cancellation)
                    .result()
                    .toCompletableFuture()
                    .join();
            return result.text().isBlank()
                    ? SummaryGenerator.deterministic().summarize(messages)
                    : result.text();
        } catch (CompletionException error) {
            Throwable cause = error.getCause() == null ? error : error.getCause();
            if (cause instanceof JaException jaException) {
                throw jaException;
            }
            throw JaException.internalError("Model summary generation failed", cause);
        }
    }
}
