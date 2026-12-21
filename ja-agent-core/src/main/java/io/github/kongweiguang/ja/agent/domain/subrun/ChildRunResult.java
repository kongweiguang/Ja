/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.subrun;

import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import java.time.Duration;
import java.util.Objects;

/**
 * Terminal outcome of one child run without exposing its full conversation history to the parent.
 *
 * @author kongweiguang
 * @param childSessionKey child session identity including tenant and user partitions
 * @param parentRunId parent run which spawned the child
 * @param childRunId unique child run identity
 * @param state terminal or observed run state
 * @param finalMessage final assistant message, if the child produced one
 * @param totalUsage accumulated token usage across all child turns
 * @param turns number of completed turns, never negative
 * @param duration elapsed child run duration
 * @param errorMessage safe failure description, if any
 */
public record ChildRunResult(
        SessionKey childSessionKey,
        String parentRunId,
        String childRunId,
        RunState state,
        AssistantMessage finalMessage,
        Usage totalUsage,
        int turns,
        Duration duration,
        String errorMessage) {
    /** Validates required identity and accounting fields while allowing absent message and error. */
    public ChildRunResult {
        Objects.requireNonNull(childSessionKey, "childSessionKey");
        if (parentRunId == null || parentRunId.isBlank()) {
            throw JaException.invalidArgument("parentRunId cannot be blank");
        }
        if (childRunId == null || childRunId.isBlank()) {
            throw JaException.invalidArgument("childRunId cannot be blank");
        }
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(totalUsage, "totalUsage");
        if (turns < 0) {
            throw JaException.invalidArgument("turns cannot be negative");
        }
        Objects.requireNonNull(duration, "duration");
    }
}
