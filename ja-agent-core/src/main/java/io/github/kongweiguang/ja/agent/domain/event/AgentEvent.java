/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.event;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchView;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalView;
import io.github.kongweiguang.ja.agent.domain.context.CompactionTrigger;
import io.github.kongweiguang.ja.agent.domain.context.ContextUsage;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.CompactionPayload;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * Sealed lifecycle event union for runs, turns, messages, tools, and compaction.
 *
 * @author kongweiguang
 */
public sealed interface AgentEvent permits
        AgentEvent.RunStarted,
        AgentEvent.TurnStarted,
        AgentEvent.MessageStart,
        AgentEvent.MessageDelta,
        AgentEvent.MessageEnd,
        AgentEvent.ToolExecutionStart,
        AgentEvent.ToolExecutionUpdate,
        AgentEvent.ToolExecutionEnd,
        AgentEvent.ContextUsageUpdated,
        AgentEvent.ContextCompactionStarted,
        AgentEvent.ContextCompacted,
        AgentEvent.ContextCompactionFailed,
        AgentEvent.TurnEnd,
        AgentEvent.RunCompleted,
        AgentEvent.RunFailed,
        AgentEvent.ApprovalRequested,
        AgentEvent.ApprovalResolved,
        AgentEvent.RunSuspended,
        AgentEvent.RunResumed,
        AgentEvent.ModelCallStarted,
        AgentEvent.ModelCallEnded,
        AgentEvent.OutputCorrectionRequested,
        AgentEvent.SubRunEnded {
    /** Validates shared correlation identities. */
    static void requireIds(String sessionId, String runId) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(runId, "runId");
    }

    /** Rejects null or blank required lifecycle text fields. */
    private static void requireNonBlank(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isBlank()) {
            throw new IllegalArgumentException(name + " cannot be blank");
        }
    }

    /** Run acceptance and execution start. */
    record RunStarted(String sessionId, String runId) implements AgentEvent {
        public RunStarted {
            requireIds(sessionId, runId);
        }
    }

    /** One-based model turn start. */
    record TurnStarted(String sessionId, String runId, int turnIndex) implements AgentEvent {
        public TurnStarted {
            requireIds(sessionId, runId);
            if (turnIndex <= 0) {
                throw new IllegalArgumentException("turnIndex must be positive");
            }
        }
    }

    /** Initial or partial assistant/user message start. */
    record MessageStart(String sessionId, String runId, Message message) implements AgentEvent {
        public MessageStart {
            requireIds(sessionId, runId);
            Objects.requireNonNull(message, "message");
        }
    }

    /** One provider-native assistant streaming event. */
    record MessageDelta(String sessionId, String runId, AssistantMessageEvent delta)
            implements AgentEvent {
        public MessageDelta {
            requireIds(sessionId, runId);
            Objects.requireNonNull(delta, "delta");
        }
    }

    /** Authoritative completed message. */
    record MessageEnd(String sessionId, String runId, Message message) implements AgentEvent {
        public MessageEnd {
            requireIds(sessionId, runId);
            Objects.requireNonNull(message, "message");
        }
    }

    /** Tool preflight completion and execution start boundary. */
    record ToolExecutionStart(
            String sessionId, String runId, String toolCallId, String toolName, JsonObject arguments)
            implements AgentEvent {
        public ToolExecutionStart {
            requireIds(sessionId, runId);
            Objects.requireNonNull(toolCallId, "toolCallId");
            Objects.requireNonNull(toolName, "toolName");
            Objects.requireNonNull(arguments, "arguments");
        }
    }

    /** Progressive tool output. */
    record ToolExecutionUpdate(
            String sessionId, String runId, String toolCallId, String toolName, ToolResult partial)
            implements AgentEvent {
        public ToolExecutionUpdate {
            requireIds(sessionId, runId);
            Objects.requireNonNull(toolCallId, "toolCallId");
            Objects.requireNonNull(toolName, "toolName");
            Objects.requireNonNull(partial, "partial");
        }
    }

    /** Final protected tool output. */
    record ToolExecutionEnd(
            String sessionId, String runId, String toolCallId, String toolName, ToolResult result)
            implements AgentEvent {
        public ToolExecutionEnd {
            requireIds(sessionId, runId);
            Objects.requireNonNull(toolCallId, "toolCallId");
            Objects.requireNonNull(toolName, "toolName");
            Objects.requireNonNull(result, "result");
        }
    }

    /** Measured context token usage snapshot emitted before or after context changes. */
    record ContextUsageUpdated(String sessionId, String runId, ContextUsage usage)
            implements AgentEvent {
        public ContextUsageUpdated {
            requireIds(sessionId, runId);
            Objects.requireNonNull(usage, "usage");
        }
    }

    /** Context compaction attempt started for the given trigger and pre-compaction token estimate. */
    record ContextCompactionStarted(
            String sessionId, String runId, CompactionTrigger trigger, long tokensBefore)
            implements AgentEvent {
        public ContextCompactionStarted {
            requireIds(sessionId, runId);
            Objects.requireNonNull(trigger, "trigger");
            if (tokensBefore < 0L) {
                throw new IllegalArgumentException("tokensBefore cannot be negative");
            }
        }
    }

    /** Append-only compaction boundary committed to the session. */
    record ContextCompacted(String sessionId, String runId, CompactionPayload compaction)
            implements AgentEvent {
        public ContextCompacted {
            requireIds(sessionId, runId);
            Objects.requireNonNull(compaction, "compaction");
        }
    }

    /** Context compaction attempt failed with explicit recoverability classification. */
    record ContextCompactionFailed(
            String sessionId,
            String runId,
            CompactionTrigger trigger,
            String reason,
            boolean recoverable)
            implements AgentEvent {
        public ContextCompactionFailed {
            requireIds(sessionId, runId);
            Objects.requireNonNull(trigger, "trigger");
            requireNonBlank(reason, "reason");
        }
    }

    /** Completed assistant turn and its original-order tool results. */
    record TurnEnd(
            String sessionId,
            String runId,
            int turnIndex,
            AssistantMessage assistantMessage,
            List<ToolResultMessage> toolResults)
            implements AgentEvent {
        public TurnEnd {
            requireIds(sessionId, runId);
            Objects.requireNonNull(assistantMessage, "assistantMessage");
            Objects.requireNonNull(toolResults, "toolResults");
            toolResults = List.copyOf(toolResults);
        }
    }

    /** Natural terminal completion. */
    record RunCompleted(String sessionId, String runId, AgentResult result) implements AgentEvent {
        public RunCompleted {
            requireIds(sessionId, runId);
            Objects.requireNonNull(result, "result");
        }
    }

    /** Explicit failed or cancelled terminal outcome. */
    record RunFailed(String sessionId, String runId, JaException error, RunState terminalState)
            implements AgentEvent {
        public RunFailed {
            requireIds(sessionId, runId);
            Objects.requireNonNull(error, "error");
            Objects.requireNonNull(terminalState, "terminalState");
            if (terminalState != RunState.FAILED && terminalState != RunState.CANCELLED) {
                throw new IllegalArgumentException("RunFailed requires FAILED or CANCELLED");
            }
        }
    }

    /** Frozen tool batch awaiting human approval after its transaction committed. */
    record ApprovalRequested(String sessionId, String runId, ApprovalBatchView batch)
            implements AgentEvent {
        public ApprovalRequested {
            requireIds(sessionId, runId);
            Objects.requireNonNull(batch, "batch");
        }
    }

    /** One approval request resolved at a committed batch version. */
    record ApprovalResolved(
            String sessionId, String runId, ApprovalView approval, long batchVersion)
            implements AgentEvent {
        public ApprovalResolved {
            requireIds(sessionId, runId);
            Objects.requireNonNull(approval, "approval");
            if (batchVersion < 0) {
                throw new IllegalArgumentException("batchVersion cannot be negative");
            }
        }
    }

    /** Run suspended while its frozen approval batch waits for a decision. */
    record RunSuspended(String sessionId, String runId, String batchId, int turnIndex)
            implements AgentEvent {
        public RunSuspended {
            requireIds(sessionId, runId);
            requireNonBlank(batchId, "batchId");
            if (turnIndex <= 0) {
                throw new IllegalArgumentException("turnIndex must be positive");
            }
        }
    }

    /** Run resumed after its frozen approval batch was resolved. */
    record RunResumed(String sessionId, String runId, String batchId, int turnIndex)
            implements AgentEvent {
        public RunResumed {
            requireIds(sessionId, runId);
            requireNonBlank(batchId, "batchId");
            if (turnIndex <= 0) {
                throw new IllegalArgumentException("turnIndex must be positive");
            }
        }
    }

    /** One logical model provider request start attempt. */
    record ModelCallStarted(
            String sessionId,
            String runId,
            int turnIndex,
            int attempt,
            String provider,
            String api,
            String model)
            implements AgentEvent {
        public ModelCallStarted {
            requireIds(sessionId, runId);
            if (turnIndex <= 0) {
                throw new IllegalArgumentException("turnIndex must be positive");
            }
            if (attempt <= 0) {
                throw new IllegalArgumentException("attempt must be positive");
            }
            requireNonBlank(provider, "provider");
            requireNonBlank(api, "api");
            requireNonBlank(model, "model");
        }
    }

    /** One logical model provider request outcome with token usage and elapsed duration. */
    record ModelCallEnded(
            String sessionId,
            String runId,
            int turnIndex,
            int attempt,
            Usage usage,
            Duration duration,
            String outcome)
            implements AgentEvent {
        public ModelCallEnded {
            requireIds(sessionId, runId);
            if (turnIndex <= 0) {
                throw new IllegalArgumentException("turnIndex must be positive");
            }
            if (attempt <= 0) {
                throw new IllegalArgumentException("attempt must be positive");
            }
            Objects.requireNonNull(usage, "usage");
            Objects.requireNonNull(duration, "duration");
            requireNonBlank(outcome, "outcome");
        }
    }

    /** One bounded output correction attempt requested after strict validation failed. */
    record OutputCorrectionRequested(
            String sessionId,
            String runId,
            int turnIndex,
            int attempt,
            String strategy,
            String reason)
            implements AgentEvent {
        public OutputCorrectionRequested {
            requireIds(sessionId, runId);
            if (turnIndex <= 0) {
                throw new IllegalArgumentException("turnIndex must be positive");
            }
            if (attempt <= 0) {
                throw new IllegalArgumentException("attempt must be positive");
            }
            requireNonBlank(strategy, "strategy");
            requireNonBlank(reason, "reason");
        }
    }

    /** One delegated child run reached a terminal outcome. */
    record SubRunEnded(
            String sessionId,
            String runId,
            String childSessionId,
            String childRunId,
            String outcome)
            implements AgentEvent {
        public SubRunEnded {
            requireIds(sessionId, runId);
            requireNonBlank(childSessionId, "childSessionId");
            requireNonBlank(childRunId, "childRunId");
            requireNonBlank(outcome, "outcome");
        }
    }
}
