/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store.transition;

import io.github.kongweiguang.ja.agent.execution.ExecutionPhase;
import io.github.kongweiguang.ja.agent.execution.RunCheckpoint;
import io.github.kongweiguang.ja.agent.execution.intent.OutcomeDisposition;
import io.github.kongweiguang.ja.agent.execution.intent.OutcomeResolutionRequest;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntent;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntentState;
import io.github.kongweiguang.ja.agent.run.ExecutionFence;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.session.SessionConflictException;
import io.github.kongweiguang.ja.agent.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.store.CancelRequest;
import io.github.kongweiguang.ja.agent.store.CancelResult;
import io.github.kongweiguang.ja.agent.store.CancellationIntent;
import io.github.kongweiguang.ja.agent.store.JournalEventDraft;
import io.github.kongweiguang.ja.agent.store.RenewResult;
import io.github.kongweiguang.ja.agent.store.StoredRun;
import io.github.kongweiguang.ja.agent.store.command.RunCommit;
import io.github.kongweiguang.ja.agent.suspension.SuspensionItem;
import io.github.kongweiguang.ja.agent.tool.ReplayPolicy;
import io.github.kongweiguang.ja.agent.tool.ToolOrigin;
import io.github.kongweiguang.ja.agent.tool.ToolResult;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JsonArray;
import io.github.kongweiguang.ja.ai.json.JsonBoolean;
import io.github.kongweiguang.ja.ai.json.JsonNull;
import io.github.kongweiguang.ja.ai.json.JsonNumber;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.json.JsonString;
import io.github.kongweiguang.ja.ai.json.JsonValue;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/**
 * Shared pure transition invariants reused by Memory, JSONL, and JDBC {@code AgentStore}
 * implementations so optimistic-lock, tip, checkpoint, fence, resolution, and tool-intent
 * validation never drift.
 *
 * @author kongweiguang
 */
public final class RunTransitionRules {
    /** Reserved prefix isolating outcome-resolution idempotency keys from run-start keys. */
    public static final String RESOLUTION_OPERATION_PREFIX = "__ja_res__:";
    /** Canonical journal event type emitted when cancellation is requested on a non-terminal run. */
    public static final String EVENT_RUN_CANCEL_REQUESTED = "run.cancel_requested";
    /** Canonical journal event type emitted when a run transitions directly to {@code CANCELLED}. */
    public static final String EVENT_RUN_CANCELLED = "run.cancelled";
    /** Canonical journal event type emitted when a run transitions to {@code OUTCOME_UNKNOWN}. */
    public static final String EVENT_RUN_OUTCOME_UNKNOWN = "run.outcome_unknown";

    private static final Comparator<ToolIntent> INTENT_ORDER =
            Comparator.comparing(ToolIntent::batchId).thenComparingInt(ToolIntent::callIndex);

    /** Prevents instantiation of this stateless rule holder. */
    private RunTransitionRules() {
    }

    /**
     * Builds the canonical transaction-owned terminal milestone journal draft for a terminal
     * {@link RunState} so stores and recovery paths never drift on event naming or payload keys.
     *
     * @param terminalState terminal target state ({@code COMPLETED}, {@code CANCELLED}, or {@code FAILED})
     * @param errorCode optional safe error code
     * @param errorMessage optional safe diagnostic error message
     * @param reason optional cancellation or termination reason
     * @param actor optional actor identifier
     * @param operationKey optional idempotency key
     * @return canonical milestone draft
     * @throws IllegalArgumentException when {@code terminalState} is not terminal
     */
    public static JournalEventDraft terminalMilestoneDraft(
            RunState terminalState,
            String errorCode,
            String errorMessage,
            String reason,
            String actor,
            String operationKey) {
        return terminalMilestoneDraft(
                terminalState, errorCode, errorMessage, reason, actor, operationKey, null);
    }

