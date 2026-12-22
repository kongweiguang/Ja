/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent;

import io.github.kongweiguang.ja.agent.application.AgentRuntime;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import java.util.Objects;

/**
 * Minimal top-level facade for five-line agent composition and one-shot text chats without hidden
 * global state.
 *
 * @author kongweiguang
 */
public final class Ja {
    /** Prevents instantiation of this facade holder. */
    private Ja() {
    }

    /** Returns a fresh {@link AgentRuntime.Builder} for explicit runtime composition. */
    public static AgentRuntime.Builder agent() {
        return AgentRuntime.builder();
    }

    /**
     * Runs one plain-text prompt in an isolated session, closes the temporary runtime on exit, and
     * returns the assistant's visible text output.
     *
     * @param model model reference to invoke
     * @param prompt user prompt text
     * @return concatenated assistant response text
     * @throws JaException when the run terminates without succeeding
     */
    public static String quickChat(ModelRef model, String prompt) {
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(prompt, "prompt");
        try (AgentRuntime runtime = agent().model(model).build()) {
            AgentRun<String> run = runtime.openSession().prompt(prompt);
            AgentResult<String> result = run.result().toCompletableFuture().join();
            if (!result.isSuccess()) {
                if (result.failure() != null) {
                    throw result.failure();
                }
                String reason = result.terminationReason();
                throw JaException.internalError(
                        "Quick chat ended with state " + result.state()
                                + (reason == null || reason.isBlank() ? "" : ": " + reason),
                        null);
            }
            if (result.finalMessage() != null) {
                return result.finalMessage().text();
            }
            return result.value() == null ? "" : result.value();
        }
    }
}
