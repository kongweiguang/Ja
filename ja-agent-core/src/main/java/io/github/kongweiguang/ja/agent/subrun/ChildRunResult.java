/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.subrun;

import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.model.Usage;
import java.util.Objects;

/**
 * Terminal outcome of one child run without exposing its full internal conversation history.
 *
 * @author kongweiguang
 * @param childRunKey child run identity including tenant, user, session, and run partitions
 * @param terminalState terminal or observed run state
 * @param summaryText optional summary or final text produced by the child run
 * @param value optional decoded structured value when governed by an output contract
 * @param usage accumulated token usage across all child turns, defaulting to {@link Usage#ZERO}
 * @param failure safe failure descriptor when the child did not complete normally
 * @param <T> decoded terminal output type
 */
public record ChildRunResult<T>(
        RunKey childRunKey,
        RunState terminalState,
        String summaryText,
        T value,
        Usage usage,
        JaException failure) {
    /** Validates identity and terminal state while defaulting absent usage to zero. */
    public ChildRunResult {
        Objects.requireNonNull(childRunKey, "childRunKey");
        Objects.requireNonNull(terminalState, "terminalState");
        usage = usage == null ? Usage.ZERO : usage;
    }

    /** Returns whether the child run reached {@link RunState#COMPLETED}. */
    public boolean isSucceeded() {
        return terminalState == RunState.COMPLETED;
    }
}