    /**
     * Builds the canonical transaction-owned terminal milestone journal draft for a terminal
     * {@link RunState}, optionally recording the structured-output strategy mode selected for the
     * run so audit journals retain strategy provenance after checkpoint deletion.
     *
     * @param terminalState terminal target state ({@code COMPLETED}, {@code CANCELLED}, or {@code FAILED})
     * @param errorCode optional safe error code
     * @param errorMessage optional safe diagnostic error message
     * @param reason optional cancellation or termination reason
     * @param actor optional actor identifier
     * @param operationKey optional idempotency key
     * @param strategyUsed optional structured-output strategy mode name
     * @return canonical milestone draft
     * @throws IllegalArgumentException when {@code terminalState} is not terminal
     */
    public static JournalEventDraft terminalMilestoneDraft(
            RunState terminalState,
            String errorCode,
            String errorMessage,
            String reason,
            String actor,
            String operationKey,
            String strategyUsed) {
        Objects.requireNonNull(terminalState, "terminalState");
        if (!terminalState.isTerminal()) {
            throw new IllegalArgumentException(
                    "terminalMilestoneDraft requires a terminal state: " + terminalState);
        }
        String eventType = switch (terminalState) {
            case COMPLETED -> "run.completed";
            case CANCELLED -> EVENT_RUN_CANCELLED;
            case FAILED -> "run.failed";
            default -> throw new IllegalArgumentException(
                    "Unsupported terminal state: " + terminalState);
        };
        JsonObject.Builder payload = JsonObject.builder()
                .put("terminalState", terminalState.name());
        if (errorCode != null) {
            payload.put("errorCode", errorCode);
        }
        if (errorMessage != null) {
            payload.put("errorMessage", errorMessage);
        }
        if (reason != null) {
            payload.put("reason", reason);
        }
        if (actor != null) {
            payload.put("actor", actor);
        }
        if (operationKey != null) {
            payload.put("operationKey", operationKey);
        }
        if (strategyUsed != null && !strategyUsed.isBlank()) {
            payload.put("strategyUsed", strategyUsed);
        }
        return new JournalEventDraft(eventType, null, payload.build());
    }

    /**
     * Builds the canonical {@code tool.outcome_unknown} journal draft carrying full tool-intent
     * coordinates for transaction-owned persistence and client reconciliation.
     */
    public static JournalEventDraft toolOutcomeUnknownDraft(
            String batchId,
            int callIndex,
            String toolCallId,
            String toolName,
            String executionKey,
            String reason) {
        if (batchId == null || batchId.isBlank()) {
            throw new IllegalArgumentException("batchId cannot be blank");
        }
        if (callIndex < 0) {
            throw new IllegalArgumentException("callIndex cannot be negative");
        }
        if (toolCallId == null || toolCallId.isBlank()) {
            throw new IllegalArgumentException("toolCallId cannot be blank");
        }
        if (toolName == null || toolName.isBlank()) {
            throw new IllegalArgumentException("toolName cannot be blank");
        }
        if (executionKey == null || executionKey.isBlank()) {
            throw new IllegalArgumentException("executionKey cannot be blank");
        }
        JsonObject.Builder payload = JsonObject.builder()
                .put("batchId", batchId)
                .put("callIndex", callIndex)
                .put("toolCallId", toolCallId)
                .put("toolName", toolName)
                .put("executionKey", executionKey);
        if (reason != null) {
            payload.put("reason", reason);
        }
        return new JournalEventDraft("tool.outcome_unknown", null, payload.build());
    }

    /**
     * Builds the canonical {@code run.outcome_unknown} journal draft carrying the batch id,
     * {@code OUTCOME_UNKNOWN} state, outstanding tool-call ids, and structured unknown-intent
     * coordinates for durable audit and client reconciliation.
     */
    public static JournalEventDraft runOutcomeUnknownDraft(
            String batchId, List<ToolIntent> unknownIntents) {
        String safeBatchId = (batchId == null || batchId.isBlank()) ? "" : batchId;
        List<ToolIntent> safeIntents = unknownIntents == null ? List.of() : unknownIntents;
        List<JsonValue> toolCallIds = new ArrayList<>(safeIntents.size());
        List<JsonValue> intentEntries = new ArrayList<>(safeIntents.size());
        for (ToolIntent intent : safeIntents) {
            if (intent == null) {
                continue;
            }
            toolCallIds.add(new JsonString(intent.toolCallId()));
            intentEntries.add(JsonObject.builder()
                    .put("callIndex", intent.callIndex())
                    .put("toolCallId", intent.toolCallId())
                    .put("toolName", intent.toolName())
                    .put("executionKey", intent.executionKey())
                    .build());
        }
        JsonObject payload = JsonObject.builder()
                .put("batchId", safeBatchId)
                .put("state", RunState.OUTCOME_UNKNOWN.name())
                .put("toolCallIds", JsonArray.of(toolCallIds))
                .put("unknownIntents", JsonArray.of(intentEntries))
                .build();
        return new JournalEventDraft(EVENT_RUN_OUTCOME_UNKNOWN, null, payload);
    }

