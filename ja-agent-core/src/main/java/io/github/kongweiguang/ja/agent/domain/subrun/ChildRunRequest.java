/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.subrun;

import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import java.util.Objects;

/**
 * Caller request describing one child run's initial task and whether it inherits parent context.
 *
 * @author kongweiguang
 * @param task required initial user task for the child run
 * @param backgroundSummary optional trimmed background summary; blank values normalize to null
 * @param inheritContext whether the child starts from a frozen snapshot of parent context
 */
public record ChildRunRequest(UserMessage task, String backgroundSummary, boolean inheritContext) {
    /** Requires a task and normalizes blank background text so callers cannot create empty hints. */
    public ChildRunRequest {
        Objects.requireNonNull(task, "task");
        if (backgroundSummary != null) {
            String trimmed = backgroundSummary.strip();
            backgroundSummary = trimmed.isEmpty() ? null : trimmed;
        }
    }

    /** Creates an inheriting child request from plain task text. */
    public static ChildRunRequest of(String task) {
        return new ChildRunRequest(UserMessage.text(Objects.requireNonNull(task, "task")), null, true);
    }

    /** Creates an inheriting child request from a prepared user message. */
    public static ChildRunRequest of(UserMessage task) {
        return new ChildRunRequest(task, null, true);
    }

    /** Creates a context-isolated child request from plain task text. */
    public static ChildRunRequest isolated(String task) {
        return new ChildRunRequest(UserMessage.text(Objects.requireNonNull(task, "task")), null, false);
    }
}
