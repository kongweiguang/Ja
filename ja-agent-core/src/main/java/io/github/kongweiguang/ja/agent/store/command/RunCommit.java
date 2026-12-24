/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store.command;

import io.github.kongweiguang.ja.agent.session.EntryBatch;
import io.github.kongweiguang.ja.agent.store.JournalEventDraft;
import io.github.kongweiguang.ja.agent.store.RunExecutionStore;
import io.github.kongweiguang.ja.agent.store.StoredRun;

import io.github.kongweiguang.ja.agent.execution.ExecutionPhase;
import io.github.kongweiguang.ja.agent.execution.RunCheckpoint;
import io.github.kongweiguang.ja.agent.governance.RunAccounting;
import io.github.kongweiguang.ja.agent.execution.intent.OutcomeResolutionRequest;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntent;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntentState;
import io.github.kongweiguang.ja.agent.run.ExecutionFence;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.agent.tool.ToolResult;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import java.util.List;
import java.util.Objects;

/**
 * Closed union of atomic runtime commits executed by {@link RunExecutionStore#commit(RunCommit)}.
 *
 * <p>Every mutation carries optimistic revision, expected tip, execution fence, and milestone
 * journal drafts so stores enforce one lock order ({@code Session -> Run -> Checkpoint ->
 * Intent/Suspension -> Journal}) inside a single transaction.
 *
 * @author kongweiguang
 */