    /**
     * Preserves durable {@code manual_compaction} metadata across terminal state transitions so
     * dispatch compensation and finalization never drop compaction provenance or status fields.
     *
     * @param existing persisted terminal result metadata, possibly {@code null}
     * @param terminalState target terminal run state
     * @param reason optional failure or cancellation reason recorded when non-blank
     * @param deadlineExceeded whether termination resulted from deadline exhaustion
     * @return updated metadata object, or {@code null} when {@code existing} is not manual compaction
     */
    public static JsonObject terminalizeManualCompactionMetadata(
            JsonObject existing, RunState terminalState, String reason, boolean deadlineExceeded) {
        if (existing == null || !"manual_compaction".equals(existing.getString("kind"))) {
            return null;
        }
        Objects.requireNonNull(terminalState, "terminalState");
        JsonObject.Builder preserved = JsonObject.builder();
        existing.fields().forEach(preserved::put);
        String compactionStatus = terminalState == RunState.CANCELLED
                ? "CANCELLED"
                : (terminalState == RunState.FAILED ? "FAILED" : "COMPLETED");
        preserved.put("status", compactionStatus);
        if (reason != null && !reason.isBlank()) {
            preserved.put("reason", reason);
        }
        if (deadlineExceeded) {
            preserved.put("deadlineExceeded", true);
        } else if (existing.get("deadlineExceeded") instanceof JsonBoolean existingFlag) {
            preserved.put("deadlineExceeded", existingFlag.value());
        }
        return preserved.build();
    }

    /** Verifies the session header matches the caller's expected optimistic-lock version. */
    public static void verifyVersion(SessionSnapshot session, long expectedVersion) {
        Objects.requireNonNull(session, "session");
        if (expectedVersion != session.version()) {
            throw new SessionConflictException(
                    session.sessionId(), expectedVersion, session.version());
        }
    }

    /** Verifies the session's active tip entry matches the caller's expected tip. */
    public static void verifyTip(SessionSnapshot session, String expectedTipEntryId) {
        Objects.requireNonNull(session, "session");
        if (!Objects.equals(expectedTipEntryId, session.tipEntryId())) {
            throw new SessionConflictException(
                    session.sessionId(),
                    "Session tip conflict: expected '" + expectedTipEntryId
                            + "' but actual is '" + session.tipEntryId() + "'");
        }
    }

    /**
     * Verifies the persisted run holds an active, unexpired execution lease matching the commit
     * fence's owner and generation.
     */
    public static void verifyActiveFence(
            SessionSnapshot session, StoredRun run, ExecutionFence commitFence, Instant now) {
        Objects.requireNonNull(session, "session");
        Objects.requireNonNull(run, "run");
        Objects.requireNonNull(commitFence, "commitFence");
        Objects.requireNonNull(now, "now");
        ExecutionFence persisted = run.fence();
        if (persisted == null || !persisted.matches(commitFence.ownerId(), commitFence.generation())) {
            throw new SessionConflictException(
                    session.sessionId(),
                    "Execution fence mismatch for run '" + run.runId() + "'");
        }
        if (persisted.isExpiredAt(now)) {
            throw new SessionConflictException(
                    session.sessionId(),
                    "Execution fence expired for run '" + run.runId() + "' at " + persisted.leaseUntil());
        }
    }

    /** Verifies a committed checkpoint belongs to the exact run identified by {@code runKey}. */
    public static void verifyCheckpointRun(RunCheckpoint checkpoint, RunKey runKey) {
        Objects.requireNonNull(checkpoint, "checkpoint");
        Objects.requireNonNull(runKey, "runKey");
        if (!runKey.equals(checkpoint.key())) {
            throw JaException.invalidArgument("Checkpoint runKey must match commit runKey");
        }
    }

