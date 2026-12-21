/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.error.SensitiveDataSanitizer;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.stream.DefaultEventStream;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.MessageCodec;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionTree;
import io.github.kongweiguang.ja.agent.domain.session.StoredRun;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * Non-executing idempotent handle restoring one exact terminal run from its durable record.
 *
 * <p>Completed runs decode only the entry identified by {@link StoredRun#finalEntryId()} rather
 * than guessing the session's latest assistant message, preserving exact usage, turn count,
 * active duration, and outcome when a session has continued with later runs or branches.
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

    /** Rebuilds one terminal run exactly from its durable record. */
    RestoredAgentRun(AgentSession session, StoredRun storedRun) {
        this(resolveStored(session, storedRun));
    }

    /** Legacy constructor restoring either a completed run or an explicit unknown-outcome failure. */
    RestoredAgentRun(AgentSession session, String runId, boolean completed) {
        this(resolveLegacy(session, runId, completed));
    }

    /** Assigns fields from one fully built terminal snapshot and completes the replay stream. */
    private RestoredAgentRun(Resolved resolved) {
        this.sessionId = resolved.result().sessionId();
        this.runId = resolved.result().runId();
        this.state = resolved.result().state();
        events.complete(resolved.event(), resolved.result());
    }

    /** Creates an explicit B0400 unknown-outcome failure without guessing any completion state. */
    static RestoredAgentRun unknownOutcome(AgentSession session, String runId, String reason) {
        return new RestoredAgentRun(resolveUnknown(session.sessionId(), runId, reason));
    }

    /** Reconstructs a terminal run's result and terminal event from durable state. */
    private static Resolved resolveStored(AgentSession session, StoredRun storedRun) {
        if (storedRun == null) {
            throw JaException.invalidArgument("storedRun is required");
        }
        String sessionId = session.sessionId();
        String runId = storedRun.runId();
        RunState state = storedRun.state();
        if (state == RunState.COMPLETED) {
            if (storedRun.finalEntryId() == null || storedRun.finalEntryId().isBlank()) {
                throw JaException.internalError(
                        "Stored completed run '" + runId + "' has no finalEntryId", null);
            }
            SessionTree tree = session.tree();
            SessionEntry entry = tree.findEntry(storedRun.finalEntryId())
                    .orElseThrow(() -> JaException.internalError(
                            "Stored run '" + runId + "' final entry not found: "
                                    + storedRun.finalEntryId(),
                            null));
            Message decoded = MessageCodec.fromJson(entry.payload(), session.attachmentResolver());
            if (!(decoded instanceof AssistantMessage finalMessage)) {
                throw JaException.internalError(
                        "Stored run '" + runId + "' final entry is not an assistant message",
                        null);
            }
            AgentResult result = new AgentResult(
                    sessionId,
                    runId,
                    RunState.COMPLETED,
                    finalMessage,
                    List.of(),
                    storedRun.totalUsage(),
                    storedRun.turns(),
                    storedRun.activeDuration(),
                    null);
            return new Resolved(result, new AgentEvent.RunCompleted(sessionId, runId, result));
        }
        if (state == RunState.FAILED || state == RunState.CANCELLED) {
            String errorMessage = storedRun.errorMessage();
            AgentResult result = new AgentResult(
                    sessionId,
                    runId,
                    state,
                    null,
                    List.of(),
                    storedRun.totalUsage(),
                    storedRun.turns(),
                    storedRun.activeDuration(),
                    errorMessage);
            JaException error = buildFailureException(storedRun);
            return new Resolved(result, new AgentEvent.RunFailed(sessionId, runId, error, state));
        }
        throw JaException.internalError(
                "Stored run '" + runId + "' is not terminal: " + state, null);
    }

    /** Builds a structured failure exception preserving the persisted code and safe message. */
    private static JaException buildFailureException(StoredRun storedRun) {
        String rawMessage = storedRun.errorMessage();
        String message = rawMessage == null || rawMessage.isBlank()
                ? (storedRun.state() == RunState.CANCELLED
                        ? "Agent run was cancelled"
                        : "Agent run failed")
                : SensitiveDataSanitizer.sanitizeDiagnostic(rawMessage, 1_024);
        if (storedRun.state() == RunState.CANCELLED) {
            return JaException.cancelled(message);
        }
        JaErrorCode code = resolveErrorCode(storedRun.errorCode());
        if (code == null) {
            return JaException.internalError(message, null);
        }
        return new JaException(code, false, null, null, message, null);
    }

    /** Maps one persisted wire error code back to its enum without dynamic class loading. */
    private static JaErrorCode resolveErrorCode(String wireCode) {
        if (wireCode == null || wireCode.isBlank()) {
            return null;
        }
        for (JaErrorCode candidate : JaErrorCode.values()) {
            if (candidate.code().equals(wireCode)) {
                return candidate;
            }
        }
        return null;
    }

    /** Builds an explicit unknown-outcome terminal failure for a legacy or lost run marker. */
    private static Resolved resolveUnknown(String sessionId, String runId, String reason) {
        String message = reason == null || reason.isBlank() ? UNKNOWN_OUTCOME : reason;
        message = SensitiveDataSanitizer.sanitizeDiagnostic(message, 1_024);
        AgentResult result = new AgentResult(
                sessionId,
                runId,
                RunState.FAILED,
                null,
                List.of(),
                Usage.ZERO,
                0,
                Duration.ZERO,
                message);
        JaException error = JaException.runOutcomeUnknown(message);
        return new Resolved(
                result,
                new AgentEvent.RunFailed(sessionId, runId, error, RunState.FAILED));
    }

    /**
     * Preserves the legacy constructor contract while preferring exact durable records whenever a
     * stored run exists for the requested identity.
     */
    private static Resolved resolveLegacy(AgentSession session, String runId, boolean completed) {
        if (!completed) {
            return resolveUnknown(session.sessionId(), runId, UNKNOWN_OUTCOME);
        }
        Optional<StoredRun> stored = session.store().findRun(session.key(), runId);
        if (stored.isPresent()) {
            return resolveStored(session, stored.get());
        }
        String sessionId = session.sessionId();
        List<Message> messages = new io.github.kongweiguang.ja.agent.domain.context.ContextProjection()
                .project(session.tree());
        AssistantMessage finalMessage = null;
        for (Message message : messages) {
            if (message instanceof AssistantMessage assistant) {
                finalMessage = assistant;
            }
        }
        AgentResult result = new AgentResult(
                sessionId,
                runId,
                RunState.COMPLETED,
                finalMessage,
                List.of(),
                Usage.ZERO,
                0,
                Duration.ZERO,
                null);
        return new Resolved(
                result,
                new AgentEvent.RunCompleted(sessionId, runId, result));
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

    /** Returns the restored terminal state. */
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

    /** Immutable restored result paired with its terminal event. */
    private record Resolved(AgentResult result, AgentEvent event) {
    }
}
