/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.stream.DefaultEventStream;
import io.github.kongweiguang.ja.agent.domain.context.ContextProjection;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import java.time.Duration;
import java.util.List;

/**
 * Non-executing idempotent handle which distinguishes a recorded success from an unknown old-run outcome.
 * Reconstructed handles leave original usage, turn, duration, and new-message accounting empty rather than
 * inventing metrics which were not persisted with the operation marker.
 *
 * @author kongweiguang
 */
final class RestoredAgentRun implements AgentRun {
    private static final String UNKNOWN_OUTCOME =
            "Run outcome is unknown after restart; the operation was not re-executed to preserve idempotency";

    private final String sessionId;
    private final String runId;
    private final RunState state;
    private final DefaultEventStream<AgentEvent, AgentResult> events = new DefaultEventStream<>();

    /** Rebuilds either a recorded successful result or an explicit unknown-outcome failure. */
    RestoredAgentRun(AgentSession session, String runId, boolean completed) {
        sessionId = session.sessionId();
        this.runId = runId;
        state = completed ? RunState.COMPLETED : RunState.FAILED;
        AgentResult result;
        AgentEvent terminalEvent;
        if (completed) {
            List<Message> messages = new ContextProjection().project(session.tree());
            AssistantMessage finalMessage = null;
            for (Message message : messages) {
                if (message instanceof AssistantMessage assistant) {
                    finalMessage = assistant;
                }
            }
            result = new AgentResult(
                    sessionId, runId, state, finalMessage, List.of(), Usage.ZERO, 0, Duration.ZERO, null);
            terminalEvent = new AgentEvent.RunCompleted(sessionId, runId, result);
        } else {
            JaException error = JaException.internalError(UNKNOWN_OUTCOME, null);
            result = new AgentResult(
                    sessionId,
                    runId,
                    state,
                    null,
                    List.of(),
                    Usage.ZERO,
                    0,
                    Duration.ZERO,
                    UNKNOWN_OUTCOME);
            terminalEvent = new AgentEvent.RunFailed(sessionId, runId, error, state);
        }
        events.complete(terminalEvent, result);
    }

    /** Returns the restored run identity. */
    @Override
    public String runId() {
        return runId;
    }

    /** Returns the restored session identity. */
    @Override
    public String sessionId() {
        return sessionId;
    }

    /** Returns the recorded success or explicit unknown-outcome failure. */
    @Override
    public RunState state() {
        return state;
    }

    /** Returns the already completed replay stream. */
    @Override
    public DefaultEventStream<AgentEvent, AgentResult> events() {
        return events;
    }

    /** A restored terminal run cannot be aborted or re-executed. */
    @Override
    public void abort(String reason) {
        // Terminal runs deliberately ignore cancellation.
    }
}
