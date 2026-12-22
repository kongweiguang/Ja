/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.event;

import io.github.kongweiguang.ja.agent.context.CompactionOutcome;
import io.github.kongweiguang.ja.agent.context.CompactionTrigger;
import io.github.kongweiguang.ja.agent.context.ContextUsage;
import io.github.kongweiguang.ja.agent.governance.RunAccounting;
import io.github.kongweiguang.ja.agent.governance.RunBudget;
import io.github.kongweiguang.ja.agent.execution.intent.OutcomeDisposition;
import io.github.kongweiguang.ja.agent.run.AgentResult;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.agent.suspension.SuspensionItem;
import io.github.kongweiguang.ja.agent.tool.ToolResult;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.model.Message;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.model.Usage;
import io.github.kongweiguang.ja.ai.stream.AssistantMessageEvent;
import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * Sealed 1.0 lifecycle event union spanning run execution, model attempts, tool intents,
 * compaction, suspensions, governance, sub-runs, and terminal outcomes.
 *
 * <p>Every event carries a tenant-scoped {@link RunKey}. Only durable milestone events
 * ({@link #isMilestone()} returning {@code true}) belong in the persistent event journal;
 * high-frequency streaming deltas ({@link MessageDelta} and {@link ToolExecutionUpdate}) are
 * delivered strictly through the transient live channel.
 *
 * @author kongweiguang
 */
public sealed interface AgentEvent permits
        AgentEvent.RunStarted,
        AgentEvent.TurnStarted,
        AgentEvent.ModelCallStarted,
        AgentEvent.ModelCallEnded,
        AgentEvent.MessageStart,
        AgentEvent.MessageDelta,
        AgentEvent.MessageEnd,
        AgentEvent.DraftReset,
        AgentEvent.ToolExecutionStart,
        AgentEvent.ToolExecutionUpdate,
        AgentEvent.ToolExecutionEnd,
        AgentEvent.ToolOutcomeUnknown,
        AgentEvent.ToolOutcomeResolved,
        AgentEvent.ContextUsageUpdated,
        AgentEvent.ContextCompactionStarted,
        AgentEvent.ContextCompactionEnded,
        AgentEvent.SuspensionOpened,
        AgentEvent.SuspensionItemResolved,
        AgentEvent.RunSuspended,
        AgentEvent.RunResumed,
        AgentEvent.RunOutcomeUnknown,
        AgentEvent.BudgetUpdated,
        AgentEvent.LoopGuardTriggered,
        AgentEvent.OutputCorrectionRequested,
        AgentEvent.SubRunEnded,
        AgentEvent.TurnEnd,
        AgentEvent.RunCompleted,
        AgentEvent.RunFailed {

    /** Returns the tenant-scoped run identity that owns this event. */
    RunKey runKey();

    /** Returns the owning session identifier derived from {@link #runKey()}. */
    default String sessionId() {
        return runKey().sessionKey().sessionId();
    }

    /** Returns the owning run identifier derived from {@link #runKey()}. */
    default String runId() {
        return runKey().runId();
    }

    /**
     * Returns whether this event is a durable milestone eligible for journal persistence.
     *
     * <p>High-frequency token and partial-tool deltas override this to {@code false} so persistent
     * stores never accumulate per-chunk streaming rows.
     */
    default boolean isMilestone() {
        return true;
    }

    /**
     * Returns the stable dot-separated wire event type name for journal storage and SSE delivery.
     *
     * @param event non-null domain event instance
     * @return stable wire type string
     */
    static String eventType(AgentEvent event) {
        Objects.requireNonNull(event, "event");
        return switch (event) {
            case RunStarted ignored -> "run.started";
            case TurnStarted ignored -> "turn.started";
            case ModelCallStarted ignored -> "model.call_started";
            case ModelCallEnded ignored -> "model.call_ended";
            case MessageStart ignored -> "message.start";
            case MessageDelta ignored -> "message.delta";
            case MessageEnd ignored -> "message.end";
            case DraftReset ignored -> "draft.reset";
            case ToolExecutionStart ignored -> "tool.execution_start";
            case ToolExecutionUpdate ignored -> "tool.execution_update";
            case ToolExecutionEnd ignored -> "tool.execution_end";
            case ToolOutcomeUnknown ignored -> "tool.outcome_unknown";
            case ToolOutcomeResolved ignored -> "tool.outcome_resolved";
            case ContextUsageUpdated ignored -> "context.usage_updated";
            case ContextCompactionStarted ignored -> "context.compaction_started";
            case ContextCompactionEnded ignored -> "context.compaction_ended";
            case SuspensionOpened ignored -> "suspension.opened";
            case SuspensionItemResolved ignored -> "suspension.item_resolved";
            case RunSuspended ignored -> "run.suspended";
            case RunResumed ignored -> "run.resumed";
            case RunOutcomeUnknown ignored -> "run.outcome_unknown";
            case BudgetUpdated ignored -> "budget.updated";
            case LoopGuardTriggered ignored -> "loop_guard.triggered";
            case OutputCorrectionRequested ignored -> "output.correction_requested";
            case SubRunEnded ignored -> "sub_run.ended";
            case TurnEnd ignored -> "turn.end";
            case RunCompleted ignored -> "run.completed";
            case RunFailed failed -> failed.terminalState() == RunState.CANCELLED
                    ? "run.cancelled"
                    : "run.failed";
            default -> throw new IllegalArgumentException(
                    "Unsupported AgentEvent type: " + event.getClass().getName());
        };
    }

    /** Rejects missing run identity keys at event construction boundaries. */
    private static void requireRunKey(RunKey runKey) {
        Objects.requireNonNull(runKey, "runKey");
    }

    /** Rejects null or blank required lifecycle text fields. */
    private static void requireNonBlank(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isBlank()) {
            throw new IllegalArgumentException(name + " cannot be blank");
        }
    }

    /** Rejects blank text while keeping optional identifiers nullable. */
    private static void requireNotBlankIfPresent(String value, String name) {
        if (value != null && value.isBlank()) {
            throw new IllegalArgumentException(name + " cannot be blank");
        }
    }

    /** Rejects negative counters and zero-based indices. */
    private static void requireNonNegative(int value, String name) {
        if (value < 0) {
            throw new IllegalArgumentException(name + " cannot be negative");
        }
    }

    /** Rejects negative long counters, token counts, and revisions. */
    private static void requireNonNegative(long value, String name) {
        if (value < 0L) {
            throw new IllegalArgumentException(name + " cannot be negative");
        }
    }

    /**
     * Run acceptance and execution start milestone.
     *
     * @param runKey tenant-scoped run identity
     * @param profileId resolved profile identifier, or {@code null} when unnamed
     */
    record RunStarted(RunKey runKey, String profileId) implements AgentEvent {
        /** Validates required run identity and optional profile identifier. */
        public RunStarted {
            requireRunKey(runKey);
            requireNotBlankIfPresent(profileId, "profileId");
        }
    }

    /**
     * Model turn boundary start milestone.
     *
     * @param runKey tenant-scoped run identity
     * @param turnIndex non-negative turn index
     * @param model selected model route for the turn
     */
    record TurnStarted(RunKey runKey, int turnIndex, ModelRef model) implements AgentEvent {
        /** Validates run identity, turn index, and model reference. */
        public TurnStarted {
            requireRunKey(runKey);
            requireNonNegative(turnIndex, "turnIndex");
            Objects.requireNonNull(model, "model");
        }
    }

    /**
     * Start of one logical model invocation attempt.
     *
     * @param runKey tenant-scoped run identity
     * @param turnIndex non-negative owning turn index
     * @param attemptId unique attempt correlation identifier
     * @param model routed model reference used for this attempt
     * @param purpose logical call purpose (for example {@code "turn"}, {@code "compaction"})
     */
    record ModelCallStarted(
            RunKey runKey, int turnIndex, String attemptId, ModelRef model, String purpose)
            implements AgentEvent {
        /** Validates required invocation correlation fields. */
        public ModelCallStarted {
            requireRunKey(runKey);
            requireNonNegative(turnIndex, "turnIndex");
            requireNonBlank(attemptId, "attemptId");
            Objects.requireNonNull(model, "model");
            requireNonBlank(purpose, "purpose");
        }
    }

    /**
     * Completion or failure of one logical model invocation attempt.
     *
     * <p>{@code usage}, {@code stopReason}, and {@code error} are nullable because failed or
     * aborted calls may terminate before the provider reports usage or a stop reason.
     *
     * @param runKey tenant-scoped run identity
     * @param turnIndex non-negative owning turn index
     * @param attemptId unique attempt correlation identifier
     * @param model routed model reference used for this attempt
     * @param purpose logical call purpose matching {@link ModelCallStarted}
     * @param usage reported token usage, or {@code null} when unavailable
     * @param duration monotonic elapsed invocation duration
     * @param stopReason provider stop reason, or {@code null} when unavailable
     * @param error typed failure when the call did not succeed, or {@code null} on success
     */
    record ModelCallEnded(
            RunKey runKey,
            int turnIndex,
            String attemptId,
            ModelRef model,
            String purpose,
            Usage usage,
            Duration duration,
            String stopReason,
            JaException error)
            implements AgentEvent {
        /** Validates required correlation fields and rejects negative durations. */
        public ModelCallEnded {
            requireRunKey(runKey);
            requireNonNegative(turnIndex, "turnIndex");
            requireNonBlank(attemptId, "attemptId");
            Objects.requireNonNull(model, "model");
            requireNonBlank(purpose, "purpose");
            Objects.requireNonNull(duration, "duration");
            if (duration.isNegative()) {
                throw new IllegalArgumentException("duration cannot be negative");
            }
            requireNotBlankIfPresent(stopReason, "stopReason");
        }
    }

    /**
     * Start of an assistant, user, system, or tool message tied to a model attempt.
     *
     * @param runKey tenant-scoped run identity
     * @param attemptId model attempt correlation identifier
     * @param message initial message payload
     */
    record MessageStart(RunKey runKey, String attemptId, Message message) implements AgentEvent {
        /** Validates run identity, attempt identifier, and message payload. */
        public MessageStart {
            requireRunKey(runKey);
            requireNonBlank(attemptId, "attemptId");
            Objects.requireNonNull(message, "message");
        }
    }

    /**
     * Transient provider-native assistant streaming delta.
     *
     * <p>Excluded from durable journals because deltas are high-frequency and reconstructed on
     * reconnect from authoritative message snapshots or {@link DraftReset} boundaries.
     *
     * @param runKey tenant-scoped run identity
     * @param attemptId model attempt correlation identifier
     * @param delta streaming delta event
     */
    record MessageDelta(RunKey runKey, String attemptId, AssistantMessageEvent delta)
            implements AgentEvent {
        /** Validates run identity, attempt identifier, and streaming delta payload. */
        public MessageDelta {
            requireRunKey(runKey);
            requireNonBlank(attemptId, "attemptId");
            Objects.requireNonNull(delta, "delta");
        }

        /** Streaming deltas are transient live-channel events, never durable journal milestones. */
        @Override
        public boolean isMilestone() {
            return false;
        }
    }

    /**
     * Authoritative completed message milestone for a model attempt.
     *
     * @param runKey tenant-scoped run identity
     * @param attemptId model attempt correlation identifier
     * @param message finalized message payload
     */
    record MessageEnd(RunKey runKey, String attemptId, Message message) implements AgentEvent {
        /** Validates run identity, attempt identifier, and completed message payload. */
        public MessageEnd {
            requireRunKey(runKey);
            requireNonBlank(attemptId, "attemptId");
            Objects.requireNonNull(message, "message");
        }
    }

    /**
     * Signals consumers to discard streamed output from a superseded attempt before a retry begins.
     *
     * @param runKey tenant-scoped run identity
     * @param oldAttemptId discarded attempt identifier
     * @param newAttemptId replacement attempt identifier
     * @param reason safe diagnostic reason explaining the reset
     */
    record DraftReset(RunKey runKey, String oldAttemptId, String newAttemptId, String reason)
            implements AgentEvent {
        /** Validates attempt identifiers and reset rationale. */
        public DraftReset {
            requireRunKey(runKey);
            requireNonBlank(oldAttemptId, "oldAttemptId");
            requireNonBlank(newAttemptId, "newAttemptId");
            requireNonBlank(reason, "reason");
        }
    }

    /**
     * Tool preflight completion and execution start milestone.
     *
     * @param runKey tenant-scoped run identity
     * @param toolCallId provider-assigned tool call identifier
     * @param toolName resolved tool name
     * @param executionKey stable idempotency key bound to the {@code ToolIntent}
     * @param attempt non-negative execution attempt counter
     * @param arguments immutable validated argument snapshot
     */
    record ToolExecutionStart(
            RunKey runKey,
            String toolCallId,
            String toolName,
            String executionKey,
            int attempt,
            JsonObject arguments)
            implements AgentEvent {
        /** Validates required tool identity, execution key, attempt counter, and arguments. */
        public ToolExecutionStart {
            requireRunKey(runKey);
            requireNonBlank(toolCallId, "toolCallId");
            requireNonBlank(toolName, "toolName");
            requireNonBlank(executionKey, "executionKey");
            requireNonNegative(attempt, "attempt");
            Objects.requireNonNull(arguments, "arguments");
        }
    }

    /**
     * Transient progressive tool output update.
     *
     * <p>Excluded from durable journals so long-running streaming tools only persist their final
     * outcome via {@link ToolExecutionEnd}.
     *
     * @param runKey tenant-scoped run identity
     * @param toolCallId provider-assigned tool call identifier
     * @param toolName resolved tool name
     * @param partial progressive tool result snapshot
     */
    record ToolExecutionUpdate(
            RunKey runKey, String toolCallId, String toolName, ToolResult partial)
            implements AgentEvent {
        /** Validates tool identifiers and partial result payload. */
        public ToolExecutionUpdate {
            requireRunKey(runKey);
            requireNonBlank(toolCallId, "toolCallId");
            requireNonBlank(toolName, "toolName");
            Objects.requireNonNull(partial, "partial");
        }

        /** Progressive tool updates are transient live-channel events, never journal milestones. */
        @Override
        public boolean isMilestone() {
            return false;
        }
    }

    /**
     * Final protected tool outcome milestone.
     *
     * @param runKey tenant-scoped run identity
     * @param toolCallId provider-assigned tool call identifier
     * @param toolName resolved tool name
     * @param executionKey stable idempotency key bound to the {@code ToolIntent}
     * @param result finalized tool result
     */
    record ToolExecutionEnd(
            RunKey runKey,
            String toolCallId,
            String toolName,
            String executionKey,
            ToolResult result)
            implements AgentEvent {
        /** Validates required tool identifiers, execution key, and final result. */
        public ToolExecutionEnd {
            requireRunKey(runKey);
            requireNonBlank(toolCallId, "toolCallId");
            requireNonBlank(toolName, "toolName");
            requireNonBlank(executionKey, "executionKey");
            Objects.requireNonNull(result, "result");
        }
    }

    /**
     * Emitted when a tool call transitions to {@code OUTCOME_UNKNOWN} and blocks auto-advancement.
     *
     * @param runKey tenant-scoped run identity
     * @param batchId owning tool batch identifier
     * @param callIndex zero-based call index inside the batch
     * @param toolCallId provider-assigned tool call identifier
     * @param toolName resolved tool name
     * @param executionKey stable idempotency key for reconciliation
     * @param reason safe diagnostic explaining why the side effect could not be verified
     */
    record ToolOutcomeUnknown(
            RunKey runKey,
            String batchId,
            int callIndex,
            String toolCallId,
            String toolName,
            String executionKey,
            String reason)
            implements AgentEvent {
        /** Validates batch position, tool identifiers, execution key, and reason. */
        public ToolOutcomeUnknown {
            requireRunKey(runKey);
            requireNonBlank(batchId, "batchId");
            requireNonNegative(callIndex, "callIndex");
            requireNonBlank(toolCallId, "toolCallId");
            requireNonBlank(toolName, "toolName");
            requireNonBlank(executionKey, "executionKey");
            requireNonBlank(reason, "reason");
        }
    }

    /**
     * Emitted when an operator explicitly resolves an unknown tool outcome.
     *
     * @param runKey tenant-scoped run identity
     * @param batchId owning tool batch identifier
     * @param callIndex zero-based call index inside the batch
     * @param toolCallId provider-assigned tool call identifier
     * @param disposition applied operator disposition
     * @param actor server-resolved identity of the operator performing the resolution
     * @param reason rationale recorded with the resolution
     */
    record ToolOutcomeResolved(
            RunKey runKey,
            String batchId,
            int callIndex,
            String toolCallId,
            OutcomeDisposition disposition,
            String actor,
            String reason)
            implements AgentEvent {
        /** Validates batch position, disposition, actor, and rationale. */
        public ToolOutcomeResolved {
            requireRunKey(runKey);
            requireNonBlank(batchId, "batchId");
            requireNonNegative(callIndex, "callIndex");
            requireNonBlank(toolCallId, "toolCallId");
            Objects.requireNonNull(disposition, "disposition");
            requireNonBlank(actor, "actor");
            requireNonBlank(reason, "reason");
        }
    }

    /**
     * Context window token usage snapshot milestone.
     *
     * @param runKey tenant-scoped run identity
     * @param usage measured context usage snapshot
     */
    record ContextUsageUpdated(RunKey runKey, ContextUsage usage) implements AgentEvent {
        /** Validates run identity and context usage snapshot. */
        public ContextUsageUpdated {
            requireRunKey(runKey);
            Objects.requireNonNull(usage, "usage");
        }
    }

    /**
     * Start of a context compaction attempt inside a turn.
     *
     * @param runKey tenant-scoped run identity
     * @param trigger reason compaction was initiated
     * @param tokensBefore estimated input token count before compaction
     */
    record ContextCompactionStarted(RunKey runKey, CompactionTrigger trigger, long tokensBefore)
            implements AgentEvent {
        /** Validates trigger and non-negative pre-compaction token estimate. */
        public ContextCompactionStarted {
            requireRunKey(runKey);
            Objects.requireNonNull(trigger, "trigger");
            requireNonNegative(tokensBefore, "tokensBefore");
        }
    }

    /**
     * Unified termination milestone for every compaction outcome ({@code APPLIED},
     * {@code SKIPPED}, {@code FAILED}, {@code CANCELLED}).
     *
     * @param runKey tenant-scoped run identity
     * @param trigger reason compaction was initiated
     * @param outcome finalized compaction outcome carrying status and summary usage
     */
    record ContextCompactionEnded(
            RunKey runKey, CompactionTrigger trigger, CompactionOutcome outcome)
            implements AgentEvent {
        /** Validates run identity, trigger, and compaction outcome. */
        public ContextCompactionEnded {
            requireRunKey(runKey);
            Objects.requireNonNull(trigger, "trigger");
            Objects.requireNonNull(outcome, "outcome");
        }
    }

    /**
     * Emitted after a unified suspension batch commits in {@code OPEN} state.
     *
     * @param runKey tenant-scoped run identity
     * @param batch committed suspension batch awaiting resolution
     */
    record SuspensionOpened(RunKey runKey, SuspensionBatch batch) implements AgentEvent {
        /** Validates run identity and committed suspension batch. */
        public SuspensionOpened {
            requireRunKey(runKey);
            Objects.requireNonNull(batch, "batch");
        }
    }

    /**
     * Emitted after one item inside a suspension batch resolves at a committed batch revision.
     *
     * @param runKey tenant-scoped run identity
     * @param batchId owning suspension batch identifier
     * @param item resolved suspension item snapshot
     * @param batchRevision committed revision of the parent batch after the update
     */
    record SuspensionItemResolved(
            RunKey runKey, String batchId, SuspensionItem item, long batchRevision)
            implements AgentEvent {
        /** Validates batch identity, resolved item, and non-negative revision. */
        public SuspensionItemResolved {
            requireRunKey(runKey);
            requireNonBlank(batchId, "batchId");
            Objects.requireNonNull(item, "item");
            requireNonNegative(batchRevision, "batchRevision");
        }
    }

    /**
     * Emitted when a run enters {@link RunState#SUSPENDED} and releases execution resources.
     *
     * @param runKey tenant-scoped run identity
     * @param batchId suspension batch identifier holding pending requests
     * @param turnIndex non-negative turn index at suspension time
     */
    record RunSuspended(RunKey runKey, String batchId, int turnIndex) implements AgentEvent {
        /** Validates run identity, batch identifier, and turn index. */
        public RunSuspended {
            requireRunKey(runKey);
            requireNonBlank(batchId, "batchId");
            requireNonNegative(turnIndex, "turnIndex");
        }
    }

    /**
     * Emitted when a suspended or blocked run is claimed and resumes advancement.
     *
     * @param runKey tenant-scoped run identity
     * @param reason safe reason describing why execution resumed
     * @param turnIndex non-negative turn index at resume time
     */
    record RunResumed(RunKey runKey, String reason, int turnIndex) implements AgentEvent {
        /** Validates run identity, resume reason, and turn index. */
        public RunResumed {
            requireRunKey(runKey);
            requireNonBlank(reason, "reason");
            requireNonNegative(turnIndex, "turnIndex");
        }
    }

    /**
     * Emitted when a run enters {@link RunState#OUTCOME_UNKNOWN} due to unresolved tool outcomes
     * requiring operator reconciliation before execution can continue.
     *
     * @param runKey tenant-scoped run identity
     * @param batchId owning tool batch identifier
     * @param toolCallIds immutable list of outstanding tool-call identifiers awaiting resolution
     */
    record RunOutcomeUnknown(RunKey runKey, String batchId, List<String> toolCallIds)
            implements AgentEvent {
        /** Validates run identity, non-blank batch id, and freezes outstanding tool-call ids. */
        public RunOutcomeUnknown {
            requireRunKey(runKey);
            requireNonBlank(batchId, "batchId");
            toolCallIds = toolCallIds == null ? List.of() : List.copyOf(toolCallIds);
        }
    }

    /**
     * Emitted when cumulative run accounting changes against the active budget limits.
     *
     * @param runKey tenant-scoped run identity
     * @param accounting latest consumed, reserved, and unknown usage accounting
     * @param budget active budget ceiling enforced for the run
     */
    record BudgetUpdated(RunKey runKey, RunAccounting accounting, RunBudget budget)
            implements AgentEvent {
        /** Validates run identity, accounting snapshot, and active budget. */
        public BudgetUpdated {
            requireRunKey(runKey);
            Objects.requireNonNull(accounting, "accounting");
            Objects.requireNonNull(budget, "budget");
        }
    }

    /**
     * Emitted only when {@code LoopGuard} intervenes in a turn.
     *
     * @param runKey tenant-scoped run identity
     * @param turnIndex non-negative turn index where the guard intervened
     * @param action action taken by the guard (for example {@code "SELF_CORRECT"} or {@code "TERMINATE"})
     * @param reason safe diagnostic reason explaining the intervention
     */
    record LoopGuardTriggered(RunKey runKey, int turnIndex, String action, String reason)
            implements AgentEvent {
        /** Validates run identity, turn index, guard action, and diagnostic reason. */
        public LoopGuardTriggered {
            requireRunKey(runKey);
            requireNonNegative(turnIndex, "turnIndex");
            requireNonBlank(action, "action");
            requireNonBlank(reason, "reason");
        }
    }

    /**
     * Emitted when a bounded structured-output correction attempt is requested.
     *
     * @param runKey tenant-scoped run identity
     * @param turnIndex non-negative turn index where validation failed
     * @param attempt non-negative correction attempt number
     * @param maxAttempts non-negative configured maximum correction attempts
     * @param contractId output contract identifier, or {@code null} when unnamed
     * @param reason safe validation failure summary prompting correction
     */
    record OutputCorrectionRequested(
            RunKey runKey,
            int turnIndex,
            int attempt,
            int maxAttempts,
            String contractId,
            String reason)
            implements AgentEvent {
        /** Validates counters, optional contract identifier, and non-blank reason. */
        public OutputCorrectionRequested {
            requireRunKey(runKey);
            requireNonNegative(turnIndex, "turnIndex");
            requireNonNegative(attempt, "attempt");
            requireNonNegative(maxAttempts, "maxAttempts");
            requireNotBlankIfPresent(contractId, "contractId");
            requireNonBlank(reason, "reason");
        }
    }

    /**
     * Emitted in the parent run timeline when a delegated child run reaches a terminal state.
     *
     * @param runKey parent tenant-scoped run identity
     * @param childRunKey child tenant-scoped run identity
     * @param terminalState terminal lifecycle state reached by the child run
     * @param errorCode safe error code when the child failed or cancelled, or {@code null}
     */
    record SubRunEnded(
            RunKey runKey, RunKey childRunKey, RunState terminalState, String errorCode)
            implements AgentEvent {
        /** Validates parent/child keys, enforces a terminal child state, and rejects blank codes. */
        public SubRunEnded {
            requireRunKey(runKey);
            Objects.requireNonNull(childRunKey, "childRunKey");
            Objects.requireNonNull(terminalState, "terminalState");
            if (!terminalState.isTerminal()) {
                throw new IllegalArgumentException(
                        "SubRunEnded requires a terminal state: " + terminalState);
            }
            requireNotBlankIfPresent(errorCode, "errorCode");
        }
    }

    /**
     * Completed assistant turn and its original-order tool results.
     *
     * @param runKey tenant-scoped run identity
     * @param turnIndex non-negative turn index
     * @param assistantMessage completed assistant message for the turn
     * @param toolResults immutable list of tool result messages in assistant call order
     */
    record TurnEnd(
            RunKey runKey,
            int turnIndex,
            AssistantMessage assistantMessage,
            List<ToolResultMessage> toolResults)
            implements AgentEvent {
        /** Validates required fields and snapshots tool results defensively. */
        public TurnEnd {
            requireRunKey(runKey);
            requireNonNegative(turnIndex, "turnIndex");
            Objects.requireNonNull(assistantMessage, "assistantMessage");
            Objects.requireNonNull(toolResults, "toolResults");
            toolResults = List.copyOf(toolResults);
        }
    }

    /**
     * Natural terminal completion milestone carrying the finalized typed result.
     *
     * @param runKey tenant-scoped run identity
     * @param result finalized terminal run result
     */
    record RunCompleted(RunKey runKey, AgentResult<?> result) implements AgentEvent {
        /** Validates run identity and terminal result payload. */
        public RunCompleted {
            requireRunKey(runKey);
            Objects.requireNonNull(result, "result");
        }
    }

    /**
     * Explicit failed or cancelled terminal milestone.
     *
     * @param runKey tenant-scoped run identity
     * @param error typed failure cause
     * @param terminalState terminal state ({@link RunState#FAILED} or {@link RunState#CANCELLED})
     */
    record RunFailed(RunKey runKey, JaException error, RunState terminalState)
            implements AgentEvent {
        /** Validates run identity, failure payload, and allowed terminal states. */
        public RunFailed {
            requireRunKey(runKey);
            Objects.requireNonNull(error, "error");
            Objects.requireNonNull(terminalState, "terminalState");
            if (terminalState != RunState.FAILED && terminalState != RunState.CANCELLED) {
                throw new IllegalArgumentException("RunFailed requires FAILED or CANCELLED");
            }
        }
    }
}
