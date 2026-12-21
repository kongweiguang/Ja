/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.event;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.CompactionPayload;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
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
        AgentEvent.ContextCompacted,
        AgentEvent.TurnEnd,
        AgentEvent.RunCompleted,
        AgentEvent.RunFailed {
    /** Validates shared correlation identities. */
    static void requireIds(String sessionId, String runId) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(runId, "runId");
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

    /** Append-only compaction boundary committed to the session. */
    record ContextCompacted(String sessionId, String runId, CompactionPayload compaction)
            implements AgentEvent {
        public ContextCompacted {
            requireIds(sessionId, runId);
            Objects.requireNonNull(compaction, "compaction");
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
}
