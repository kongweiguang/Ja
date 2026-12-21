/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent;

import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.agent.application.AgentRuntime;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import java.util.Objects;

/**
 * Minimal top-level facade for a five-line agent quickstart and one-shot local or remote chats.
 *
 * @author kongweiguang
 */
public final class Ja {
    /** Prevents instantiation of this facade holder. */
    private Ja() {
    }

    /** Returns the full runtime builder for composition without hidden global state. */
    public static AgentRuntime.Builder agent() {
        return AgentRuntime.builder();
    }

    /** Runs one prompt in an isolated session and closes the runtime after its terminal result. */
    public static AgentResult quickChat(ModelRef model, String prompt) {
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(prompt, "prompt");
        try (AgentRuntime runtime = agent().model(model).build()) {
            AgentRun run = runtime.openSession().prompt(prompt);
            return run.result().toCompletableFuture().join();
        }
    }
}