    /**
     * Validates {@link RunCommit.PrepareToolBatch} phase progression, checkpoint coherence, single
     * batch identity across all intents, and suspension-item intent references.
     */
    public static void verifyPrepareToolBatch(
            StoredRun run, RunCommit.PrepareToolBatch commit, List<ToolIntent> sortedIntents) {
        Objects.requireNonNull(run, "run");
        Objects.requireNonNull(commit, "commit");
        Objects.requireNonNull(sortedIntents, "sortedIntents");
        run.phase().transitionTo(commit.nextPhase());
        if (commit.checkpoint().phase() != commit.nextPhase()) {
            throw JaException.invalidArgument(
                    "PrepareToolBatch checkpoint phase " + commit.checkpoint().phase()
                            + " must match nextPhase " + commit.nextPhase());
        }
        String expectedBatchId = null;
        Set<String> intentIds = new HashSet<>(sortedIntents.size());
        for (ToolIntent intent : sortedIntents) {
            if (expectedBatchId == null) {
                expectedBatchId = intent.batchId();
            } else if (!expectedBatchId.equals(intent.batchId())) {
                throw JaException.invalidArgument(
                        "PrepareToolBatch intents must share a single batchId: expected '"
                                + expectedBatchId + "' but found '" + intent.batchId() + "'");
            }
            intentIds.add(intent.intentId());
        }
        if (expectedBatchId != null && !expectedBatchId.equals(commit.checkpoint().batchId())) {
            throw JaException.invalidArgument(
                    "PrepareToolBatch checkpoint batchId '" + commit.checkpoint().batchId()
                            + "' must match intents batchId '" + expectedBatchId + "'");
        }
        if (commit.suspension() != null) {
            String suspensionBatchId = commit.suspension().batchId();
            if (expectedBatchId != null && !expectedBatchId.equals(suspensionBatchId)) {
                throw JaException.invalidArgument(
                        "PrepareToolBatch suspension batchId '" + suspensionBatchId
                                + "' must match intents batchId '" + expectedBatchId + "'");
            }
            if (commit.checkpoint().batchId() != null
                    && !suspensionBatchId.equals(commit.checkpoint().batchId())) {
                throw JaException.invalidArgument(
                        "PrepareToolBatch checkpoint batchId '" + commit.checkpoint().batchId()
                                + "' must match suspension batchId '" + suspensionBatchId + "'");
            }
            for (SuspensionItem item : commit.suspension().items()) {
                if (item.intentId() != null && !intentIds.contains(item.intentId())) {
                    throw JaException.invalidArgument(
                            "Suspension item '" + item.itemId() + "' references missing intentId '"
                                    + item.intentId() + "'");
                }
            }
        }
    }

    /**
     * Guards {@link RunCommit.FinishRun} from deleting checkpoints and closing a run while its
     * active batch still holds an unresolved {@code OUTCOME_UNKNOWN} or non-{@code SAFE}
     * {@code RUNNING} intent.
     */
    public static void verifyNoUnresolvedInFlightIntents(
            StoredRun run, RunCheckpoint checkpoint, List<ToolIntent> activeBatchIntents) {
        Objects.requireNonNull(run, "run");
        if (checkpoint == null || checkpoint.batchId() == null || activeBatchIntents == null) {
            return;
        }
        for (ToolIntent intent : activeBatchIntents) {
            if (intent.state() == ToolIntentState.OUTCOME_UNKNOWN
                    || (intent.state() == ToolIntentState.RUNNING
                            && intent.replayPolicy() != ReplayPolicy.SAFE)) {
                throw JaException.runOutcomeUnknown(
                        "Cannot finish run '" + run.runId()
                                + "' while intent '" + intent.intentId()
                                + "' is still " + intent.state()
                                + " (replayPolicy=" + intent.replayPolicy() + ")");
            }
        }
    }

    /**
     * Pure transition plan produced when evaluating a {@link CancelRequest} against the current
     * durable {@link StoredRun} snapshot.
     *
     * @param targetState resulting durable run state (unchanged while another owner holds a live
     *     lease, or when the run is {@code OUTCOME_UNKNOWN} or already terminal)
     * @param effectiveIntent monotonic cancellation intent to persist (never overwrites an earlier
     *     intent), or {@code null} when the run was already terminal without one
     * @param newlyRequested {@code true} when this request persists the first cancellation intent
     * @param terminal {@code true} when the run is already in a terminal state
     * @param closeOpenSuspension {@code true} when the store should atomically cancel an open
     *     suspension batch in the same transaction
     */
    public record CancelPlan(
            RunState targetState,
            CancellationIntent effectiveIntent,
            boolean newlyRequested,
            boolean terminal,
            boolean closeOpenSuspension) {

        /** Converts this plan into the public {@link CancelResult} returned to callers. */
        public CancelResult toResult(RunKey runKey) {
            return new CancelResult(
                    Objects.requireNonNull(runKey, "runKey"),
                    targetState,
                    newlyRequested,
                    terminal);
        }
    }