public sealed interface RunCommit permits
        RunCommit.AdvancePhase,
        RunCommit.CommitModelResponse,
        RunCommit.PrepareToolBatch,
        RunCommit.RecordToolIntentRunning,
        RunCommit.CommitToolIntentResult,
        RunCommit.CommitToolBatch,
        RunCommit.ResolveUnknownOutcome,
        RunCommit.CommitCompaction,
        RunCommit.FinishRun {
    /** Returns the target tenant-scoped run identity. */
    RunKey runKey();

    /** Returns the expected durable run revision for compare-and-set validation. */
    long expectedRevision();

    /** Returns the expected active tip entry id, or {@code null} for an empty tree. */
    String expectedTipEntryId();

    /** Returns the execution fence authorizing this write. */
    ExecutionFence fence();

    /** Returns milestone journal event drafts appended atomically with this commit. */
    List<JournalEventDraft> events();

    /** Advances run state, phase, and checkpoint without appending conversation entries. */
    record AdvancePhase(
            RunKey runKey,
            long expectedRevision,
            String expectedTipEntryId,
            ExecutionFence fence,
            ExecutionPhase targetPhase,
            RunState targetState,
            RunCheckpoint checkpoint,
            List<JournalEventDraft> events) implements RunCommit {
        /** Validates common commit preconditions and target transition fields. */
        public AdvancePhase {
            runKey = requireKey(runKey);
            requireRevision(expectedRevision);
            expectedTipEntryId = optionalText(expectedTipEntryId, "expectedTipEntryId");
            fence = Objects.requireNonNull(fence, "fence");
            targetPhase = Objects.requireNonNull(targetPhase, "targetPhase");
            targetState = Objects.requireNonNull(targetState, "targetState");
            checkpoint = Objects.requireNonNull(checkpoint, "checkpoint");
            events = List.copyOf(Objects.requireNonNull(events, "events"));
        }
    }

    /** Atomically commits assistant output entries, accounting, phase transition, and checkpoint. */
    record CommitModelResponse(
            RunKey runKey,
            long expectedRevision,
            String expectedTipEntryId,
            ExecutionFence fence,
            EntryBatch entries,
            RunState targetState,
            ExecutionPhase nextPhase,
            RunCheckpoint checkpoint,
            RunAccounting accounting,
            List<JournalEventDraft> events) implements RunCommit {
        /** Validates common commit preconditions, batch payload, accounting, and checkpoint. */
        public CommitModelResponse {
            runKey = requireKey(runKey);
            requireRevision(expectedRevision);
            expectedTipEntryId = optionalText(expectedTipEntryId, "expectedTipEntryId");
            fence = Objects.requireNonNull(fence, "fence");
            entries = Objects.requireNonNull(entries, "entries");
            targetState = Objects.requireNonNull(targetState, "targetState");
            nextPhase = Objects.requireNonNull(nextPhase, "nextPhase");
            checkpoint = Objects.requireNonNull(checkpoint, "checkpoint");
            accounting = Objects.requireNonNull(accounting, "accounting");
            events = List.copyOf(Objects.requireNonNull(events, "events"));
        }
    }

    /**
     * Atomically freezes prepared tool intents for every tool batch before execution starts,
     * optionally opening a {@link SuspensionBatch} and transitioning the run to {@code SUSPENDED}.
     *
     * <p>Unifying ordinary and suspended tool batches under one durable commit eliminates the
     * in-memory-only execution gap where a mid-batch crash would skip unpersisted tool intents.
     */
    record PrepareToolBatch(
            RunKey runKey,
            long expectedRevision,
            String expectedTipEntryId,
            ExecutionFence fence,
            EntryBatch entries,
            List<ToolIntent> intents,
            SuspensionBatch suspension,
            RunState targetState,
            ExecutionPhase nextPhase,
            RunCheckpoint checkpoint,
            List<JournalEventDraft> events) implements RunCommit {
        /** Validates common commit preconditions, suspension/state coherence, and freezes lists. */
        public PrepareToolBatch {
            runKey = requireKey(runKey);
            requireRevision(expectedRevision);
            expectedTipEntryId = optionalText(expectedTipEntryId, "expectedTipEntryId");
            fence = Objects.requireNonNull(fence, "fence");
            entries = Objects.requireNonNull(entries, "entries");
            intents = List.copyOf(Objects.requireNonNull(intents, "intents"));
            targetState = Objects.requireNonNull(targetState, "targetState");
            nextPhase = Objects.requireNonNull(nextPhase, "nextPhase");
            checkpoint = Objects.requireNonNull(checkpoint, "checkpoint");
            events = List.copyOf(Objects.requireNonNull(events, "events"));
            if (suspension != null && targetState != RunState.SUSPENDED) {
                throw new IllegalArgumentException("targetState must be SUSPENDED when opening a suspension");
            }
            if (suspension == null && targetState == RunState.SUSPENDED) {
                throw new IllegalArgumentException("suspension cannot be null when targetState is SUSPENDED");
            }
        }
    }

    /** Marks one prepared tool intent as {@code RUNNING} before dispatching any external side effect. */
    record RecordToolIntentRunning(
            RunKey runKey,
            long expectedRevision,
            String expectedTipEntryId,
            ExecutionFence fence,
            String batchId,
            int callIndex,
            int attempt,
            List<JournalEventDraft> events,
            boolean chargeToolBudget) implements RunCommit {
        /** Backward-compatible constructor charging the tool budget by default. */
        public RecordToolIntentRunning(
                RunKey runKey,
                long expectedRevision,
                String expectedTipEntryId,
                ExecutionFence fence,
                String batchId,
                int callIndex,
                int attempt,
                List<JournalEventDraft> events) {
            this(
                    runKey,
                    expectedRevision,
                    expectedTipEntryId,
                    fence,
                    batchId,
                    callIndex,
                    attempt,
                    events,
                    true);
        }

        /** Validates common commit preconditions and tool intent coordinates. */
        public RecordToolIntentRunning {
            runKey = requireKey(runKey);
            requireRevision(expectedRevision);
            expectedTipEntryId = optionalText(expectedTipEntryId, "expectedTipEntryId");
            fence = Objects.requireNonNull(fence, "fence");
            batchId = requireText(batchId, "batchId");
            if (callIndex < 0) {
                throw new IllegalArgumentException("callIndex cannot be negative");
            }
            if (attempt < 1) {
                throw new IllegalArgumentException("attempt must be positive");
            }
            events = List.copyOf(Objects.requireNonNull(events, "events"));
        }
    }

    /**
     * Records one tool intent's execution outcome (with nullable result for {@code OUTCOME_UNKNOWN})
     * and optional bounded safe {@code projectedResult} kept separate from the durable business
     * receipt so replay never loses raw audit fidelity or leaks unbounded payloads.
     */
    record CommitToolIntentResult(
            RunKey runKey,
            long expectedRevision,
            String expectedTipEntryId,
            ExecutionFence fence,
            String batchId,
            int callIndex,
            ToolIntentState state,
            ToolResult result,
            List<JournalEventDraft> events,
            ToolResult projectedResult) implements RunCommit {
        /** Backward-compatible constructor omitting a separate projected result. */
        public CommitToolIntentResult(
                RunKey runKey,
                long expectedRevision,
                String expectedTipEntryId,
                ExecutionFence fence,
                String batchId,
                int callIndex,
                ToolIntentState state,
                ToolResult result,
                List<JournalEventDraft> events) {
            this(
                    runKey,
                    expectedRevision,
                    expectedTipEntryId,
                    fence,
                    batchId,
                    callIndex,
                    state,
                    result,
                    events,
                    null);
        }

        /** Validates common commit preconditions and target intent state. */
        public CommitToolIntentResult {
            runKey = requireKey(runKey);
            requireRevision(expectedRevision);
            expectedTipEntryId = optionalText(expectedTipEntryId, "expectedTipEntryId");
            fence = Objects.requireNonNull(fence, "fence");
            batchId = requireText(batchId, "batchId");
            if (callIndex < 0) {
                throw new IllegalArgumentException("callIndex cannot be negative");
            }
            state = Objects.requireNonNull(state, "state");
            events = List.copyOf(Objects.requireNonNull(events, "events"));
        }
    }

    /**
     * Atomically closes a tool batch in original order, optionally consuming its suspension batch
     * and recording terminal failure/cancellation intent metadata in the same transaction.
     *
     * <p>Passing {@code targetState}, {@code errorCode}, and {@code errorMessage} when transitioning
     * to {@link ExecutionPhase#FINALIZE_RUN} eliminates the crash window where a restarted worker
     * would otherwise observe {@code RUNNING + errorCode=null + FINALIZE_RUN} and misreport the
     * run as {@code COMPLETED}.
     */
    record CommitToolBatch(
            RunKey runKey,
            long expectedRevision,
            String expectedTipEntryId,
            ExecutionFence fence,
            EntryBatch toolResultsBatch,
            List<ToolIntent> intents,
            String consumedSuspensionBatchId,
            ExecutionPhase nextPhase,
            RunCheckpoint checkpoint,
            RunAccounting accounting,
            List<JournalEventDraft> events,
            RunState targetState,
            String errorCode,
            String errorMessage) implements RunCommit {
        /** Creates a batch commit preserving the run's current state and error metadata. */
        public CommitToolBatch(
                RunKey runKey,
                long expectedRevision,
                String expectedTipEntryId,
                ExecutionFence fence,
                EntryBatch toolResultsBatch,
                List<ToolIntent> intents,
                String consumedSuspensionBatchId,
                ExecutionPhase nextPhase,
                RunCheckpoint checkpoint,
                RunAccounting accounting,
                List<JournalEventDraft> events) {
            this(
                    runKey,
                    expectedRevision,
                    expectedTipEntryId,
                    fence,
                    toolResultsBatch,
                    intents,
                    consumedSuspensionBatchId,
                    nextPhase,
                    checkpoint,
                    accounting,
                    events,
                    null,
                    null,
                    null);
        }

        /** Validates common commit preconditions, batch entries, intents, and checkpoint. */
        public CommitToolBatch {
            runKey = requireKey(runKey);
            requireRevision(expectedRevision);
            expectedTipEntryId = optionalText(expectedTipEntryId, "expectedTipEntryId");
            fence = Objects.requireNonNull(fence, "fence");
            toolResultsBatch = Objects.requireNonNull(toolResultsBatch, "toolResultsBatch");
            intents = List.copyOf(Objects.requireNonNull(intents, "intents"));
            consumedSuspensionBatchId = optionalText(consumedSuspensionBatchId, "consumedSuspensionBatchId");
            nextPhase = Objects.requireNonNull(nextPhase, "nextPhase");
            checkpoint = Objects.requireNonNull(checkpoint, "checkpoint");
            accounting = Objects.requireNonNull(accounting, "accounting");
            events = List.copyOf(Objects.requireNonNull(events, "events"));
            errorCode = optionalText(errorCode, "errorCode");
            if (targetState != null && targetState.isTerminal()) {
                throw new IllegalArgumentException(
                        "CommitToolBatch targetState cannot be terminal; use FinishRun");
            }
        }
    }

    /** Applies an explicit operator disposition to an {@code OUTCOME_UNKNOWN} tool intent and run. */
    record ResolveUnknownOutcome(
            RunKey runKey,
            long expectedRevision,
            String expectedTipEntryId,
            ExecutionFence fence,
            OutcomeResolutionRequest resolution,
            ToolIntent updatedIntent,
            RunState targetState,
            ExecutionPhase nextPhase,
            RunCheckpoint checkpoint,
            List<JournalEventDraft> events) implements RunCommit {
        /** Validates common commit preconditions and operator resolution payload. */
        public ResolveUnknownOutcome {
            runKey = requireKey(runKey);
            requireRevision(expectedRevision);
            expectedTipEntryId = optionalText(expectedTipEntryId, "expectedTipEntryId");
            fence = Objects.requireNonNull(fence, "fence");
            resolution = Objects.requireNonNull(resolution, "resolution");
            updatedIntent = Objects.requireNonNull(updatedIntent, "updatedIntent");
            targetState = Objects.requireNonNull(targetState, "targetState");
            nextPhase = Objects.requireNonNull(nextPhase, "nextPhase");
            checkpoint = Objects.requireNonNull(checkpoint, "checkpoint");
            events = List.copyOf(Objects.requireNonNull(events, "events"));
        }
    }

    /** Atomically commits an append-only compaction boundary, updated checkpoint, and accounting. */
    record CommitCompaction(
            RunKey runKey,
            long expectedRevision,
            String expectedTipEntryId,
            ExecutionFence fence,
            EntryBatch compactionEntry,
            RunCheckpoint checkpoint,
            RunAccounting accounting,
            List<JournalEventDraft> events) implements RunCommit {
        /** Validates common commit preconditions, compaction batch, checkpoint, and accounting. */
        public CommitCompaction {
            runKey = requireKey(runKey);
            requireRevision(expectedRevision);
            expectedTipEntryId = optionalText(expectedTipEntryId, "expectedTipEntryId");
            fence = Objects.requireNonNull(fence, "fence");
            compactionEntry = Objects.requireNonNull(compactionEntry, "compactionEntry");
            checkpoint = Objects.requireNonNull(checkpoint, "checkpoint");
            accounting = Objects.requireNonNull(accounting, "accounting");
            events = List.copyOf(Objects.requireNonNull(events, "events"));
        }
    }

    /** Atomically persists terminal run state, final entries, and releases the session write slot. */
    record FinishRun(
            RunKey runKey,
            long expectedRevision,
            String expectedTipEntryId,
            ExecutionFence fence,
            EntryBatch finalBatch,
            StoredRun terminalRun,
            String errorCode,
            String errorMessage,
            JsonObject terminalResultJson,
            List<JournalEventDraft> events) implements RunCommit {
        /** Validates common commit preconditions and terminal run identity alignment. */
        public FinishRun {
            runKey = requireKey(runKey);
            requireRevision(expectedRevision);
            expectedTipEntryId = optionalText(expectedTipEntryId, "expectedTipEntryId");
            fence = Objects.requireNonNull(fence, "fence");
            finalBatch = Objects.requireNonNull(finalBatch, "finalBatch");
            terminalRun = Objects.requireNonNull(terminalRun, "terminalRun");
            errorCode = optionalText(errorCode, "errorCode");
            events = List.copyOf(Objects.requireNonNull(events, "events"));
            if (!runKey.equals(terminalRun.key())) {
                throw new IllegalArgumentException("terminalRun key must match commit runKey");
            }
        }
    }

    /** Rejects a missing run key across all commit permits. */
    private static RunKey requireKey(RunKey runKey) {
        return Objects.requireNonNull(runKey, "runKey");
    }

    /** Rejects negative optimistic-lock revisions. */
    private static void requireRevision(long expectedRevision) {
        if (expectedRevision < 0L) {
            throw new IllegalArgumentException("expectedRevision cannot be negative");
        }
    }

    /** Requires a non-null, non-blank identifier. */
    private static String requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " cannot be blank");
        }
        return value;
    }

    /** Allows null while rejecting blank optional identifiers. */
    private static String optionalText(String value, String name) {
        if (value == null) {
            return null;
        }
        return requireText(value, name);
    }
}
