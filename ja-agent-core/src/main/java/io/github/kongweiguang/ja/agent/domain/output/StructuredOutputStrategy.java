/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.output;

import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.ModelCapabilities;

/**
 * Strategy port for enforcing one structured-output contract across model turns.
 *
 * @author kongweiguang
 */
public interface StructuredOutputStrategy {
    /** Returns the explicit mode implemented by this strategy. */
    OutputStrategyMode mode();

    /** Returns whether the strategy can run against the supplied capabilities and tool availability. */
    boolean supports(ModelCapabilities capabilities, boolean hasBusinessTools);

    /** Returns a request adapted for the current structured-output attempt. */
    CompletionRequest prepare(CompletionRequest request, OutputContract<?> contract, OutputAttempt attempt);

    /** Extracts a business-tool, JSON, or invalid candidate from one assistant message. */
    OutputCandidate extract(AssistantMessage assistant, OutputContract<?> contract);
}