    /**
     * Pure target state and execution phase selected after an operator resolves an
     * {@code OUTCOME_UNKNOWN} tool intent.
     *
     * @param targetState resulting run state after applying the resolution
     * @param nextPhase execution phase stored in the next checkpoint
     */
    public record OutcomeResolutionPlan(RunState targetState, ExecutionPhase nextPhase) {
        /** Rejects null target state or phase values. */
        public OutcomeResolutionPlan {
            Objects.requireNonNull(targetState, "targetState");
            Objects.requireNonNull(nextPhase, "nextPhase");
        }
    }

    /**
     * Plans the post-resolution run state and execution phase consistently across stores.
     *
     * <p>Preserves an earlier {@link OutcomeDisposition#TERMINATE_RUN} decision recorded on a
     * sibling intent so parallel batches never lose termination intent when another sibling is
     * resolved last. {@link OutcomeDisposition#AUTHORIZE_RETRY} rejection under cancellation is
     * enforced separately by {@link #verifyResolveUnknownOutcome}.
     */
    public static OutcomeResolutionPlan planOutcomeResolution(
            StoredRun run, List<ToolIntent> batchIntents, OutcomeDisposition currentDisposition) {
        Objects.requireNonNull(run, "run");
        Objects.requireNonNull(batchIntents, "batchIntents");
        Objects.requireNonNull(currentDisposition, "currentDisposition");
        if (hasRemainingOutcomeUnknown(batchIntents)) {
            return new OutcomeResolutionPlan(RunState.OUTCOME_UNKNOWN, ExecutionPhase.EXECUTE_TOOLS);
        }
        if (currentDisposition == OutcomeDisposition.TERMINATE_RUN
                || hasTerminateRunResolution(batchIntents)) {
            return new OutcomeResolutionPlan(RunState.FAILED, ExecutionPhase.FINALIZE_RUN);
        }
        if (run.isCancelRequested()) {
            return new OutcomeResolutionPlan(RunState.CANCEL_REQUESTED, ExecutionPhase.FINALIZE_RUN);
        }
        return new OutcomeResolutionPlan(RunState.RUNNING, ExecutionPhase.EXECUTE_TOOLS);
    }

    /**
     * Verifies a parent run is eligible to admit a new child run, rejecting missing, terminal, or
     * cancelled or failed parents (including {@code RUNNING} parents carrying a durable cancellation
     * intent). {@code COMPLETED} parents remain eligible to match the public {@code spawnChild} API.
     */
    public static void verifyParentForChildAdmission(StoredRun parent, Instant now) {
        Objects.requireNonNull(now, "now");
        if (parent == null) {
            throw JaException.invalidArgument("Parent run must exist to admit a child run");
        }
        if (parent.state() == RunState.CANCELLED || parent.state() == RunState.FAILED) {
            throw new SessionConflictException(
                    parent.sessionId(),
                    "Cannot admit child run for cancelled/failed parent run '"
                            + parent.runId() + "' (state=" + parent.state() + ")");
        }
        if (parent.state() == RunState.OUTCOME_UNKNOWN) {
            throw new SessionConflictException(
                    parent.sessionId(),
                    "Cannot admit child run for parent run '"
                            + parent.runId() + "' while tool outcome is unknown");
        }
        if (parent.state() == RunState.CANCEL_REQUESTED || parent.isCancelRequested()) {
            throw new SessionConflictException(
                    parent.sessionId(),
                    "Cannot admit child run for parent run '"
                            + parent.runId() + "' because cancellation has been requested");
        }
    }

