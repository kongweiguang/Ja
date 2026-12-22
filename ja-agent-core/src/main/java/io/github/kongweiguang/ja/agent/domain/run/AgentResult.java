/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.run;

import io.github.kongweiguang.ja.agent.domain.governance.RunAccounting;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import java.time.Duration;
import java.util.Objects;

/**
 * Terminal run outcome preserving state, decoded value, accounting, and explicit failure metadata.
 *
 * @author kongweiguang
 * @param runKey tenant-scoped identity of the finished run
 * @param state terminal lifecycle state
 * @param finalMessage last complete assistant message, if one was produced
 * @param value decoded structured output value or text payload, if available
 * @param usage accumulated assistant token usage
 * @param accounting full resource and budget accounting snapshot
 * @param turnCount completed model turns
 * @param activeDuration active execution duration excluding suspended wait time
 * @param failure typed failure for failed or cancelled outcomes, if any
 * @param terminationReason safe diagnostic reason describing why the run stopped
 * @param <T> decoded terminal output type
 */
public record AgentResult<T>(
        RunKey runKey,
        RunState state,
        AssistantMessage finalMessage,
        T value,
        Usage usage,
        RunAccounting accounting,
        int turnCount,
        Duration activeDuration,
        JaException failure,
        String terminationReason) {
    /** Validates terminal lifecycle invariants and non-negative counters. */
    public AgentResult {
        Objects.requireNonNull(runKey, "runKey");
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(usage, "usage");
        Objects.requireNonNull(accounting, "accounting");
        Objects.requireNonNull(activeDuration, "activeDuration");
        if (!state.isTerminal()) {
            throw new IllegalArgumentException("AgentResult requires a terminal state: " + state);
        }
        if (turnCount < 0) {
            throw new IllegalArgumentException("turnCount cannot be negative");
        }
        if (activeDuration.isNegative()) {
            throw new IllegalArgumentException("activeDuration cannot be negative");
        }
    }

    /** Returns whether the run completed cleanly without an attached failure. */
    public boolean isSuccess() {
        return state == RunState.COMPLETED && failure == null;
    }

    /** Returns the owning session identifier. */
    public String sessionId() {
        return runKey.sessionId();
    }

    /** Returns the unique run identifier. */
    public String runId() {
        return runKey.runId();
    }
}
