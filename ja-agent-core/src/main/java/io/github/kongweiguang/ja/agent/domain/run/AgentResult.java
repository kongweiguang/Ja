/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.run;

import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * Terminal run outcome including the actual terminal state rather than hiding failures in exceptions only.
 *
 * @author kongweiguang
 * @param sessionId owning session
 * @param runId run identity
 * @param state terminal lifecycle state
 * @param finalMessage last complete assistant message, if one was produced
 * @param newMessages messages appended by this run in persistence order
 * @param totalUsage accumulated assistant usage
 * @param turns completed model turns
 * @param duration monotonic run duration
 * @param errorMessage safe terminal error, if any
 */
public record AgentResult(
        String sessionId,
        String runId,
        RunState state,
        AssistantMessage finalMessage,
        List<Message> newMessages,
        Usage totalUsage,
        int turns,
        Duration duration,
        String errorMessage) {
    /** Takes defensive snapshots and validates terminal accounting. */
    public AgentResult {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(newMessages, "newMessages");
        Objects.requireNonNull(totalUsage, "totalUsage");
        Objects.requireNonNull(duration, "duration");
        newMessages = List.copyOf(newMessages);
        if (!state.isTerminal()) {
            throw new IllegalArgumentException("AgentResult requires a terminal state");
        }
        if (turns < 0 || duration.isNegative()) {
            throw new IllegalArgumentException("turns and duration cannot be negative");
        }
    }

    /** Returns whether the run completed without cancellation or failure. */
    public boolean isSuccessful() {
        return state == RunState.COMPLETED;
    }
}