    /**
     * Evaluates a {@link CancelRequest} under the single cross-store cancellation matrix so Memory,
     * JSONL, and JDBC stores never diverge.
     *
     * <p>Key invariants enforced here:
     * <ul>
     *   <li>Terminal runs return idempotently with {@code newlyRequested=false, terminal=true}.
     *   <li>Persisted {@link CancellationIntent} values are monotonic and never overwritten.
     *   <li>While a run is {@code RUNNING} (or another owner holds a live unexpired lease),
     *       callers must never mutate {@code ownerId}, {@code generation}, or {@code run_revision};
     *       the owner observes cancellation via {@link RenewResult#isCancelRequested()} and closes
     *       safely.
     *   <li>{@code OUTCOME_UNKNOWN} always remains {@code OUTCOME_UNKNOWN} pending operator review.
     *   <li>{@code ACCEPTED} without a live lease converges directly to {@code CANCELLED};
     *       {@code SUSPENDED} closes any open suspension batch and converges to {@code CANCELLED}
     *       when no live lease exists.
     * </ul>
     */
    public static CancelPlan planCancel(StoredRun run, CancelRequest request, Instant now) {
        Objects.requireNonNull(run, "run");
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(now, "now");
        if (!run.key().equals(request.runKey())) {
            throw JaException.invalidArgument("CancelRequest runKey must match target run key");
        }
        if (run.state().isTerminal()) {
            return new CancelPlan(run.state(), run.cancellation(), false, true, false);
        }
        boolean newlyRequested = run.cancellation() == null;
        CancellationIntent effective = newlyRequested
                ? new CancellationIntent(
                        request.operationKey(),
                        request.actor(),
                        request.reason(),
                        now.truncatedTo(ChronoUnit.MILLIS))
                : run.cancellation();
        boolean hasLiveLease = run.fence() != null && !run.fence().isExpiredAt(now);
        return switch (run.state()) {
            case OUTCOME_UNKNOWN -> new CancelPlan(
                    RunState.OUTCOME_UNKNOWN, effective, newlyRequested, false, false);
            case SUSPENDED -> new CancelPlan(
                    hasLiveLease ? RunState.SUSPENDED : RunState.CANCELLED,
                    effective,
                    newlyRequested,
                    !hasLiveLease,
                    true);
            case ACCEPTED -> new CancelPlan(
                    hasLiveLease ? RunState.ACCEPTED : RunState.CANCELLED,
                    effective,
                    newlyRequested,
                    !hasLiveLease,
                    false);
            case RUNNING, CANCEL_REQUESTED -> new CancelPlan(
                    run.state(), effective, newlyRequested, false, false);
            default -> new CancelPlan(run.state(), effective, newlyRequested, true, false);
        };
    }

    /**
     * Preserves an already-persisted {@link CancellationIntent} monotonically so subsequent
     * execution commits can never clear or overwrite an earlier cancellation request.
     */
    public static CancellationIntent preserveCancellation(
            CancellationIntent existing, CancellationIntent incoming) {
        return existing != null ? existing : incoming;
    }

    /**
     * Evaluates lease renewal consistently across all stores.
     *
     * <p>When the fence owner and generation match and the lease is unexpired on a non-terminal
     * run, renewal always extends {@code leaseUntil} even if cancellation was requested, returning
     * {@link RenewResult#cancelRequested} so the owning node finishes cleanup without losing
     * exclusive ownership.
     */
    public static RenewResult evaluateRenew(
            StoredRun run, ExecutionFence requestedFence, Instant now, Instant newLeaseUntil) {
        Objects.requireNonNull(requestedFence, "requestedFence");
        Objects.requireNonNull(now, "now");
        Objects.requireNonNull(newLeaseUntil, "newLeaseUntil");
        if (run == null
                || run.state().isTerminal()
                || run.fence() == null
                || !run.fence().matches(requestedFence.ownerId(), requestedFence.generation())
                || run.fence().isExpiredAt(now)) {
            return RenewResult.fenceLost();
        }
        ExecutionFence renewed = new ExecutionFence(
                run.fence().ownerId(),
                run.fence().generation(),
                newLeaseUntil.truncatedTo(ChronoUnit.MILLIS));
        if (run.isCancelRequested()) {
            CancellationIntent intent = run.cancellation() != null
                    ? run.cancellation()
                    : new CancellationIntent(
                            "legacy-cancel",
                            "system",
                            "legacy CANCEL_REQUESTED state",
                            run.updatedAt());
            return RenewResult.cancelRequested(renewed, intent);
        }
        return RenewResult.renewed(renewed);
    }

    /**
     * Rejects starting a {@code PREPARED} tool intent when cancellation has already been requested
     * so no new external side effect begins after cancellation is accepted.
     */
    public static void verifyToolStartAllowed(StoredRun run, ToolIntent intent) {
        Objects.requireNonNull(run, "run");
        Objects.requireNonNull(intent, "intent");
        if (intent.state() == ToolIntentState.PREPARED && run.isCancelRequested()) {
            throw JaException.cancelled(
                    "Cannot start tool intent '" + intent.intentId()
                            + "' because cancellation has been requested for run '"
                            + run.runId() + "'");
        }
    }

    /**
     * Validates a tool intent result transition while explicitly permitting already-{@code RUNNING}
     * intents (including non-{@code SAFE} tools) to persist their confirmed outcome even after a
     * {@link CancellationIntent} has been recorded.
     */
    public static void verifyToolResultCommitAllowed(
            StoredRun run, ToolIntent existing, ToolIntentState targetState) {
        Objects.requireNonNull(run, "run");
        Objects.requireNonNull(existing, "existing");
        Objects.requireNonNull(targetState, "targetState");
        existing.state().transitionTo(targetState);
    }

    /**
     * Returns {@code true} when any intent in {@code intents} remains in
     * {@link ToolIntentState#OUTCOME_UNKNOWN}, preventing premature resumption of parallel batches.
     */
    public static boolean hasRemainingOutcomeUnknown(Collection<ToolIntent> intents) {
        Objects.requireNonNull(intents, "intents");
        for (ToolIntent intent : intents) {
            if (intent != null && intent.state() == ToolIntentState.OUTCOME_UNKNOWN) {
                return true;
            }
        }
        return false;
    }

    /**
     * Detects sibling intents already resolved with a {@link OutcomeDisposition#TERMINATE_RUN}
     * marker (failed, operator-resolved, error result with {@code terminate=true}).
     */
    private static boolean hasTerminateRunResolution(Collection<ToolIntent> intents) {
        for (ToolIntent intent : intents) {
            if (intent != null
                    && intent.state() == ToolIntentState.FAILED
                    && intent.resolutionActor() != null
                    && intent.result() != null
                    && intent.result().isError()
                    && intent.result().terminate()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Prevents leaving {@link RunState#OUTCOME_UNKNOWN} while sibling intents in the same batch
     * still await operator resolution.
     */
    public static void verifyNoRemainingOutcomeUnknownForResume(
            StoredRun run, Collection<ToolIntent> batchIntents, RunState targetState) {
        Objects.requireNonNull(run, "run");
        Objects.requireNonNull(batchIntents, "batchIntents");
        Objects.requireNonNull(targetState, "targetState");
        if (targetState != RunState.OUTCOME_UNKNOWN && hasRemainingOutcomeUnknown(batchIntents)) {
            throw JaException.runOutcomeUnknown(
                    "Run '" + run.runId()
                            + "' cannot transition to " + targetState
                            + " while sibling tool intents remain OUTCOME_UNKNOWN");
        }
    }

    /**
     * Enforces that manual outcome resolution applies strictly when both the run and target tool
     * intent are in {@code OUTCOME_UNKNOWN}, and blocks {@link OutcomeDisposition#AUTHORIZE_RETRY}
     * once cancellation has been requested.
     */
    public static void verifyResolveUnknownOutcome(
            StoredRun run, ToolIntent current, RunCommit.ResolveUnknownOutcome commit) {
        Objects.requireNonNull(run, "run");
        Objects.requireNonNull(current, "current");
        Objects.requireNonNull(commit, "commit");
        if (run.state() != RunState.OUTCOME_UNKNOWN) {
            throw JaException.runOutcomeUnknown(
                    "Run '" + run.runId() + "' is not in OUTCOME_UNKNOWN state (actual: "
                            + run.state() + ")");
        }
        if (current.state() != ToolIntentState.OUTCOME_UNKNOWN) {
            throw JaException.runOutcomeUnknown(
                    "ToolIntent '" + current.intentId()
                            + "' is not in OUTCOME_UNKNOWN state (actual: " + current.state() + ")");
        }
        if (run.isCancelRequested()
                && commit.resolution().disposition() == OutcomeDisposition.AUTHORIZE_RETRY) {
            throw JaException.cancelled(
                    "Cannot AUTHORIZE_RETRY for tool intent '" + current.intentId()
                            + "' because cancellation has been requested for run '"
                            + run.runId() + "'");
        }
    }

    /**
     * Computes a canonical SHA-256 fingerprint over every semantic field of an operator outcome
     * resolution so idempotent retries match and altered payloads (including {@code reason} or
     * {@code confirmedResult}) conflict cleanly.
     */
    public static String resolutionFingerprint(OutcomeResolutionRequest resolution) {
        Objects.requireNonNull(resolution, "resolution");
        StringBuilder canonical = new StringBuilder(128);
        appendLengthPrefixed(canonical, resolution.batchId());
        appendLengthPrefixed(canonical, Integer.toString(resolution.callIndex()));
        appendLengthPrefixed(canonical, resolution.disposition().name());
        appendLengthPrefixed(canonical, resolution.actor());
        appendLengthPrefixed(canonical, resolution.reason());
        ToolResult confirmed = resolution.confirmedResult();
        if (confirmed == null) {
            canonical.append("null;");
        } else {
            canonical.append("res;");
            appendLengthPrefixed(canonical, confirmed.text());
            canonical.append(confirmed.isError()).append(';');
            canonical.append(confirmed.terminate()).append(';');
            if (confirmed.details() == null) {
                canonical.append("null;");
            } else {
                appendCanonicalJson(canonical, confirmed.details());
                canonical.append(';');
            }
        }
        return sha256Hex(canonical.toString());
    }

    /**
     * Preserves store-authoritative fencing generation and manual-resolution provenance when
     * {@code CommitToolBatch} writes an executor's intent snapshot over an existing row.
     */
    public static ToolIntent preserveAuthoritativeAudit(ToolIntent existing, ToolIntent incoming) {
        Objects.requireNonNull(incoming, "incoming");
        if (existing == null) {
            return incoming;
        }
        long generation = Math.max(existing.generation(), incoming.generation());
        String resolutionActor = existing.resolutionActor() != null
                ? existing.resolutionActor()
                : incoming.resolutionActor();
        String resolutionReason = existing.resolutionReason() != null
                ? existing.resolutionReason()
                : incoming.resolutionReason();
        ToolOrigin origin = existing.origin();
        if (generation == incoming.generation()
                && Objects.equals(resolutionActor, incoming.resolutionActor())
                && Objects.equals(resolutionReason, incoming.resolutionReason())
                && Objects.equals(origin, incoming.origin())) {
            return incoming;
        }
        return new ToolIntent(
                incoming.run(),
                incoming.batchId(),
                incoming.callIndex(),
                incoming.toolCallId(),
                incoming.toolName(),
                incoming.arguments(),
                incoming.toolFingerprint(),
                incoming.replayPolicy(),
                incoming.executionKey(),
                incoming.state(),
                incoming.attempt(),
                generation,
                incoming.result(),
                resolutionActor,
                resolutionReason,
                incoming.updatedAt(),
                origin,
                incoming.projectedResult());
    }

    /**
     * Validates that every intent belongs to {@code runKey} with unique {@code intentId} and
     * {@code executionKey}, returning a deterministically ordered immutable copy.
     */
    public static List<ToolIntent> validateIntentsForRun(RunKey runKey, List<ToolIntent> raw) {
        Objects.requireNonNull(runKey, "runKey");
        Objects.requireNonNull(raw, "intents");
        List<ToolIntent> sorted = new ArrayList<>(raw.size());
        Set<String> seenPositions = new HashSet<>();
        Set<String> seenKeys = new HashSet<>();
        for (ToolIntent intent : raw) {
            Objects.requireNonNull(intent, "intent");
            if (!runKey.equals(intent.run())) {
                throw JaException.invalidArgument("ToolIntent runKey must match commit runKey");
            }
            if (!seenPositions.add(intent.intentId())) {
                throw JaException.invalidArgument("Duplicate ToolIntent position: " + intent.intentId());
            }
            if (!seenKeys.add(intent.executionKey())) {
                throw JaException.invalidArgument(
                        "Duplicate ToolIntent executionKey in commit: " + intent.executionKey());
            }
            sorted.add(intent);
        }
        sorted.sort(INTENT_ORDER);
        return List.copyOf(sorted);
    }

    /** Appends a length-prefixed string token to avoid delimiter collision in canonical hashes. */
    private static void appendLengthPrefixed(StringBuilder out, String value) {
        out.append(value.length()).append(':').append(value).append(';');
    }

    /** Emits JSON canonically with sorted object keys so map order never affects hash equality. */
    private static void appendCanonicalJson(StringBuilder out, JsonValue value) {
        if (value instanceof JsonNull) {
            out.append("null");
        } else if (value instanceof JsonBoolean b) {
            out.append(b.value());
        } else if (value instanceof JsonNumber n) {
            out.append("n:").append(n.value());
        } else if (value instanceof JsonString s) {
            out.append("s:");
            appendLengthPrefixed(out, s.value());
        } else if (value instanceof JsonArray array) {
            out.append('[');
            for (JsonValue item : array.values()) {
                appendCanonicalJson(out, item);
                out.append(',');
            }
            out.append(']');
        } else if (value instanceof JsonObject object) {
            out.append('{');
            TreeMap<String, JsonValue> sorted = new TreeMap<>(object.fields());
            sorted.forEach((key, item) -> {
                appendLengthPrefixed(out, key);
                appendCanonicalJson(out, item);
                out.append(',');
            });
            out.append('}');
        } else {
            appendLengthPrefixed(out, value.toString());
        }
    }

    /** Computes a lowercase hexadecimal SHA-256 digest of UTF-8 text. */
    private static String sha256Hex(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is required by the Java platform", error);
        }
    }
}
