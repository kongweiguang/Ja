/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.testkit;

import io.github.kongweiguang.ja.agent.execution.ExecutionPhase;
import io.github.kongweiguang.ja.agent.execution.OutputProgress;
import io.github.kongweiguang.ja.agent.execution.PendingQueues;
import io.github.kongweiguang.ja.agent.execution.RunCheckpoint;
import io.github.kongweiguang.ja.agent.execution.TurnSnapshot;
import io.github.kongweiguang.ja.agent.governance.RunAccounting;
import io.github.kongweiguang.ja.agent.execution.intent.OutcomeDisposition;
import io.github.kongweiguang.ja.agent.execution.intent.OutcomeResolutionRequest;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntent;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntentState;
import io.github.kongweiguang.ja.agent.profile.RunProfile;
import io.github.kongweiguang.ja.agent.profile.RunProfileSnapshot;
import io.github.kongweiguang.ja.agent.run.ExecutionFence;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.store.AgentStore;
import io.github.kongweiguang.ja.agent.store.CancelRequest;
import io.github.kongweiguang.ja.agent.store.CancelResult;
import io.github.kongweiguang.ja.agent.store.DueSuspensionCursor;
import io.github.kongweiguang.ja.agent.store.LeaseStatus;
import io.github.kongweiguang.ja.agent.store.RecoveryCursor;
import io.github.kongweiguang.ja.agent.store.RenewResult;
import io.github.kongweiguang.ja.agent.store.RetentionBatchResult;
import io.github.kongweiguang.ja.agent.store.RunStatus;
import io.github.kongweiguang.ja.agent.store.codec.StoreRecordCodec;
import io.github.kongweiguang.ja.agent.store.command.ChildRunAdmission;
import io.github.kongweiguang.ja.agent.store.command.CommitResult;
import io.github.kongweiguang.ja.agent.context.CompactionPayload;
import io.github.kongweiguang.ja.agent.session.EntryBatch;
import io.github.kongweiguang.ja.agent.store.JournalEvent;
import io.github.kongweiguang.ja.agent.store.JournalEventDraft;
import io.github.kongweiguang.ja.agent.store.command.RunCommit;
import io.github.kongweiguang.ja.agent.session.SessionBusyException;
import io.github.kongweiguang.ja.agent.session.SessionConflictException;
import io.github.kongweiguang.ja.agent.session.SessionEntry;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.session.SessionReadView;
import io.github.kongweiguang.ja.agent.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.session.SessionTree;
import io.github.kongweiguang.ja.agent.store.command.StartRunCommand;
import io.github.kongweiguang.ja.agent.store.StoredOperation;
import io.github.kongweiguang.ja.agent.store.StoredRun;
import io.github.kongweiguang.ja.agent.store.command.SuspensionSubmitResult;
import io.github.kongweiguang.ja.agent.store.transition.RunTransitionRules;
import io.github.kongweiguang.ja.agent.subrun.InitialContextSeed;
import io.github.kongweiguang.ja.agent.suspension.ApprovalAnswer;
import io.github.kongweiguang.ja.agent.suspension.ApprovalRequest;
import io.github.kongweiguang.ja.agent.suspension.DueSuspension;
import io.github.kongweiguang.ja.agent.suspension.InputRequest;
import io.github.kongweiguang.ja.agent.suspension.ItemState;
import io.github.kongweiguang.ja.agent.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.agent.suspension.SuspensionItem;
import io.github.kongweiguang.ja.agent.suspension.SuspensionState;
import io.github.kongweiguang.ja.agent.suspension.SuspensionSubmission;
import io.github.kongweiguang.ja.agent.tool.ReplayPolicy;
import io.github.kongweiguang.ja.agent.tool.ToolOrigin;
import io.github.kongweiguang.ja.agent.tool.ToolResult;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.TextContent;
import io.github.kongweiguang.ja.ai.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.model.UserMessage;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Reusable JUnit 5 conformance test suite verifying that any {@link AgentStore} adapter satisfies
 * all five Ja 1.0 storage port contracts ({@code SessionStore}, {@code RunExecutionStore},
 * {@code SuspensionStore}, {@code RunEventJournal}, and {@code SessionMaintenanceStore}).
 *
 * <p>Adapters extend this class, implement {@link #createStore()}, and optionally override
 * {@link #closeStore(AgentStore)} to release external resources such as JDBC pools or temp dirs.
 *
 * @author kongweiguang
 */
public abstract class StoreContract {
    private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
    private static final String SYSTEM_EXPIRY_ACTOR = "system:expiry";
    private static final ModelRef TEST_MODEL = ModelRef.mock("contract-model");

    private AgentStore store;

    /** Supplies a fresh isolated {@link AgentStore} instance for each contract test method. */
    protected abstract AgentStore createStore();

    /** Optional cleanup hook invoked after each contract test method completes. */
    protected void closeStore(AgentStore target) {
        // Default no-op for in-memory adapters.
    }

    /** Creates a fresh store instance before each contract test. */
    @BeforeEach
    void setUpContractStore() {
        store = createStore();
        Assertions.assertNotNull(store, "createStore() must return a non-null AgentStore");
    }

    /** Releases the store instance created for the current contract test. */
    @AfterEach
    void tearDownContractStore() {
        if (store != null) {
            closeStore(store);
            store = null;
        }
    }

    /** Returns the store under test for subclasses adding adapter-specific checks. */
    protected final AgentStore store() {
        return store;
    }

    /** Verifies session creation, lookup, duplicate rejection, and CAS metadata updates. */
    @Test
    void sessionCreateFindUpdateMetadataAndDuplicateRejection() {
        SessionKey key = new SessionKey("tenant-a", "user-1", "s-meta");
        Assertions.assertTrue(store.find(key).isEmpty());

        SessionSnapshot created = store.create(key, "Initial", Map.of("env", "test"));
        Assertions.assertEquals(key, created.key());
        Assertions.assertEquals(0L, created.version());
        Assertions.assertEquals("Initial", created.title());
        Assertions.assertEquals("test", created.metadata().get("env"));
        Assertions.assertTrue(store.find(key).isPresent());

        Assertions.assertThrows(
                SessionConflictException.class,
                () -> store.create(key, "Dup", Map.of()));

        SessionSnapshot updated = store.updateMetadata(
                key, created.version(), "Renamed", Map.of("env", "staging"));
        Assertions.assertEquals(created.version() + 1L, updated.version());
        Assertions.assertEquals("Renamed", updated.title());
        Assertions.assertEquals("staging", updated.metadata().get("env"));

        Assertions.assertThrows(
                SessionConflictException.class,
                () -> store.updateMetadata(key, created.version(), "Stale", Map.of()));
    }

    /** Verifies branching moves only tip and {@code readActive} slices at compaction boundaries. */
    @Test
    void sessionBranchMovesTipAndReadActiveRespectsCompactionBoundary() {
        SessionKey key = SessionKey.of("s-branch");
        store.create(key, "Branching", Map.of());
        RunKey runKey = RunKey.of(key, "run-branch");
        ExecutionFence fence = liveFence("owner-1", 1L, 300L);

        SessionEntry e1 = userEntry("e-1", key, null, 1L, "first");
        CommitResult started = startRun(key, 0L, null, e1, runKey, fence, "op-branch");

        SessionEntry e2 = userEntry("e-2", key, "e-1", 2L, "second");
        RunCheckpoint cp2 = checkpoint(
                runKey, 1L, ExecutionPhase.CALL_MODEL, "e-2", started.run().profile());
        CommitResult afterE2 = store.commit(new RunCommit.CommitModelResponse(
                runKey,
                started.run().revision(),
                "e-1",
                fence,
                EntryBatch.single(e2),
                RunState.RUNNING,
                ExecutionPhase.CALL_MODEL,
                cp2,
                RunAccounting.ZERO,
                List.of(draft("message.end", "e-2"))));

        CompactionPayload payload = new CompactionPayload("e-2", "summary-1", 120L, 40L);
        SessionEntry compaction = SessionEntry.compaction(
                "e-cmp", key.sessionId(), "e-2", 3L, payload, T0.plusSeconds(2L));
        RunCheckpoint cp3 = checkpoint(
                runKey, 2L, ExecutionPhase.CALL_MODEL, "e-cmp", started.run().profile());
        CommitResult afterCmp = store.commit(new RunCommit.CommitCompaction(
                runKey,
                afterE2.run().revision(),
                "e-2",
                fence,
                EntryBatch.single(compaction),
                cp3,
                RunAccounting.ZERO,
                List.of(draft("context.compaction_ended", "e-cmp"))));

        SessionEntry e3 = userEntry("e-3", key, "e-cmp", 4L, "after-compact");
        finishRun(afterCmp, fence, EntryBatch.single(e3), "e-3", RunState.COMPLETED);

        SessionReadView active = store.readActive(key);
        Assertions.assertNotNull(active.boundary());
        Assertions.assertEquals("summary-1", active.boundary().summary());
        Assertions.assertEquals(
                List.of("e-2", "e-3"),
                active.activeEntries().stream().map(SessionEntry::id).toList());

        SessionTree fullTree = store.readTree(key);
        Assertions.assertEquals(4, fullTree.allEntries().size());

        SessionSnapshot branched = store.branch(key, active.session().version(), "e-1");
        Assertions.assertEquals("e-1", branched.tipEntryId());
        SessionReadView afterBranch = store.readActive(key);
        Assertions.assertNull(afterBranch.boundary());
        Assertions.assertEquals(
                List.of("e-1"),
                afterBranch.activeEntries().stream().map(SessionEntry::id).toList());
        Assertions.assertEquals(4, store.readTree(key).allEntries().size());
    }

    /** Verifies run start idempotency replays matching payloads and rejects conflicting reuse. */
    @Test
    void runStartIdempotentReplayAndConflictingOperationKey() {
        SessionKey key = SessionKey.of("s-idem");
        store.create(key, "Idempotency", Map.of());
        RunKey runKey = RunKey.of(key, "run-idem");
        ExecutionFence fence = liveFence("owner-1", 1L, 300L);
        SessionEntry entry = userEntry("e-1", key, null, 1L, "hello");
        StartRunCommand command = buildStartCommand(
                key, 0L, null, entry, runKey, fence, "op-same", "fp-alpha");

        CommitResult first = store.start(command);
        Assertions.assertFalse(first.idempotentReplay());
        Assertions.assertEquals(runKey, first.run().key());
        Assertions.assertEquals(1L, first.journalHighWatermark());

        CommitResult replay = store.start(command);
        Assertions.assertTrue(replay.idempotentReplay());
        Assertions.assertEquals(runKey, replay.run().key());

        StartRunCommand conflicting = buildStartCommand(
                key,
                first.session().version(),
                first.session().tipEntryId(),
                userEntry("e-2", key, "e-1", 2L, "different"),
                RunKey.of(key, "run-idem-2"),
                fence,
                "op-same",
                "fp-beta");
        Assertions.assertThrows(SessionConflictException.class, () -> store.start(conflicting));
    }

    /** Verifies lease claim, generation fencing, renew checks, and stale revision/tip rejection. */
    @Test
    void runClaimRenewFencingAndStaleOwnerRejection() {
        SessionKey key = SessionKey.of("s-fence");
        store.create(key, "Fencing", Map.of());
        RunKey runKey = RunKey.of(key, "run-fence");
        ExecutionFence initialFence = liveFence("owner-1", 1L, 30L);
        CommitResult started = startRun(
                key, 0L, null, userEntry("e-1", key, null, 1L, "hi"), runKey, initialFence, "op-1");

        // Active lease cannot be stolen before expiry.
        Instant now = Instant.now();
        Assertions.assertTrue(store.claim(
                runKey, "owner-2", now.minusSeconds(5L), now.plusSeconds(60L)).isEmpty());

        // Active owner can renew; wrong owner or stale generation cannot.
        RenewResult renewed = store.renew(runKey, initialFence, now.plusSeconds(120L));
        Assertions.assertTrue(renewed.isOwned());
        Assertions.assertEquals(LeaseStatus.RENEWED, renewed.status());
        Assertions.assertEquals(
                LeaseStatus.FENCE_LOST,
                store.renew(runKey, new ExecutionFence("owner-2", 1L, now.plusSeconds(20L)), now.plusSeconds(180L)).status());
        Assertions.assertEquals(
                LeaseStatus.FENCE_LOST,
                store.renew(runKey, new ExecutionFence("owner-1", 0L, now.plusSeconds(20L)), now.plusSeconds(180L)).status());

        // After lease expiry, a new owner claims with a strictly incremented generation.
        ExecutionFence claimed = store.claim(
                runKey, "owner-2", now.plusSeconds(125L), now.plusSeconds(240L)).orElseThrow();
        Assertions.assertEquals("owner-2", claimed.ownerId());
        Assertions.assertTrue(claimed.generation() > initialFence.generation());

        // Stale owner write is fenced out.
        RunCheckpoint cp = checkpoint(
                runKey, 1L, ExecutionPhase.CALL_MODEL, "e-1", started.run().profile());
        Assertions.assertThrows(
                SessionConflictException.class,
                () -> store.commit(new RunCommit.AdvancePhase(
                        runKey,
                        started.run().revision(),
                        "e-1",
                        initialFence,
                        ExecutionPhase.CALL_MODEL,
                        RunState.RUNNING,
                        cp,
                        List.of())));

        // Stale revision is rejected.
        Assertions.assertThrows(
                SessionConflictException.class,
                () -> store.commit(new RunCommit.AdvancePhase(
                        runKey,
                        started.run().revision() + 5L,
                        "e-1",
                        claimed,
                        ExecutionPhase.CALL_MODEL,
                        RunState.RUNNING,
                        cp,
                        List.of())));

        // Stale tip is rejected.
        Assertions.assertThrows(
                SessionConflictException.class,
                () -> store.commit(new RunCommit.AdvancePhase(
                        runKey,
                        started.run().revision(),
                        null,
                        claimed,
                        ExecutionPhase.CALL_MODEL,
                        RunState.RUNNING,
                        cp,
                        List.of())));

        // Current owner with matching revision and tip succeeds.
        CommitResult advanced = store.commit(new RunCommit.AdvancePhase(
                runKey,
                started.run().revision(),
                "e-1",
                claimed,
                ExecutionPhase.CALL_MODEL,
                RunState.RUNNING,
                cp,
                List.of(draft("turn.started", "e-1"))));
        Assertions.assertEquals(RunState.RUNNING, advanced.run().state());
        Assertions.assertEquals(ExecutionPhase.CALL_MODEL, advanced.run().phase());
    }

    /** Verifies finishing a run clears its checkpoint and releases the session write slot. */
    @Test
    void runFinishClearsCheckpointAndReleasesSessionSlot() {
        SessionKey key = SessionKey.of("s-finish");
        store.create(key, "Finish", Map.of());
        RunKey runKey = RunKey.of(key, "run-finish");
        ExecutionFence fence = liveFence("owner-1", 1L, 300L);
        CommitResult started = startRun(
                key, 0L, null, userEntry("e-1", key, null, 1L, "go"), runKey, fence, "op-finish");
        Assertions.assertEquals(runKey.runId(), started.session().activeRunId());
        Assertions.assertTrue(store.findCheckpoint(runKey).isPresent());

        RunCheckpoint cp = checkpoint(
                runKey, 1L, ExecutionPhase.FINALIZE_RUN, "e-1", started.run().profile());
        CommitResult running = store.commit(new RunCommit.AdvancePhase(
                runKey,
                started.run().revision(),
                "e-1",
                fence,
                ExecutionPhase.FINALIZE_RUN,
                RunState.RUNNING,
                cp,
                List.of()));

        CommitResult finished = finishRun(
                running, fence, EntryBatch.of(List.of()), "e-1", RunState.COMPLETED);
        Assertions.assertEquals(RunState.COMPLETED, finished.run().state());
        Assertions.assertNull(finished.session().activeRunId());
        Assertions.assertTrue(store.findCheckpoint(runKey).isEmpty());
        Assertions.assertEquals(1, store.listRuns(key).size());
    }

    /** Verifies tool-intent freezing, unknown-outcome blocking, and idempotent manual resolution. */
    @Test
    void toolIntentLifecycleAndUnknownOutcomeResolution() {
        SessionKey key = SessionKey.of("s-intent");
        store.create(key, "Intents", Map.of());
        RunKey runKey = RunKey.of(key, "run-intent");
        ExecutionFence fence = liveFence("owner-1", 1L, 300L);
        CommitResult started = startRun(
                key, 0L, null, userEntry("e-1", key, null, 1L, "refund"), runKey, fence, "op-i1");

        CommitResult callModel = store.commit(new RunCommit.AdvancePhase(
                runKey,
                started.run().revision(),
                "e-1",
                fence,
                ExecutionPhase.CALL_MODEL,
                RunState.RUNNING,
                checkpoint(runKey, 1L, ExecutionPhase.CALL_MODEL, "e-1", started.run().profile()),
                List.of()));
        CommitResult running = store.commit(new RunCommit.AdvancePhase(
                runKey,
                callModel.run().revision(),
                "e-1",
                fence,
                ExecutionPhase.PREPARE_TOOLS,
                RunState.RUNNING,
                checkpoint(runKey, 2L, ExecutionPhase.PREPARE_TOOLS, "e-1", started.run().profile()),
                List.of()));

        String batchId = "batch-1";
        ToolIntent prepared = new ToolIntent(
                runKey,
                batchId,
                0,
                "call-1",
                "refund_order",
                JsonObject.builder().put("orderId", "O-1").build(),
                "fp-tool-1",
                ReplayPolicy.NEVER,
                "exec-key-1",
                ToolIntentState.PREPARED,
                0,
                fence.generation(),
                null,
                null,
                null,
                T0);
        SuspensionBatch batch = new SuspensionBatch(
                batchId,
                runKey,
                0L,
                SuspensionState.OPEN,
                List.of(approvalItem("item-1", 0, prepared.intentId(), "call-1", T0.plusSeconds(60L))),
                T0,
                null);
        CommitResult suspended = store.commit(new RunCommit.PrepareToolBatch(
                runKey,
                running.run().revision(),
                "e-1",
                fence,
                EntryBatch.of(List.of()),
                List.of(prepared),
                batch, RunState.SUSPENDED, ExecutionPhase.PREPARE_TOOLS,
                checkpointWithBatch(runKey, 2L, ExecutionPhase.PREPARE_TOOLS, "e-1", batchId, started.run().profile()),
                List.of(draft("suspension.opened", "e-1"))));
        Assertions.assertEquals(1, store.findIntents(runKey, batchId).size());
        Assertions.assertEquals(1, store.findAllIntents(runKey).size());

        store.submit(
                runKey,
                batchId,
                new SuspensionSubmission("item-1", 0L, "op-approve", "alice", new ApprovalAnswer(true, "ok")),
                T0.plusSeconds(1L));
        ExecutionFence resumedFence = store.claim(
                runKey, "owner-1", T0.plusSeconds(2L), Instant.now().plusSeconds(300L)).orElseThrow();

        CommitResult intentRunning = store.commit(new RunCommit.RecordToolIntentRunning(
                runKey,
                suspended.run().revision(),
                "e-1",
                resumedFence,
                batchId,
                0,
                1,
                List.of(draft("tool.execution_start", "e-1"))));
        Assertions.assertEquals(
                ToolIntentState.RUNNING,
                store.findIntents(runKey, batchId).getFirst().state());

        CommitResult unknown = store.commit(new RunCommit.CommitToolIntentResult(
                runKey,
                intentRunning.run().revision(),
                "e-1",
                resumedFence,
                batchId,
                0,
                ToolIntentState.OUTCOME_UNKNOWN,
                null,
                List.of(draft("tool.outcome_unknown", "e-1"))));
        Assertions.assertEquals(
                ToolIntentState.OUTCOME_UNKNOWN,
                store.findIntents(runKey, batchId).getFirst().state());
        CommitResult unknownRun = store.commit(new RunCommit.AdvancePhase(
                runKey,
                unknown.run().revision(),
                "e-1",
                resumedFence,
                ExecutionPhase.EXECUTE_TOOLS,
                RunState.OUTCOME_UNKNOWN,
                checkpointWithBatch(runKey, unknown.run().revision() + 1L, ExecutionPhase.EXECUTE_TOOLS, "e-1", batchId, started.run().profile()),
                List.of(draft("run.outcome_unknown", "e-1"))));

        ToolResult confirmedResult = ToolResult.text("refunded:O-1");
        ToolIntent resolvedIntent = new ToolIntent(
                runKey,
                batchId,
                0,
                "call-1",
                "refund_order",
                prepared.arguments(),
                prepared.toolFingerprint(),
                prepared.replayPolicy(),
                prepared.executionKey(),
                ToolIntentState.SUCCEEDED,
                1,
                resumedFence.generation(),
                confirmedResult,
                "auditor",
                "verified ledger",
                T0.plusSeconds(5L));
        OutcomeResolutionRequest resolution = new OutcomeResolutionRequest(
                runKey,
                batchId,
                0,
                unknownRun.run().revision(),
                OutcomeDisposition.CONFIRM_SUCCEEDED,
                "auditor",
                "verified ledger",
                "op-resolve-1",
                confirmedResult);
        RunCommit.ResolveUnknownOutcome resolveCommit = new RunCommit.ResolveUnknownOutcome(
                runKey,
                unknownRun.run().revision(),
                "e-1",
                resumedFence,
                resolution,
                resolvedIntent,
                RunState.RUNNING,
                ExecutionPhase.EXECUTE_TOOLS,
                checkpointWithBatch(runKey, unknownRun.run().revision() + 1L, ExecutionPhase.EXECUTE_TOOLS, "e-1", batchId, started.run().profile()),
                List.of(draft("tool.outcome_resolved", "e-1")));
        CommitResult resolved = store.commit(resolveCommit);
        Assertions.assertFalse(resolved.idempotentReplay());
        Assertions.assertEquals(
                ToolIntentState.SUCCEEDED,
                store.findIntents(runKey, batchId).getFirst().state());
    }

    /** Verifies multi-item suspension CAS, idempotency, {@code findDue}, and expiry semantics. */
    @Test
    void suspensionSubmitRevisionCasIdempotencyAndDueExpiry() {
        SessionKey key = SessionKey.of("s-suspend");
        store.create(key, "Suspension", Map.of());
        RunKey runKey = RunKey.of(key, "run-suspend");
        ExecutionFence fence = liveFence("owner-1", 1L, 300L);
        CommitResult started = startRun(
                key, 0L, null, userEntry("e-1", key, null, 1L, "ask"), runKey, fence, "op-s1");

        CommitResult susCall = store.commit(new RunCommit.AdvancePhase(
                runKey,
                started.run().revision(),
                "e-1",
                fence,
                ExecutionPhase.CALL_MODEL,
                RunState.RUNNING,
                checkpoint(runKey, 1L, ExecutionPhase.CALL_MODEL, "e-1", started.run().profile()),
                List.of()));
        String batchId = "sus-1";
        Instant deadline = T0.plusSeconds(30L);
        ToolIntent si0 = new ToolIntent(
                runKey, batchId, 0, "c-1", "refund_order", JsonObject.empty(), "fp-t",
                ReplayPolicy.NEVER, "ek-sus-0", ToolIntentState.PREPARED, 0, fence.generation(),
                null, null, null, T0);
        ToolIntent si1 = new ToolIntent(
                runKey, batchId, 1, "c-2", "refund_order", JsonObject.empty(), "fp-t",
                ReplayPolicy.NEVER, "ek-sus-1", ToolIntentState.PREPARED, 0, fence.generation(),
                null, null, null, T0);
        SuspensionBatch batch = new SuspensionBatch(
                batchId,
                runKey,
                0L,
                SuspensionState.OPEN,
                List.of(
                        approvalItem("i-1", 0, si0.intentId(), "c-1", deadline),
                        approvalItem("i-2", 1, si1.intentId(), "c-2", deadline)),
                T0,
                null);
        store.commit(new RunCommit.PrepareToolBatch(
                runKey,
                susCall.run().revision(),
                "e-1",
                fence,
                EntryBatch.of(List.of()),
                List.of(si0, si1),
                batch, RunState.SUSPENDED, ExecutionPhase.PREPARE_TOOLS,
                checkpointWithBatch(runKey, 2L, ExecutionPhase.PREPARE_TOOLS, "e-1", batchId, started.run().profile()),
                List.of(draft("suspension.opened", "e-1"))));

        Assertions.assertTrue(store.findOpen(runKey).isPresent());
        Assertions.assertTrue(store.findBatch(runKey, batchId).isPresent());

        SuspensionSubmission approveFirst = new SuspensionSubmission(
                "i-1", 0L, "op-app-1", "alice", new ApprovalAnswer(true, "looks good"));
        SuspensionSubmitResult first = store.submit(runKey, batchId, approveFirst, T0.plusSeconds(5L));
        Assertions.assertEquals(SuspensionState.OPEN, first.batch().state());
        Assertions.assertFalse(first.becameReady());

        // Idempotent replay succeeds even though the batch revision has incremented.
        SuspensionSubmitResult replay = store.submit(runKey, batchId, approveFirst, T0.plusSeconds(6L));
        Assertions.assertTrue(replay.idempotentReplay());

        // Stale revision for a different submission is rejected.
        Assertions.assertThrows(
                JaException.class,
                () -> store.submit(
                        runKey,
                        batchId,
                        new SuspensionSubmission(
                                "i-2", 0L, "op-app-2", "bob", new ApprovalAnswer(true, "ok")),
                        T0.plusSeconds(7L)));

        // Due scan before deadline is empty; at/after deadline returns only the unresolved item.
        Assertions.assertTrue(store.findDue(T0.plusSeconds(20L), 10, null).isEmpty());
        List<DueSuspension> due = store.findDue(deadline, 10, null);
        Assertions.assertEquals(1, due.size());
        Assertions.assertEquals("i-2", due.getFirst().itemId());

        // Human submission after deadline fails with SUSPENSION_EXPIRED.
        JaException expiredError = Assertions.assertThrows(
                JaException.class,
                () -> store.submit(
                        runKey,
                        batchId,
                        new SuspensionSubmission(
                                "i-2",
                                first.batch().revision(),
                                "op-late",
                                "bob",
                                new ApprovalAnswer(true, "late")),
                        deadline.plusSeconds(1L)));
        Assertions.assertEquals(JaErrorCode.SUSPENSION_EXPIRED, expiredError.errorCode());

        // Trusted expiry actor closes the item as EXPIRED and advances the batch to READY.
        SuspensionSubmitResult expired = store.submit(
                runKey,
                batchId,
                new SuspensionSubmission(
                        "i-2",
                        first.batch().revision(),
                        "op-expire",
                        SYSTEM_EXPIRY_ACTOR,
                        new ApprovalAnswer(false, "expired")),
                deadline.plusSeconds(1L));
        Assertions.assertEquals(ItemState.EXPIRED, expired.item().state());
        Assertions.assertEquals(SuspensionState.READY, expired.batch().state());
        Assertions.assertTrue(expired.becameReady());
    }

    /** Verifies journal cursor monotonicity, pagination, high watermark, and snapshot reads. */
    @Test
    void journalReadAfterHighWatermarkAndSnapshot() {
        SessionKey key = SessionKey.of("s-journal");
        store.create(key, "Journal", Map.of());
        RunKey emptyRun = RunKey.of(key, "missing-run");
        Assertions.assertEquals(0L, store.highWatermark(emptyRun));
        Assertions.assertTrue(store.readAfter(emptyRun, 0L, 10).isEmpty());
        Assertions.assertTrue(store.snapshot(emptyRun).isEmpty());

        RunKey runKey = RunKey.of(key, "run-journal");
        ExecutionFence fence = liveFence("owner-1", 1L, 300L);
        CommitResult started = startRun(
                key, 0L, null, userEntry("e-1", key, null, 1L, "log"), runKey, fence, "op-j1");

        store.commit(new RunCommit.AdvancePhase(
                runKey,
                started.run().revision(),
                "e-1",
                fence,
                ExecutionPhase.CALL_MODEL,
                RunState.RUNNING,
                checkpoint(runKey, 1L, ExecutionPhase.CALL_MODEL, "e-1", started.run().profile()),
                List.of(draft("turn.started", "e-1"), draft("model.call_started", "e-1"))));

        Assertions.assertEquals(3L, store.highWatermark(runKey));
        List<JournalEvent> page1 = store.readAfter(runKey, 0L, 2);
        Assertions.assertEquals(2, page1.size());
        Assertions.assertTrue(page1.get(0).cursor() < page1.get(1).cursor());
        List<JournalEvent> page2 = store.readAfter(runKey, page1.getLast().cursor(), 2);
        Assertions.assertEquals(1, page2.size());
        Assertions.assertTrue(page2.getFirst().cursor() > page1.getLast().cursor());
        Assertions.assertTrue(store.snapshot(runKey).isPresent());
    }

    /** Verifies maintenance pagination, archival/purge, and rejection of active sessions. */
    @Test
    void maintenanceListPaginationArchivePurgeAndBusyRejection() {
        SessionKey a1 = new SessionKey("t1", "u1", "s-1");
        SessionKey a2 = new SessionKey("t1", "u1", "s-2");
        SessionKey b1 = new SessionKey("t2", "u1", "s-3");
        store.create(a1, "One", Map.of());
        store.create(a2, "Two", Map.of());
        store.create(b1, "Three", Map.of());

        Assertions.assertEquals(2, store.listSessions("t1", "u1", 10, 0).size());
        Assertions.assertEquals(1, store.listSessions("t1", "u1", 1, 1).size());
        Assertions.assertEquals(3, store.listAllSessions(10, 0).size());
        Assertions.assertEquals(1, store.listAllSessions(1, 2).size());

        // Active run blocks archive and purge.
        RunKey runKey = RunKey.of(a1, "run-busy");
        ExecutionFence fence = liveFence("owner-1", 1L, 300L);
        CommitResult started = startRun(
                a1, 0L, null, userEntry("e-1", a1, null, 1L, "active"), runKey, fence, "op-m1");
        Assertions.assertThrows(SessionBusyException.class, () -> store.archive(a1, T0.plusSeconds(10L)));
        Assertions.assertThrows(SessionBusyException.class, () -> store.purge(a1));

        // After reaching a terminal state, archive and purge succeed.
        finishRun(started, fence, EntryBatch.of(List.of()), "e-1", RunState.CANCELLED);
        SessionSnapshot archived = store.archive(a1, T0.plusSeconds(20L));
        Assertions.assertNotNull(archived.archivedAt());
        store.purge(a1);
        Assertions.assertTrue(store.find(a1).isEmpty());
    }

    /** Verifies identical session ids under distinct tenant/user partitions remain isolated. */
    @Test
    void tenantIsolationAcrossAllPorts() {
        SessionKey tenantA = new SessionKey("tenant-a", "user-1", "shared-id");
        SessionKey tenantB = new SessionKey("tenant-b", "user-1", "shared-id");
        store.create(tenantA, "Tenant A", Map.of());
        store.create(tenantB, "Tenant B", Map.of());

        RunKey runA = RunKey.of(tenantA, "run-1");
        RunKey runB = RunKey.of(tenantB, "run-1");
        ExecutionFence fence = liveFence("owner-1", 1L, 300L);
        startRun(tenantA, 0L, null, userEntry("ea-1", tenantA, null, 1L, "A"), runA, fence, "op-a");

        Assertions.assertEquals(1, store.listSessions("tenant-a", "user-1", 10, 0).size());
        Assertions.assertEquals(1, store.listSessions("tenant-b", "user-1", 10, 0).size());
        Assertions.assertEquals(1, store.readActive(tenantA).activeEntries().size());
        Assertions.assertEquals(0, store.readActive(tenantB).activeEntries().size());
        Assertions.assertTrue(store.findRun(runA).isPresent());
        Assertions.assertTrue(store.findRun(runB).isEmpty());
        Assertions.assertEquals(1L, store.highWatermark(runA));
        Assertions.assertEquals(0L, store.highWatermark(runB));
        store.delete(tenantB);
        Assertions.assertTrue(store.find(tenantA).isPresent());
        Assertions.assertTrue(store.find(tenantB).isEmpty());
    }

    /** Verifies durable active-child capacity limits and idempotent child admission replay. */
    @Test
    void childRunAdmissionEnforcesCapacityAndIdempotency() {
        SessionKey parentKey = SessionKey.of("s-parent");
        store.create(parentKey, "Parent", Map.of());
        RunKey parentRun = RunKey.of(parentKey, "run-parent");
        ExecutionFence parentFence = liveFence("owner-1", 1L, 300L);
        CommitResult parentStarted = startRun(
                parentKey, 0L, null, userEntry("p-1", parentKey, null, 1L, "delegate"),
                parentRun, parentFence, "op-p1");

        ChildRunAdmission child1 = prepareChildAdmission(
                parentRun,
                parentStarted.run().profile(),
                1,
                SessionKey.of("s-child-1"),
                "run-child-1",
                "op-child-1",
                "fp-child-1",
                parentFence);
        Optional<CommitResult> admitted1 = store.admitChildRun(child1);
        Assertions.assertTrue(admitted1.isPresent());
        Assertions.assertFalse(admitted1.get().idempotentReplay());
        Assertions.assertEquals(1, store.findChildren(parentRun).size());

        // Matching operation key replays cleanly even when capacity is full.
        Optional<CommitResult> replayed = store.admitChildRun(child1);
        Assertions.assertTrue(replayed.isPresent());
        Assertions.assertTrue(replayed.get().idempotentReplay());

        // A distinct child exceeds maxConcurrentChildren == 1 and is rejected.
        ChildRunAdmission child2 = prepareChildAdmission(
                parentRun,
                parentStarted.run().profile(),
                1,
                SessionKey.of("s-child-2"),
                "run-child-2",
                "op-child-2",
                "fp-child-2",
                parentFence);
        Assertions.assertTrue(store.admitChildRun(child2).isEmpty());

        // Completing the first child frees the durable capacity slot.
        finishRun(
                admitted1.get(),
                parentFence,
                EntryBatch.of(List.of()),
                admitted1.get().session().tipEntryId(),
                RunState.CANCELLED);
        Assertions.assertTrue(store.admitChildRun(child2).isPresent());
        Assertions.assertEquals(2, store.findChildren(parentRun).size());
    }

    /** Verifies keyset pagination over expired leases in {@code findRecoverable}. */
    @Test
    void findRecoverableKeysetPagination() {
        SessionKey s1 = SessionKey.of("s-rec-1");
        SessionKey s2 = SessionKey.of("s-rec-2");
        store.create(s1, "R1", Map.of());
        store.create(s2, "R2", Map.of());
        ExecutionFence expiredFence = new ExecutionFence("dead-owner", 1L, T0.plusSeconds(1L));
        startRun(s1, 0L, null, userEntry("e-1", s1, null, 1L, "r1"),
                RunKey.of(s1, "rec-a"), expiredFence, "op-r1");
        startRun(s2, 0L, null, userEntry("e-2", s2, null, 1L, "r2"),
                RunKey.of(s2, "rec-b"), expiredFence, "op-r2");

        Instant afterExpiry = T0.plusSeconds(10L);
        List<StoredRun> page1 = store.findRecoverable(afterExpiry, 1, null);
        Assertions.assertEquals(1, page1.size());
        List<StoredRun> page2 = store.findRecoverable(afterExpiry, 1, RecoveryCursor.of(page1.getFirst()));
        Assertions.assertEquals(1, page2.size());
        Assertions.assertNotEquals(page1.getFirst().runId(), page2.getFirst().runId());
        Assertions.assertTrue(store.findRecoverable(afterExpiry, 1, RecoveryCursor.of(page2.getFirst())).isEmpty());
    }

    /** Verifies expired execution fences are rejected on both commit and renew. */
    @Test
    void expiredFenceRejectedOnCommitAndRenew() {
        SessionKey key = SessionKey.of("s-exp-fence");
        store.create(key, "Expired Fence", Map.of());
        RunKey runKey = RunKey.of(key, "run-exp-fence");
        ExecutionFence expired = new ExecutionFence("owner-1", 1L, Instant.now().minusSeconds(10L));
        CommitResult started = startRun(
                key, 0L, null, userEntry("e-1", key, null, 1L, "hi"), runKey, expired, "op-exp-f");

        Assertions.assertEquals(
                LeaseStatus.FENCE_LOST,
                store.renew(runKey, expired, Instant.now().plusSeconds(60L)).status());
        Assertions.assertThrows(
                SessionConflictException.class,
                () -> store.commit(new RunCommit.AdvancePhase(
                        runKey,
                        started.run().revision(),
                        "e-1",
                        expired,
                        ExecutionPhase.CALL_MODEL,
                        RunState.RUNNING,
                        checkpoint(runKey, 1L, ExecutionPhase.CALL_MODEL, "e-1", started.run().profile()),
                        List.of())));
    }

    /** Verifies inconsistent PrepareToolBatch commits and duplicate batch preparation are rejected. */
    @Test
    void prepareToolBatchRejectsInconsistentCheckpointAndDuplicatePrep() {
        SessionKey key = SessionKey.of("s-prep-inv");
        store.create(key, "Prep Invariants", Map.of());
        RunKey runKey = RunKey.of(key, "run-prep-inv");
        ExecutionFence fence = liveFence("owner-1", 1L, 300L);
        CommitResult started = startRun(
                key, 0L, null, userEntry("e-1", key, null, 1L, "hi"), runKey, fence, "op-pi");
        CommitResult model = store.commit(new RunCommit.AdvancePhase(
                runKey, started.run().revision(), "e-1", fence,
                ExecutionPhase.CALL_MODEL, RunState.RUNNING,
                checkpoint(runKey, 1L, ExecutionPhase.CALL_MODEL, "e-1", started.run().profile()),
                List.of()));

        ToolIntent b1 = new ToolIntent(
                runKey, "b-1", 0, "c-1", "t1", JsonObject.empty(), "fp-1",
                ReplayPolicy.SAFE, "ek-pi-1", ToolIntentState.PREPARED, 0, fence.generation(),
                null, null, null, T0);
        ToolIntent b2 = new ToolIntent(
                runKey, "b-2", 0, "c-2", "t2", JsonObject.empty(), "fp-2",
                ReplayPolicy.SAFE, "ek-pi-2", ToolIntentState.PREPARED, 0, fence.generation(),
                null, null, null, T0);

        // Mismatched checkpoint phase.
        Assertions.assertThrows(
                JaException.class,
                () -> store.commit(new RunCommit.PrepareToolBatch(
                        runKey, model.run().revision(), "e-1", fence, EntryBatch.of(List.of()),
                        List.of(b1), null, RunState.RUNNING, ExecutionPhase.EXECUTE_TOOLS,
                        checkpointWithBatch(runKey, 2L, ExecutionPhase.PREPARE_TOOLS, "e-1", "b-1", started.run().profile()),
                        List.of())));
        // Mismatched checkpoint batchId.
        Assertions.assertThrows(
                JaException.class,
                () -> store.commit(new RunCommit.PrepareToolBatch(
                        runKey, model.run().revision(), "e-1", fence, EntryBatch.of(List.of()),
                        List.of(b1), null, RunState.RUNNING, ExecutionPhase.PREPARE_TOOLS,
                        checkpointWithBatch(runKey, 2L, ExecutionPhase.PREPARE_TOOLS, "e-1", "other", started.run().profile()),
                        List.of())));
        // Mixed batches.
        Assertions.assertThrows(
                JaException.class,
                () -> store.commit(new RunCommit.PrepareToolBatch(
                        runKey, model.run().revision(), "e-1", fence, EntryBatch.of(List.of()),
                        List.of(b1, b2), null, RunState.RUNNING, ExecutionPhase.PREPARE_TOOLS,
                        checkpointWithBatch(runKey, 2L, ExecutionPhase.PREPARE_TOOLS, "e-1", "b-1", started.run().profile()),
                        List.of())));
        // Missing suspension intentId.
        SuspensionBatch badSusp = new SuspensionBatch(
                "b-1", runKey, 0L, SuspensionState.OPEN,
                List.of(approvalItem("item-bad", 0, "b-1:99", "c-99", T0.plusSeconds(60L))), T0, null);
        Assertions.assertThrows(
                JaException.class,
                () -> store.commit(new RunCommit.PrepareToolBatch(
                        runKey, model.run().revision(), "e-1", fence, EntryBatch.of(List.of()),
                        List.of(b1), badSusp, RunState.SUSPENDED, ExecutionPhase.PREPARE_TOOLS,
                        checkpointWithBatch(runKey, 2L, ExecutionPhase.PREPARE_TOOLS, "e-1", "b-1", started.run().profile()),
                        List.of())));

        // Valid ordinary PrepareToolBatch persists TurnSnapshot fields and rejects re-preparing same batch.
        TurnSnapshot turn = new TurnSnapshot(0, "att-1", TEST_MODEL, "req-fp", false, 0, Set.of("t1"), true);
        RunCheckpoint ordCp = new RunCheckpoint(
                runKey, 2L, ExecutionPhase.PREPARE_TOOLS, 0, "e-1", null, "b-1",
                started.run().profile(), turn, RunAccounting.ZERO, OutputProgress.none(), PendingQueues.empty());
        CommitResult prepared = store.commit(new RunCommit.PrepareToolBatch(
                runKey, model.run().revision(), "e-1", fence, EntryBatch.of(List.of()),
                List.of(b1), null, RunState.RUNNING, ExecutionPhase.PREPARE_TOOLS, ordCp, List.of()));
        RunCheckpoint loadedCp = store.findCheckpoint(runKey).orElseThrow();
        Assertions.assertEquals(Set.of("t1"), loadedCp.turn().executableTools());
        Assertions.assertTrue(loadedCp.turn().returnDirectRequested());

        Assertions.assertThrows(
                JaException.class,
                () -> store.commit(new RunCommit.PrepareToolBatch(
                        runKey, prepared.run().revision(), "e-1", fence, EntryBatch.of(List.of()),
                        List.of(b1), null, RunState.RUNNING, ExecutionPhase.PREPARE_TOOLS,
                        checkpointWithBatch(runKey, 3L, ExecutionPhase.PREPARE_TOOLS, "e-1", "b-1", started.run().profile()),
                        List.of())));
    }

    /** Verifies cancelOpen, TERMINATE_RUN suspension cleanup, resolution lookup, and audit preservation. */
    @Test
    void cancelOpenTerminateRunResolutionLookupAndAuditPreservation() {
        SessionKey key = SessionKey.of("s-cancel-audit");
        store.create(key, "Cancel and Audit", Map.of());
        RunKey runKey = RunKey.of(key, "run-ca");
        ExecutionFence fence = liveFence("owner-1", 1L, 300L);
        CommitResult started = startRun(
                key, 0L, null, userEntry("e-1", key, null, 1L, "go"), runKey, fence, "op-ca");
        CommitResult model = store.commit(new RunCommit.AdvancePhase(
                runKey, started.run().revision(), "e-1", fence,
                ExecutionPhase.CALL_MODEL, RunState.RUNNING,
                checkpoint(runKey, 1L, ExecutionPhase.CALL_MODEL, "e-1", started.run().profile()),
                List.of()));

        String batchId = "b-ca";
        ToolIntent intent = new ToolIntent(
                runKey, batchId, 0, "tc-ca", "refund_order", JsonObject.empty(), "fp-ca",
                ReplayPolicy.NEVER, "ek-ca-0", ToolIntentState.PREPARED, 0, fence.generation(),
                null, null, null, T0);
        SuspensionBatch susp = new SuspensionBatch(
                batchId, runKey, 0L, SuspensionState.OPEN,
                List.of(approvalItem("item-ca", 0, intent.intentId(), "tc-ca", Instant.now().plusSeconds(300L))),
                T0, null);
        CommitResult suspended = store.commit(new RunCommit.PrepareToolBatch(
                runKey, model.run().revision(), "e-1", fence, EntryBatch.of(List.of()),
                List.of(intent), susp, RunState.SUSPENDED, ExecutionPhase.PREPARE_TOOLS,
                checkpointWithBatch(runKey, 2L, ExecutionPhase.PREPARE_TOOLS, "e-1", batchId, started.run().profile()),
                List.of()));

        // cancelOpen transitions pending items and batch to CANCELLED and makes run claimable.
        Instant now = Instant.now();
        SuspensionBatch cancelled = store.cancelOpen(runKey, "ops", "aborted", now).orElseThrow();
        Assertions.assertEquals(SuspensionState.CANCELLED, cancelled.state());
        Assertions.assertEquals(ItemState.CANCELLED, cancelled.items().getFirst().state());
        Assertions.assertTrue(store.findOpen(runKey).isEmpty());
        Assertions.assertTrue(store.cancelOpen(runKey, "ops", "noop", now).isEmpty());

        ExecutionFence resumed = store.claim(runKey, "owner-2", now.plusSeconds(1L), now.plusSeconds(300L))
                .orElseThrow();
        Assertions.assertEquals(2L, resumed.generation());

        // Non-OUTCOME_UNKNOWN resolution must be rejected without mutation.
        ToolResult confirmed = ToolResult.text("ok");
        OutcomeResolutionRequest earlyReq = new OutcomeResolutionRequest(
                runKey, batchId, 0, suspended.run().revision(),
                OutcomeDisposition.CONFIRM_SUCCEEDED, "auditor", "early", "op-early-res", confirmed);
        ToolIntent earlyCopy = new ToolIntent(
                runKey, batchId, 0, "tc-ca", "refund_order", JsonObject.empty(), "fp-ca",
                ReplayPolicy.NEVER, "ek-ca-0", ToolIntentState.SUCCEEDED, 1, resumed.generation(),
                confirmed, "auditor", "early", now);
        Assertions.assertThrows(
                JaException.class,
                () -> store.commit(new RunCommit.ResolveUnknownOutcome(
                        runKey, suspended.run().revision(), "e-1", resumed, earlyReq, earlyCopy,
                        RunState.RUNNING, ExecutionPhase.EXECUTE_TOOLS,
                        checkpointWithBatch(runKey, 3L, ExecutionPhase.EXECUTE_TOOLS, "e-1", batchId, started.run().profile()),
                        List.of())));
        Assertions.assertTrue(store.findOperation(
                key, RunTransitionRules.RESOLUTION_OPERATION_PREFIX + "op-early-res").isEmpty());
        Assertions.assertEquals(ToolIntentState.PREPARED, store.findIntents(runKey, batchId).getFirst().state());

        // Drive intent and run to OUTCOME_UNKNOWN, then resolve and verify read-only lookup & audit preservation.
        CommitResult running = store.commit(new RunCommit.RecordToolIntentRunning(
                runKey, suspended.run().revision(), "e-1", resumed, batchId, 0, 1, List.of()));
        CommitResult unkIntent = store.commit(new RunCommit.CommitToolIntentResult(
                runKey, running.run().revision(), "e-1", resumed, batchId, 0,
                ToolIntentState.OUTCOME_UNKNOWN, null, List.of()));
        CommitResult unkRun = store.commit(new RunCommit.AdvancePhase(
                runKey, unkIntent.run().revision(), "e-1", resumed,
                ExecutionPhase.EXECUTE_TOOLS, RunState.OUTCOME_UNKNOWN,
                checkpointWithBatch(runKey, unkIntent.run().revision() + 1L, ExecutionPhase.EXECUTE_TOOLS, "e-1", batchId, started.run().profile()),
                List.of()));

        OutcomeResolutionRequest okReq = new OutcomeResolutionRequest(
                runKey, batchId, 0, unkRun.run().revision(),
                OutcomeDisposition.CONFIRM_SUCCEEDED, "auditor", "verified ledger", "op-ok-res", confirmed);
        ToolIntent resolvedCopy = new ToolIntent(
                runKey, batchId, 0, "tc-ca", "refund_order", JsonObject.empty(), "fp-ca",
                ReplayPolicy.NEVER, "ek-ca-0", ToolIntentState.SUCCEEDED, 1, resumed.generation(),
                confirmed, "auditor", "verified ledger", now);
        CommitResult afterResolve = store.commit(new RunCommit.ResolveUnknownOutcome(
                runKey, unkRun.run().revision(), "e-1", resumed, okReq, resolvedCopy,
                RunState.RUNNING, ExecutionPhase.EXECUTE_TOOLS,
                checkpointWithBatch(runKey, unkRun.run().revision() + 1L, ExecutionPhase.EXECUTE_TOOLS, "e-1", batchId, started.run().profile()),
                List.of()));
        Optional<StoredOperation> foundOp = store.findOperation(
                key, RunTransitionRules.RESOLUTION_OPERATION_PREFIX + "op-ok-res");
        Assertions.assertTrue(foundOp.isPresent());
        Assertions.assertEquals(
                RunTransitionRules.resolutionFingerprint(okReq), foundOp.get().requestFingerprint());

        // CommitToolBatch with zeroed/null audit metadata must preserve authoritative store values.
        ExecutionFence f3 = store.claim(runKey, "owner-3", now.plusSeconds(2L), now.plusSeconds(300L))
                .orElseThrow();
        ToolIntent staleCopy = new ToolIntent(
                runKey, batchId, 0, "tc-ca", "refund_order", JsonObject.empty(), "fp-ca",
                ReplayPolicy.NEVER, "ek-ca-0", ToolIntentState.SUCCEEDED, 1, 0L,
                confirmed, null, null, now);
        SessionEntry tr = SessionEntry.message(
                "tr-ca", key.sessionId(), "e-1", 2L,
                new ToolResultMessage(
                        "tc-ca", "refund_order", List.of(TextContent.of("ok")), false, now, Duration.ZERO),
                now);
        store.commit(new RunCommit.CommitToolBatch(
                runKey, afterResolve.run().revision(), "e-1", f3, EntryBatch.single(tr),
                List.of(staleCopy), null, ExecutionPhase.FINALIZE_TURN,
                checkpoint(runKey, afterResolve.run().revision() + 1L, ExecutionPhase.FINALIZE_TURN, "tr-ca", started.run().profile()),
                RunAccounting.ZERO, List.of()));
        ToolIntent persisted = store.findIntents(runKey, batchId).getFirst();
        Assertions.assertEquals(resumed.generation(), persisted.generation());
        Assertions.assertEquals("auditor", persisted.resolutionActor());
        Assertions.assertEquals("verified ledger", persisted.resolutionReason());
    }

    /** Verifies TERMINATE_RUN cancels any open suspension batch and releases session activeRunId. */
    @Test
    void terminateRunCancelsOpenSuspensionAndReleasesActiveRunId() {
        SessionKey key = SessionKey.of("s-term-susp");
        store.create(key, "Terminate Suspension", Map.of());
        RunKey runKey = RunKey.of(key, "run-ts");
        ExecutionFence fence = liveFence("owner-1", 1L, 300L);
        CommitResult started = startRun(
                key, 0L, null, userEntry("e-1", key, null, 1L, "go"), runKey, fence, "op-ts");
        CommitResult model = store.commit(new RunCommit.AdvancePhase(
                runKey, started.run().revision(), "e-1", fence,
                ExecutionPhase.CALL_MODEL, RunState.RUNNING,
                checkpoint(runKey, 1L, ExecutionPhase.CALL_MODEL, "e-1", started.run().profile()),
                List.of()));

        String batchId = "b-ts";
        ToolIntent intent = new ToolIntent(
                runKey, batchId, 0, "tc-ts", "refund_order", JsonObject.empty(), "fp-ts",
                ReplayPolicy.NEVER, "ek-ts-0", ToolIntentState.PREPARED, 0, fence.generation(),
                null, null, null, T0);
        SuspensionBatch susp = new SuspensionBatch(
                batchId, runKey, 0L, SuspensionState.OPEN,
                List.of(approvalItem("item-ts", 0, intent.intentId(), "tc-ts", Instant.now().plusSeconds(300L))),
                T0, null);
        CommitResult suspended = store.commit(new RunCommit.PrepareToolBatch(
                runKey, model.run().revision(), "e-1", fence, EntryBatch.of(List.of()),
                List.of(intent), susp, RunState.SUSPENDED, ExecutionPhase.PREPARE_TOOLS,
                checkpointWithBatch(runKey, 2L, ExecutionPhase.PREPARE_TOOLS, "e-1", batchId, started.run().profile()),
                List.of()));

        // Drive run to OUTCOME_UNKNOWN while suspension batch remains OPEN.
        store.submit(
                runKey, batchId,
                new SuspensionSubmission("item-ts", 0L, "op-ts-app", "alice", new ApprovalAnswer(true, "ok")),
                Instant.now());
        ExecutionFence f2 = store.claim(runKey, "owner-2", Instant.now(), Instant.now().plusSeconds(300L))
                .orElseThrow();
        CommitResult running = store.commit(new RunCommit.RecordToolIntentRunning(
                runKey, suspended.run().revision(), "e-1", f2, batchId, 0, 1, List.of()));
        CommitResult unkIntent = store.commit(new RunCommit.CommitToolIntentResult(
                runKey, running.run().revision(), "e-1", f2, batchId, 0,
                ToolIntentState.OUTCOME_UNKNOWN, null, List.of()));
        CommitResult unkRun = store.commit(new RunCommit.AdvancePhase(
                runKey, unkIntent.run().revision(), "e-1", f2,
                ExecutionPhase.EXECUTE_TOOLS, RunState.OUTCOME_UNKNOWN,
                checkpointWithBatch(runKey, unkIntent.run().revision() + 1L, ExecutionPhase.EXECUTE_TOOLS, "e-1", batchId, started.run().profile()),
                List.of()));

        // Terminate run and verify READY suspension batch is cancelled, checkpoint cleared, and slot freed.
        OutcomeResolutionRequest termReq = new OutcomeResolutionRequest(
                runKey, batchId, 0, unkRun.run().revision(),
                OutcomeDisposition.TERMINATE_RUN, "ops", "abort run", "op-ts-term", null);
        ToolIntent failedIntent = new ToolIntent(
                runKey, batchId, 0, "tc-ts", "refund_order", JsonObject.empty(), "fp-ts",
                ReplayPolicy.NEVER, "ek-ts-0", ToolIntentState.FAILED, 1, f2.generation(),
                ToolResult.error("abort run"), "ops", "abort run", Instant.now());
        CommitResult terminated = store.commit(new RunCommit.ResolveUnknownOutcome(
                runKey, unkRun.run().revision(), "e-1", f2, termReq, failedIntent,
                RunState.FAILED, ExecutionPhase.FINALIZE_RUN,
                checkpointWithBatch(runKey, unkRun.run().revision() + 1L, ExecutionPhase.FINALIZE_RUN, "e-1", batchId, started.run().profile()),
                List.of()));
        Assertions.assertEquals(RunState.FAILED, terminated.run().state());
        Assertions.assertNull(terminated.session().activeRunId());
        Assertions.assertTrue(store.findOpen(runKey).isEmpty());
        Assertions.assertEquals(
                SuspensionState.CANCELLED, store.findBatch(runKey, batchId).orElseThrow().state());
        Assertions.assertTrue(store.findCheckpoint(runKey).isEmpty());
        // Same opKey with different reason must conflict (P1-04 fingerprint includes reason & confirmedResult).
        OutcomeResolutionRequest diffReason = new OutcomeResolutionRequest(
                runKey, batchId, 0, unkRun.run().revision(),
                OutcomeDisposition.TERMINATE_RUN, "ops", "different reason", "op-ts-term", null);
        Assertions.assertThrows(
                SessionConflictException.class,
                () -> store.commit(new RunCommit.ResolveUnknownOutcome(
                        runKey, unkRun.run().revision(), "e-1", f2, diffReason, failedIntent,
                        RunState.FAILED, ExecutionPhase.FINALIZE_RUN,
                        checkpointWithBatch(runKey, unkRun.run().revision() + 1L, ExecutionPhase.FINALIZE_RUN, "e-1", batchId, started.run().profile()),
                        List.of())));
    }

    /**
     * Verifies monotonic {@code requestCancel}, zero revision/owner/generation bump on live
     * {@code RUNNING}, lease extension under {@code CANCEL_REQUESTED}, blocking
     * {@code PREPARED -> RUNNING}, allowing already-{@code RUNNING} non-{@code SAFE} result commit,
     * and {@link ToolOrigin} preservation.
     */
    @Test
    void requestCancelMonotonicExtendsLeaseAndGuardsToolTransitions() {
        SessionKey key = new SessionKey("t-cancel", "u-1", "s-cancel-contract");
        store.create(key, "Cancel Contract", Map.of());
        RunKey runKey = RunKey.of(key, "run-cancel-contract");
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        ExecutionFence fence = new ExecutionFence("owner-1", 1L, now.plusSeconds(300L));
        CommitResult started = startRun(
                key, 0L, null, userEntry("e-1", key, null, 1L, "go"), runKey, fence, "op-cc");
        CommitResult running = store.commit(new RunCommit.AdvancePhase(
                runKey, started.run().revision(), "e-1", fence,
                ExecutionPhase.CALL_MODEL, RunState.RUNNING,
                checkpoint(runKey, 1L, ExecutionPhase.CALL_MODEL, "e-1", started.run().profile()),
                List.of()));

        ToolOrigin mcpOrigin = ToolOrigin.mcp("billing-srv", "refund_charge");
        ToolOrigin extOrigin = ToolOrigin.extension("audit-ext");
        ToolIntent inFlight = new ToolIntent(
                runKey, "b-cc", 0, "tc-0", "refund_charge",
                JsonObject.builder().put("id", "c-0").build(), "fp-0", ReplayPolicy.NEVER,
                "ek-cc-0", ToolIntentState.PREPARED, 0, fence.generation(), null, null, null, T0,
                mcpOrigin);
        ToolIntent notStarted = new ToolIntent(
                runKey, "b-cc", 1, "tc-1", "audit_note",
                JsonObject.builder().put("id", "c-1").build(), "fp-1", ReplayPolicy.SAFE,
                "ek-cc-1", ToolIntentState.PREPARED, 0, fence.generation(), null, null, null, T0,
                extOrigin);
        CommitResult prepared = store.commit(new RunCommit.PrepareToolBatch(
                runKey, running.run().revision(), "e-1", fence, EntryBatch.of(List.of()),
                List.of(inFlight, notStarted), null, RunState.RUNNING, ExecutionPhase.PREPARE_TOOLS,
                checkpointWithBatch(runKey, 2L, ExecutionPhase.PREPARE_TOOLS, "e-1", "b-cc", started.run().profile()),
                List.of()));

        CommitResult intent0Running = store.commit(new RunCommit.RecordToolIntentRunning(
                runKey, prepared.run().revision(), "e-1", fence, "b-cc", 0, 1, List.of()));
        long revBeforeCancel = intent0Running.run().revision();

        CancelResult first = store.requestCancel(
                new CancelRequest(runKey, "op-c1", "alice", "user stop"));
        Assertions.assertEquals(RunState.RUNNING, first.state());
        Assertions.assertTrue(first.newlyRequested());
        Assertions.assertFalse(first.terminal());

        StoredRun afterCancel = store.findRun(runKey).orElseThrow();
        Assertions.assertEquals(revBeforeCancel, afterCancel.revision());
        Assertions.assertEquals(fence.ownerId(), afterCancel.fence().ownerId());
        Assertions.assertEquals(fence.generation(), afterCancel.fence().generation());
        Assertions.assertEquals(fence.leaseUntil(), afterCancel.fence().leaseUntil());
        Assertions.assertNotNull(afterCancel.cancellation());
        Assertions.assertEquals("op-c1", afterCancel.cancellation().operationKey());
        Assertions.assertEquals("alice", afterCancel.cancellation().actor());
        Assertions.assertEquals("user stop", afterCancel.cancellation().reason());

        // Second requestCancel is monotonic and keeps original intent intact.
        CancelResult second = store.requestCancel(
                new CancelRequest(runKey, "op-c2", "bob", "duplicate"));
        Assertions.assertEquals(RunState.RUNNING, second.state());
        Assertions.assertFalse(second.newlyRequested());
        Assertions.assertFalse(second.terminal());
        Assertions.assertEquals("op-c1", store.findRun(runKey).orElseThrow().cancellation().operationKey());

        // Renew MUST still extend lease while returning CANCEL_REQUESTED.
        Instant extendedLease = now.plusSeconds(600L);
        RenewResult renewed = store.renew(runKey, fence, extendedLease);
        Assertions.assertTrue(renewed.isOwned());
        Assertions.assertTrue(renewed.isCancelRequested());
        Assertions.assertEquals(LeaseStatus.CANCEL_REQUESTED, renewed.status());
        Assertions.assertEquals(extendedLease, renewed.fence().leaseUntil());
        Assertions.assertEquals(extendedLease, store.findRun(runKey).orElseThrow().fence().leaseUntil());
        Assertions.assertEquals("op-c1", renewed.cancellation().operationKey());

        // Starting PREPARED intent 1 is blocked once cancellation intent is persisted.
        JaException blocked = Assertions.assertThrows(
                JaException.class,
                () -> store.commit(new RunCommit.RecordToolIntentRunning(
                        runKey, revBeforeCancel, "e-1", renewed.fence(), "b-cc", 1, 1, List.of())));
        Assertions.assertEquals(JaErrorCode.CANCELLED, blocked.errorCode());
        Assertions.assertEquals(
                ToolIntentState.PREPARED,
                store.findIntents(runKey, "b-cc").get(1).state());

        // Already-RUNNING non-SAFE intent 0 MUST still be allowed to commit its confirmed result.
        ToolResult confirmed = ToolResult.text("refund confirmed");
        CommitResult resultCommitted = store.commit(new RunCommit.CommitToolIntentResult(
                runKey, revBeforeCancel, "e-1", renewed.fence(),
                "b-cc", 0, ToolIntentState.SUCCEEDED, confirmed, List.of()));
        Assertions.assertTrue(resultCommitted.run().isCancelRequested());
        Assertions.assertEquals("op-c1", resultCommitted.run().cancellation().operationKey());
        List<ToolIntent> persisted = store.findIntents(runKey, "b-cc");
        Assertions.assertEquals(ToolIntentState.SUCCEEDED, persisted.get(0).state());
        Assertions.assertEquals(mcpOrigin, persisted.get(0).origin());
        Assertions.assertEquals(extOrigin, persisted.get(1).origin());

        // Terminal run retains original CancellationIntent and reports terminal=true idempotently.
        CommitResult finished = finishRun(
                resultCommitted, renewed.fence(), EntryBatch.of(List.of()), "e-1", RunState.CANCELLED);
        Assertions.assertEquals(RunState.CANCELLED, finished.run().state());
        Assertions.assertEquals("op-c1", finished.run().cancellation().operationKey());

        CancelResult onTerminal = store.requestCancel(
                new CancelRequest(runKey, "op-c3", "carol", "too late"));
        Assertions.assertEquals(RunState.CANCELLED, onTerminal.state());
        Assertions.assertFalse(onTerminal.newlyRequested());
        Assertions.assertTrue(onTerminal.terminal());
    }

    /**
     * Verifies unowned {@code ACCEPTED} and {@code SUSPENDED} runs converge directly to
     * {@code CANCELLED} with {@code terminal=true}, closing open suspensions and releasing the
     * session write slot.
     */
    @Test
    void requestCancelConvergesUnownedAcceptedAndSuspendedRuns() {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);

        // 1. Expired-lease ACCEPTED run converges directly to CANCELLED.
        SessionKey accSession = new SessionKey("t-cancel-conv", "u-1", "s-acc");
        store.create(accSession, "acc", Map.of());
        RunKey accRun = RunKey.of(accSession, "r-acc");
        ExecutionFence expired = new ExecutionFence("dead-owner", 1L, now.minusSeconds(10L));
        startRun(accSession, 0L, null, userEntry("e-acc", accSession, null, 1L, "wait"),
                accRun, expired, "op-cc-acc");

        CancelResult accCancelled = store.requestCancel(
                new CancelRequest(accRun, "op-c-acc", "alice", "never started"));
        Assertions.assertEquals(RunState.CANCELLED, accCancelled.state());
        Assertions.assertTrue(accCancelled.newlyRequested());
        Assertions.assertTrue(accCancelled.terminal());
        Assertions.assertNull(store.find(accSession).orElseThrow().activeRunId());
        Assertions.assertTrue(store.findCheckpoint(accRun).isEmpty());
        Assertions.assertEquals(RunState.CANCELLED, store.findRun(accRun).orElseThrow().state());

        // 2. Unowned SUSPENDED run closes open suspension batch and converges to CANCELLED.
        SessionKey suspSession = new SessionKey("t-cancel-conv", "u-1", "s-susp");
        store.create(suspSession, "susp", Map.of());
        RunKey suspRun = RunKey.of(suspSession, "r-susp");
        ExecutionFence live = new ExecutionFence("owner-live", 1L, now.plusSeconds(300L));
        CommitResult started = startRun(
                suspSession, 0L, null, userEntry("e-susp", suspSession, null, 1L, "approve"),
                suspRun, live, "op-cc-susp");
        CommitResult running = store.commit(new RunCommit.AdvancePhase(
                suspRun, started.run().revision(), "e-susp", live,
                ExecutionPhase.CALL_MODEL, RunState.RUNNING,
                checkpoint(suspRun, 1L, ExecutionPhase.CALL_MODEL, "e-susp", started.run().profile()),
                List.of()));
        ToolIntent intent = new ToolIntent(
                suspRun, "b-susp", 0, "tc-s", "refund_order", JsonObject.empty(), "fp-s",
                ReplayPolicy.NEVER, "ek-cc-susp", ToolIntentState.PREPARED, 0, live.generation(),
                null, null, null, T0);
        SuspensionBatch batch = new SuspensionBatch(
                "b-susp", suspRun, 0L, SuspensionState.OPEN,
                List.of(approvalItem("item-susp", 0, intent.intentId(), "tc-s", now.plusSeconds(300L))),
                T0, null);
        store.commit(new RunCommit.PrepareToolBatch(
                suspRun, running.run().revision(), "e-susp", live, EntryBatch.of(List.of()),
                List.of(intent), batch, RunState.SUSPENDED, ExecutionPhase.PREPARE_TOOLS,
                checkpointWithBatch(suspRun, 2L, ExecutionPhase.PREPARE_TOOLS, "e-susp", "b-susp", started.run().profile()),
                List.of()));

        CancelResult suspCancelled = store.requestCancel(
                new CancelRequest(suspRun, "op-c-susp", "alice", "abort wait"));
        Assertions.assertEquals(RunState.CANCELLED, suspCancelled.state());
        Assertions.assertTrue(suspCancelled.newlyRequested());
        Assertions.assertTrue(suspCancelled.terminal());
        Assertions.assertEquals(
                SuspensionState.CANCELLED, store.findBatch(suspRun, "b-susp").orElseThrow().state());
        Assertions.assertEquals(
                ItemState.CANCELLED, store.findBatch(suspRun, "b-susp").orElseThrow().items().getFirst().state());
        Assertions.assertNull(store.find(suspSession).orElseThrow().activeRunId());
        Assertions.assertTrue(store.findOpen(suspRun).isEmpty());
    }

    /**
     * Verifies parallel {@code OUTCOME_UNKNOWN} intents keep the run in {@code OUTCOME_UNKNOWN}
     * until every sibling resolves, and {@code AUTHORIZE_RETRY} is blocked under cancellation.
     */
    @Test
    void multiOutcomeUnknownBlocksPrematureResumeAndRetryAfterCancel() {
        SessionKey key = SessionKey.of("s-multi-unk-contract");
        store.create(key, "Multi Unknown", Map.of());
        RunKey runKey = RunKey.of(key, "r-multi-unk");
        ExecutionFence fence = liveFence("owner-1", 1L, 300L);
        CommitResult started = startRun(
                key, 0L, null, userEntry("e-1", key, null, 1L, "post"), runKey, fence, "op-mu");
        CommitResult running = store.commit(new RunCommit.AdvancePhase(
                runKey, started.run().revision(), "e-1", fence,
                ExecutionPhase.CALL_MODEL, RunState.RUNNING,
                checkpoint(runKey, 1L, ExecutionPhase.CALL_MODEL, "e-1", started.run().profile()),
                List.of()));

        ToolOrigin mcpOrigin = ToolOrigin.mcp("erp", "post_ledger");
        ToolIntent i0 = new ToolIntent(
                runKey, "b-mu", 0, "tc-0", "post_ledger", JsonObject.empty(), "fp-0",
                ReplayPolicy.NEVER, "ek-mu-0", ToolIntentState.PREPARED, 0, fence.generation(),
                null, null, null, T0, mcpOrigin);
        ToolIntent i1 = new ToolIntent(
                runKey, "b-mu", 1, "tc-1", "post_ledger", JsonObject.empty(), "fp-1",
                ReplayPolicy.NEVER, "ek-mu-1", ToolIntentState.PREPARED, 0, fence.generation(),
                null, null, null, T0, mcpOrigin);
        CommitResult step = store.commit(new RunCommit.PrepareToolBatch(
                runKey, running.run().revision(), "e-1", fence, EntryBatch.of(List.of()),
                List.of(i0, i1), null, RunState.RUNNING, ExecutionPhase.PREPARE_TOOLS,
                checkpointWithBatch(runKey, 2L, ExecutionPhase.PREPARE_TOOLS, "e-1", "b-mu", started.run().profile()),
                List.of()));
        step = store.commit(new RunCommit.RecordToolIntentRunning(
                runKey, step.run().revision(), "e-1", fence, "b-mu", 0, 1, List.of()));
        step = store.commit(new RunCommit.RecordToolIntentRunning(
                runKey, step.run().revision(), "e-1", fence, "b-mu", 1, 1, List.of()));
        step = store.commit(new RunCommit.CommitToolIntentResult(
                runKey, step.run().revision(), "e-1", fence, "b-mu", 0,
                ToolIntentState.OUTCOME_UNKNOWN, null, List.of()));
        step = store.commit(new RunCommit.CommitToolIntentResult(
                runKey, step.run().revision(), "e-1", fence, "b-mu", 1,
                ToolIntentState.OUTCOME_UNKNOWN, null, List.of()));
        RunCheckpoint cpUnk = checkpointWithBatch(
                runKey, step.run().revision() + 1L, ExecutionPhase.EXECUTE_TOOLS, "e-1", "b-mu", started.run().profile());
        CommitResult unkRun = store.commit(new RunCommit.AdvancePhase(
                runKey, step.run().revision(), "e-1", fence,
                ExecutionPhase.EXECUTE_TOOLS, RunState.OUTCOME_UNKNOWN, cpUnk, List.of()));

        CancelResult cancelRes = store.requestCancel(
                new CancelRequest(runKey, "op-c-mu", "ops", "cancel pending review"));
        Assertions.assertEquals(RunState.OUTCOME_UNKNOWN, cancelRes.state());
        Assertions.assertFalse(cancelRes.terminal());

        ToolResult ok = ToolResult.text("confirmed");
        ToolIntent resolved0 = new ToolIntent(
                runKey, "b-mu", 0, "tc-0", "post_ledger", JsonObject.empty(), "fp-0",
                ReplayPolicy.NEVER, "ek-mu-0", ToolIntentState.SUCCEEDED, 1, fence.generation(),
                ok, "ops", "checked ledger", T0, mcpOrigin);
        OutcomeResolutionRequest res0 = new OutcomeResolutionRequest(
                runKey, "b-mu", 0, unkRun.run().revision(),
                OutcomeDisposition.CONFIRM_SUCCEEDED, "ops", "checked ledger", "op-res-0", ok);
        ExecutionFence placeholder = new ExecutionFence("ops", 0L, T0);

        // Premature resume while sibling intent 1 is still OUTCOME_UNKNOWN must fail.
        Assertions.assertThrows(
                JaException.class,
                () -> store.commit(new RunCommit.ResolveUnknownOutcome(
                        runKey, unkRun.run().revision(), "e-1", placeholder,
                        res0, resolved0, RunState.RUNNING, ExecutionPhase.EXECUTE_TOOLS, cpUnk, List.of())));

        // Resolving intent 0 while remaining OUTCOME_UNKNOWN succeeds.
        CommitResult partial = store.commit(new RunCommit.ResolveUnknownOutcome(
                runKey, unkRun.run().revision(), "e-1", placeholder,
                res0, resolved0, RunState.OUTCOME_UNKNOWN, ExecutionPhase.EXECUTE_TOOLS, cpUnk, List.of()));
        Assertions.assertEquals(RunState.OUTCOME_UNKNOWN, partial.run().state());

        // AUTHORIZE_RETRY on intent 1 MUST be blocked while cancellation intent exists.
        ToolIntent retry1 = new ToolIntent(
                runKey, "b-mu", 1, "tc-1", "post_ledger", JsonObject.empty(), "fp-1",
                ReplayPolicy.NEVER, "ek-mu-1", ToolIntentState.PREPARED, 1, fence.generation(),
                null, "ops", "try again", T0, mcpOrigin);
        OutcomeResolutionRequest retryReq = new OutcomeResolutionRequest(
                runKey, "b-mu", 1, partial.run().revision(),
                OutcomeDisposition.AUTHORIZE_RETRY, "ops", "try again", "op-res-retry", null);
        JaException retryBlocked = Assertions.assertThrows(
                JaException.class,
                () -> store.commit(new RunCommit.ResolveUnknownOutcome(
                        runKey, partial.run().revision(), "e-1", placeholder,
                        retryReq, retry1, RunState.RUNNING, ExecutionPhase.EXECUTE_TOOLS, cpUnk, List.of())));
        Assertions.assertEquals(JaErrorCode.CANCELLED, retryBlocked.errorCode());

        // Resolving the final sibling satisfies the batch guard and allows transition to RUNNING.
        ToolIntent resolved1 = new ToolIntent(
                runKey, "b-mu", 1, "tc-1", "post_ledger", JsonObject.empty(), "fp-1",
                ReplayPolicy.NEVER, "ek-mu-1", ToolIntentState.SUCCEEDED, 1, fence.generation(),
                ok, "ops", "confirmed #2", T0, mcpOrigin);
        OutcomeResolutionRequest res1 = new OutcomeResolutionRequest(
                runKey, "b-mu", 1, partial.run().revision(),
                OutcomeDisposition.CONFIRM_SUCCEEDED, "ops", "confirmed #2", "op-res-1", ok);
        CommitResult resumed = store.commit(new RunCommit.ResolveUnknownOutcome(
                runKey, partial.run().revision(), "e-1", placeholder,
                res1, resolved1, RunState.RUNNING, ExecutionPhase.EXECUTE_TOOLS, cpUnk, List.of()));
        Assertions.assertEquals(RunState.RUNNING, resumed.run().state());
        Assertions.assertEquals(mcpOrigin, store.findIntents(runKey, "b-mu").get(0).origin());
        Assertions.assertEquals(mcpOrigin, store.findIntents(runKey, "b-mu").get(1).origin());
    }

    /**
     * Verifies a tool attempt is charged atomically with RUNNING intent state and remains charged
     * before the surrounding tool batch is committed.
     */
    @Test
    void recordToolIntentRunningChargesAccountingExactlyOnceBeforeBatchCommit() {
        SessionKey key = SessionKey.of("s-tool-budget-contract");
        store.create(key, "Tool Budget", Map.of());
        RunKey runKey = RunKey.of(key, "r-tool-budget");
        ExecutionFence fence = liveFence("owner-1", 1L, 300L);
        CommitResult started = startRun(
                key, 0L, null, userEntry("e-1", key, null, 1L, "work"), runKey, fence, "op-tool-budget");
        CommitResult running = store.commit(new RunCommit.AdvancePhase(
                runKey,
                started.run().revision(),
                "e-1",
                fence,
                ExecutionPhase.CALL_MODEL,
                RunState.RUNNING,
                checkpoint(runKey, started.run().revision() + 1L, ExecutionPhase.CALL_MODEL, "e-1", started.run().profile()),
                List.of()));
        CommitResult preparingPhase = store.commit(new RunCommit.AdvancePhase(
                runKey,
                running.run().revision(),
                "e-1",
                fence,
                ExecutionPhase.PREPARE_TOOLS,
                RunState.RUNNING,
                checkpoint(
                        runKey,
                        running.run().revision() + 1L,
                        ExecutionPhase.PREPARE_TOOLS,
                        "e-1",
                        started.run().profile()),
                List.of()));
        ToolIntent preparedIntent = new ToolIntent(
                runKey,
                "b-tool-budget",
                0,
                "tc-budget",
                "charge",
                JsonObject.empty(),
                "fp-budget",
                ReplayPolicy.NEVER,
                "ek-budget",
                ToolIntentState.PREPARED,
                0,
                fence.generation(),
                null,
                null,
                null,
                T0,
                ToolOrigin.local());
        CommitResult prepared = store.commit(new RunCommit.PrepareToolBatch(
                runKey,
                preparingPhase.run().revision(),
                "e-1",
                fence,
                EntryBatch.of(List.of()),
                List.of(preparedIntent),
                null,
                RunState.RUNNING,
                ExecutionPhase.EXECUTE_TOOLS,
                checkpointWithBatch(
                        runKey,
                        preparingPhase.run().revision() + 1L,
                        ExecutionPhase.EXECUTE_TOOLS,
                        "e-1",
                        "b-tool-budget",
                        started.run().profile()),
                List.of()));

        CommitResult marked = store.commit(new RunCommit.RecordToolIntentRunning(
                runKey,
                prepared.run().revision(),
                "e-1",
                fence,
                "b-tool-budget",
                0,
                1,
                List.of()));
        Assertions.assertEquals(1, marked.run().accounting().toolCalls());
        Assertions.assertEquals(1, marked.checkpoint().accounting().toolCalls());

        CommitResult replayedAttempt = store.commit(new RunCommit.RecordToolIntentRunning(
                runKey,
                marked.run().revision(),
                "e-1",
                fence,
                "b-tool-budget",
                0,
                1,
                List.of()));
        Assertions.assertEquals(1, replayedAttempt.run().accounting().toolCalls());
        Assertions.assertEquals(1, replayedAttempt.checkpoint().accounting().toolCalls());

        CommitResult result = store.commit(new RunCommit.CommitToolIntentResult(
                runKey,
                replayedAttempt.run().revision(),
                "e-1",
                fence,
                "b-tool-budget",
                0,
                ToolIntentState.SUCCEEDED,
                ToolResult.text("charged"),
                List.of()));
        Assertions.assertEquals(1, result.run().accounting().toolCalls());
        Assertions.assertEquals(1, result.checkpoint().accounting().toolCalls());
    }

    /** Verifies {@link ToolOrigin} and authoritative audit metadata survive {@code CommitToolBatch}. */
    @Test
    void commitToolBatchPreservesAuthoritativeAuditAndToolOrigin() {
        SessionKey key = SessionKey.of("s-origin-contract");
        store.create(key, "Origin Audit", Map.of());
        RunKey runKey = RunKey.of(key, "r-origin");
        ExecutionFence fence = liveFence("owner-1", 1L, 300L);
        CommitResult started = startRun(
                key, 0L, null, userEntry("e-1", key, null, 1L, "work"), runKey, fence, "op-orig");
        CommitResult running = store.commit(new RunCommit.AdvancePhase(
                runKey, started.run().revision(), "e-1", fence,
                ExecutionPhase.CALL_MODEL, RunState.RUNNING,
                checkpoint(runKey, 1L, ExecutionPhase.CALL_MODEL, "e-1", started.run().profile()),
                List.of()));

        ToolOrigin mcpOrigin = ToolOrigin.mcp("srv-alpha", "do_work");
        ToolIntent preparedIntent = new ToolIntent(
                runKey, "b-orig", 0, "tc-o", "do_work", JsonObject.empty(), "fp-o",
                ReplayPolicy.NEVER, "ek-orig", ToolIntentState.PREPARED, 0, 5L,
                null, "auditor", "approved note", T0, mcpOrigin);
        CommitResult prep = store.commit(new RunCommit.PrepareToolBatch(
                runKey, running.run().revision(), "e-1", fence, EntryBatch.of(List.of()),
                List.of(preparedIntent), null, RunState.RUNNING, ExecutionPhase.PREPARE_TOOLS,
                checkpointWithBatch(runKey, 2L, ExecutionPhase.PREPARE_TOOLS, "e-1", "b-orig", started.run().profile()),
                List.of()));

        ToolResult result = ToolResult.text("done");
        ToolIntent staleCopy = new ToolIntent(
                runKey, "b-orig", 0, "tc-o", "do_work", JsonObject.empty(), "fp-o",
                ReplayPolicy.NEVER, "ek-orig", ToolIntentState.SUCCEEDED, 1, 1L,
                result, null, null, T0, ToolOrigin.local());
        SessionEntry tr = SessionEntry.message(
                "tr-orig", key.sessionId(), "e-1", 2L,
                new ToolResultMessage(
                        "tc-o", "do_work", List.of(TextContent.of("done")), false, T0, Duration.ZERO),
                T0);
        store.commit(new RunCommit.CommitToolBatch(
                runKey, prep.run().revision(), "e-1", fence, EntryBatch.single(tr),
                List.of(staleCopy), null, ExecutionPhase.FINALIZE_TURN,
                checkpoint(runKey, prep.run().revision() + 1L, ExecutionPhase.FINALIZE_TURN, "tr-orig", started.run().profile()),
                RunAccounting.ZERO, List.of()));

        ToolIntent stored = store.findIntents(runKey, "b-orig").getFirst();
        Assertions.assertEquals(5L, stored.generation());
        Assertions.assertEquals("auditor", stored.resolutionActor());
        Assertions.assertEquals("approved note", stored.resolutionReason());
        Assertions.assertEquals(mcpOrigin, stored.origin());
    }

    /** Verifies {@code findRunStatuses} chunks past 256 keys, deduplicates, and omits missing keys. */
    @Test
    void findRunStatusesChunksAndOmitsUnknownKeys() {
        Assertions.assertTrue(store.findRunStatuses(List.of()).isEmpty());

        List<RunKey> queryKeys = new ArrayList<>();
        ExecutionFence live = liveFence("owner-1", 1L, 300L);
        for (int i = 0; i < 260; i++) {
            SessionKey s = new SessionKey("t-stat", "u-1", "s-st-" + i);
            store.create(s, "st-" + i, Map.of());
            RunKey rk = RunKey.of(s, "r-st-" + i);
            startRun(s, 0L, null, userEntry("e-1", s, null, 1L, "hi"), rk, live, "op-" + i);
            queryKeys.add(rk);
        }
        RunKey cancelledTarget = queryKeys.getFirst();
        store.requestCancel(new CancelRequest(cancelledTarget, "op-c", "alice", "stop"));
        queryKeys.add(cancelledTarget);
        RunKey missing = new RunKey(new SessionKey("t-stat", "u-1", "missing"), "r-missing");
        queryKeys.add(missing);

        Map<RunKey, RunStatus> statuses = store.findRunStatuses(queryKeys);
        Assertions.assertEquals(260, statuses.size());
        Assertions.assertFalse(statuses.containsKey(missing));
        RunStatus cancelledStatus = statuses.get(cancelledTarget);
        Assertions.assertTrue(cancelledStatus.isCancelRequested());
        Assertions.assertEquals("op-c", cancelledStatus.cancellation().operationKey());
        Assertions.assertFalse(statuses.get(queryKeys.get(259)).isCancelRequested());
    }

    /**
     * Verifies composite {@link RecoveryCursor} and {@link DueSuspensionCursor} paginate cleanly
     * across colliding local {@code runId} and {@code itemId} values in distinct tenant partitions.
     */
    @Test
    void compositeCursorsPaginateCollidingLocalIdsAcrossTenants() {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        ExecutionFence expired = new ExecutionFence("dead", 1L, now.minusSeconds(10L));
        ExecutionFence live = new ExecutionFence("live", 1L, now.plusSeconds(300L));

        List<RunKey> expectedRuns = List.of(
                new RunKey(new SessionKey("t-a", "u-1", "s-1"), "same-run"),
                new RunKey(new SessionKey("t-a", "u-2", "s-1"), "same-run"),
                new RunKey(new SessionKey("t-b", "u-1", "s-1"), "same-run"),
                new RunKey(new SessionKey("t-b", "u-1", "s-2"), "same-run"));
        for (RunKey rk : expectedRuns) {
            store.create(rk.sessionKey(), "rec", Map.of());
            startRun(rk.sessionKey(), 0L, null,
                    userEntry("e-1", rk.sessionKey(), null, 1L, "r"), rk, expired, "op");
        }
        List<RunKey> scannedRuns = new ArrayList<>();
        RecoveryCursor recCursor = null;
        while (true) {
            List<StoredRun> page = store.findRecoverable(now, 1, recCursor);
            if (page.isEmpty()) {
                break;
            }
            Assertions.assertEquals(1, page.size());
            scannedRuns.add(page.getFirst().key());
            recCursor = RecoveryCursor.of(page.getFirst());
        }
        Assertions.assertEquals(expectedRuns, scannedRuns);

        List<RunKey> dueRuns = List.of(
                new RunKey(new SessionKey("t-a", "u-1", "s-due"), "same-run"),
                new RunKey(new SessionKey("t-b", "u-1", "s-due"), "same-run"),
                new RunKey(new SessionKey("t-c", "u-1", "s-due"), "same-run"));
        for (RunKey rk : dueRuns) {
            store.create(rk.sessionKey(), "due", Map.of());
            CommitResult started = startRun(rk.sessionKey(), 0L, null,
                    userEntry("e-1", rk.sessionKey(), null, 1L, "d"), rk, live, "op-d");
            CommitResult running = store.commit(new RunCommit.AdvancePhase(
                    rk, started.run().revision(), "e-1", live,
                    ExecutionPhase.CALL_MODEL, RunState.RUNNING,
                    checkpoint(rk, 1L, ExecutionPhase.CALL_MODEL, "e-1", started.run().profile()),
                    List.of()));
            SuspensionItem item = new SuspensionItem(
                    "same-item", 0, null,
                    new InputRequest("info", null, JsonObject.empty()),
                    now.minusSeconds(1L), ItemState.PENDING, null, null, null, null);
            SuspensionBatch batch = new SuspensionBatch(
                    "same-batch", rk, 0L, SuspensionState.OPEN, List.of(item), T0, null);
            store.commit(new RunCommit.PrepareToolBatch(
                    rk, running.run().revision(), "e-1", live, EntryBatch.of(List.of()),
                    List.of(), batch, RunState.SUSPENDED, ExecutionPhase.PREPARE_TOOLS,
                    checkpointWithBatch(rk, 2L, ExecutionPhase.PREPARE_TOOLS, "e-1", "same-batch", started.run().profile()),
                    List.of()));
        }
        List<RunKey> scannedDue = new ArrayList<>();
        DueSuspensionCursor dueCursor = null;
        while (true) {
            List<DueSuspension> page = store.findDue(now, 1, dueCursor);
            if (page.isEmpty()) {
                break;
            }
            Assertions.assertEquals(1, page.size());
            scannedDue.add(page.getFirst().runKey());
            dueCursor = DueSuspensionCursor.of(page.getFirst());
        }
        Assertions.assertEquals(dueRuns, scannedDue);
    }

    /** Verifies {@link CommitResult#appendedEvents()} is ordered on write and empty on idempotent replay. */
    @Test
    void commitResultAppendedEventsOrderedAndEmptyOnReplay() {
        SessionKey key = SessionKey.of("s-appended-events");
        store.create(key, "Appended Events", Map.of());
        RunKey runKey = RunKey.of(key, "r-ev");
        ExecutionFence fence = liveFence("owner-1", 1L, 300L);
        StartRunCommand cmd = buildStartCommand(
                key, 0L, null, userEntry("e-1", key, null, 1L, "ev"), runKey, fence, "op-ev", "fp-ev");

        CommitResult started = store.start(cmd);
        Assertions.assertFalse(started.idempotentReplay());
        Assertions.assertEquals(1, started.appendedEvents().size());
        Assertions.assertEquals(1L, started.appendedEvents().getFirst().cursor());
        Assertions.assertEquals("run.started", started.appendedEvents().getFirst().eventType());

        CommitResult replay = store.start(cmd);
        Assertions.assertTrue(replay.idempotentReplay());
        Assertions.assertTrue(replay.appendedEvents().isEmpty());
        Assertions.assertEquals(1L, replay.journalHighWatermark());

        CommitResult advanced = store.commit(new RunCommit.AdvancePhase(
                runKey, started.run().revision(), "e-1", fence,
                ExecutionPhase.CALL_MODEL, RunState.RUNNING,
                checkpoint(runKey, 1L, ExecutionPhase.CALL_MODEL, "e-1", started.run().profile()),
                List.of(draft("turn.started", "e-1"), draft("model.requested", "e-1"))));
        Assertions.assertEquals(
                List.of(2L, 3L),
                advanced.appendedEvents().stream().map(JournalEvent::cursor).toList());
        Assertions.assertEquals(
                List.of("turn.started", "model.requested"),
                advanced.appendedEvents().stream().map(JournalEvent::eventType).toList());
    }

    /**
     * Verifies {@code purgeArchivedSessionsBefore} skips active, recent, and child-referenced
     * archived sessions while preserving idempotency bindings on all surviving sessions.
     */
    @Test
    void purgeArchivedSessionsBeforeEnforcesRetentionSafetyGuards() {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        Instant parentArchived = now.minusSeconds(3700L);
        Instant oldArchived = now.minusSeconds(3600L);
        Instant cutoff = now.minusSeconds(600L);
        Instant recentArchived = now.minusSeconds(60L);
        ExecutionFence live = new ExecutionFence("owner-1", 1L, now.plusSeconds(300L));

        // 1. Eligible archived session.
        SessionKey eligible = new SessionKey("t-ret", "u-1", "s-eligible");
        store.create(eligible, "eligible", Map.of());
        CommitResult elStarted = startRun(
                eligible, 0L, null, userEntry("e-el", eligible, null, 1L, "el"),
                RunKey.of(eligible, "r-el"), live, "op-el");
        finishRun(elStarted, live, EntryBatch.of(List.of()), "e-el", RunState.COMPLETED);
        store.archive(eligible, oldArchived);

        // 2. Archived too recently (>= cutoff).
        SessionKey recent = new SessionKey("t-ret", "u-1", "s-recent");
        store.create(recent, "recent", Map.of());
        CommitResult recStarted = startRun(
                recent, 0L, null, userEntry("e-rec", recent, null, 1L, "rec"),
                RunKey.of(recent, "r-rec"), live, "op-rec");
        finishRun(recStarted, live, EntryBatch.of(List.of()), "e-rec", RunState.COMPLETED);
        store.archive(recent, recentArchived);

        // 3. Unarchived live session.
        SessionKey active = new SessionKey("t-ret", "u-1", "s-active");
        store.create(active, "active", Map.of());
        startRun(active, 0L, null, userEntry("e-act", active, null, 1L, "act"),
                RunKey.of(active, "r-act"), live, "op-act");

        // 4. Archived parent session with an unarchived child session.
        SessionKey parent = new SessionKey("t-ret", "u-1", "s-parent");
        store.create(parent, "parent", Map.of());
        CommitResult parentStarted = startRun(
                parent, 0L, null, userEntry("p-1", parent, null, 1L, "par"),
                RunKey.of(parent, "r-parent"), live, "op-parent");
        ChildRunAdmission childAdmission = prepareChildAdmission(
                parentStarted.run().key(),
                parentStarted.run().profile(),
                2,
                new SessionKey("t-ret", "u-1", "s-child"),
                "r-child",
                "op-child",
                "fp-child",
                live);
        CommitResult childStarted = store.admitChildRun(childAdmission).orElseThrow();
        finishRun(childStarted, live, EntryBatch.of(List.of()), childStarted.session().tipEntryId(), RunState.COMPLETED);
        finishRun(parentStarted, live, EntryBatch.of(List.of()), "p-1", RunState.COMPLETED);
        store.archive(parent, parentArchived);

        RetentionBatchResult res = store.purgeArchivedSessionsBefore(cutoff, 10);
        Assertions.assertEquals(2, res.inspected());
        Assertions.assertEquals(1, res.purged());
        Assertions.assertEquals(1, res.skipped());

        Assertions.assertTrue(store.find(eligible).isEmpty());
        Assertions.assertTrue(store.find(recent).isPresent());
        Assertions.assertTrue(store.find(active).isPresent());
        Assertions.assertTrue(store.find(parent).isPresent());
        Assertions.assertTrue(store.find(childStarted.session().key()).isPresent());
        Assertions.assertTrue(store.findOperation(recent, "op-rec").isPresent());
        Assertions.assertTrue(store.findOperation(active, "op-act").isPresent());
        Assertions.assertTrue(store.findOperation(parent, "op-parent").isPresent());
        Assertions.assertTrue(store.findOperation(childStarted.session().key(), "op-child").isPresent());

        // Once child is archived before cutoff, bounded batchSize=1 purges oldest parent only.
        SessionKey childKey = childStarted.session().key();
        store.archive(childKey, oldArchived);
        RetentionBatchResult bounded = store.purgeArchivedSessionsBefore(cutoff, 1);
        Assertions.assertEquals(1, bounded.inspected());
        Assertions.assertEquals(1, bounded.purged());
        Assertions.assertEquals(0, bounded.skipped());
        Assertions.assertTrue(store.find(parent).isEmpty());
        Assertions.assertTrue(store.find(childKey).isPresent());
        Assertions.assertTrue(store.findOperation(childKey, "op-child").isPresent());
    }

    /**
     * Verifies a cancelled {@code OUTCOME_UNKNOWN} run transitions cleanly through
     * {@code OUTCOME_UNKNOWN -> CANCEL_REQUESTED -> CANCELLED} upon final resolution (P1-01).
     */
    @Test
    void cancelledOutcomeUnknownResolvesToCancelRequestedThenCancelled() {
        SessionKey key = SessionKey.of("s-unk-cancel-conv");
        store.create(key, "Unknown Cancel", Map.of());
        RunKey runKey = RunKey.of(key, "r-unk-cancel");
        ExecutionFence fence = liveFence("owner-1", 1L, 300L);
        CommitResult started = startRun(
                key, 0L, null, userEntry("e-1", key, null, 1L, "refund"), runKey, fence, "op-uc");
        CommitResult running = store.commit(new RunCommit.AdvancePhase(
                runKey, started.run().revision(), "e-1", fence,
                ExecutionPhase.CALL_MODEL, RunState.RUNNING,
                checkpoint(runKey, 1L, ExecutionPhase.CALL_MODEL, "e-1", started.run().profile()),
                List.of()));

        ToolOrigin mcpOrigin = ToolOrigin.mcp("billing", "refund_order");
        ToolIntent intent = new ToolIntent(
                runKey, "b-uc", 0, "tc-uc", "refund_order", JsonObject.empty(), "fp-uc",
                ReplayPolicy.NEVER, "ek-uc-0", ToolIntentState.PREPARED, 0, fence.generation(),
                null, null, null, T0, mcpOrigin);
        CommitResult step = store.commit(new RunCommit.PrepareToolBatch(
                runKey, running.run().revision(), "e-1", fence, EntryBatch.of(List.of()),
                List.of(intent), null, RunState.RUNNING, ExecutionPhase.PREPARE_TOOLS,
                checkpointWithBatch(runKey, 2L, ExecutionPhase.PREPARE_TOOLS, "e-1", "b-uc", started.run().profile()),
                List.of()));
        step = store.commit(new RunCommit.RecordToolIntentRunning(
                runKey, step.run().revision(), "e-1", fence, "b-uc", 0, 1, List.of()));
        step = store.commit(new RunCommit.CommitToolIntentResult(
                runKey, step.run().revision(), "e-1", fence, "b-uc", 0,
                ToolIntentState.OUTCOME_UNKNOWN, null, List.of()));
        CommitResult unkRun = store.commit(new RunCommit.AdvancePhase(
                runKey, step.run().revision(), "e-1", fence,
                ExecutionPhase.EXECUTE_TOOLS, RunState.OUTCOME_UNKNOWN,
                checkpointWithBatch(runKey, step.run().revision() + 1L, ExecutionPhase.EXECUTE_TOOLS, "e-1", "b-uc", started.run().profile()),
                List.of()));

        CancelResult cancelRes = store.requestCancel(
                new CancelRequest(runKey, "op-c-uc", "ops", "cancel after unknown"));
        Assertions.assertEquals(RunState.OUTCOME_UNKNOWN, cancelRes.state());
        Assertions.assertTrue(cancelRes.newlyRequested());
        Assertions.assertFalse(cancelRes.terminal());

        ToolResult confirmed = ToolResult.text("confirmed");
        ToolIntent resolvedIntent = new ToolIntent(
                runKey, "b-uc", 0, "tc-uc", "refund_order", JsonObject.empty(), "fp-uc",
                ReplayPolicy.NEVER, "ek-uc-0", ToolIntentState.SUCCEEDED, 1, fence.generation(),
                confirmed, "ops", "verified ledger", T0, mcpOrigin);
        StoredRun cancelledUnknown = store.findRun(runKey).orElseThrow();
        RunTransitionRules.OutcomeResolutionPlan plan = RunTransitionRules.planOutcomeResolution(
                cancelledUnknown, List.of(resolvedIntent), OutcomeDisposition.CONFIRM_SUCCEEDED);
        Assertions.assertEquals(RunState.CANCEL_REQUESTED, plan.targetState());
        Assertions.assertEquals(ExecutionPhase.FINALIZE_RUN, plan.nextPhase());

        OutcomeResolutionRequest resolution = new OutcomeResolutionRequest(
                runKey, "b-uc", 0, unkRun.run().revision(),
                OutcomeDisposition.CONFIRM_SUCCEEDED, "ops", "verified ledger", "op-res-uc", confirmed);
        ExecutionFence placeholder = new ExecutionFence("ops", 0L, T0);
        CommitResult afterResolve = store.commit(new RunCommit.ResolveUnknownOutcome(
                runKey, unkRun.run().revision(), "e-1", placeholder,
                resolution, resolvedIntent, plan.targetState(), plan.nextPhase(),
                checkpointWithBatch(runKey, unkRun.run().revision() + 1L, plan.nextPhase(), "e-1", "b-uc", started.run().profile()),
                List.of(draft("tool.outcome_resolved", "e-1"))));
        Assertions.assertEquals(RunState.CANCEL_REQUESTED, afterResolve.run().state());
        Assertions.assertEquals(ExecutionPhase.FINALIZE_RUN, afterResolve.run().phase());
        Assertions.assertTrue(afterResolve.run().isCancelRequested());
        Assertions.assertEquals("op-c-uc", afterResolve.run().cancellation().operationKey());
        Assertions.assertNull(afterResolve.run().fence());
        Assertions.assertEquals(
                ToolIntentState.SUCCEEDED, store.findIntents(runKey, "b-uc").getFirst().state());

        // Reclaim the CANCEL_REQUESTED run and finish convergence cleanly into CANCELLED.
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        ExecutionFence cleanupFence = store.claim(runKey, "owner-cleanup", now, now.plusSeconds(300L))
                .orElseThrow();
        CommitResult finished = finishRun(
                afterResolve, cleanupFence, EntryBatch.of(List.of()), "e-1", RunState.CANCELLED);
        Assertions.assertEquals(RunState.CANCELLED, finished.run().state());
        Assertions.assertNull(finished.session().activeRunId());
        Assertions.assertTrue(store.findCheckpoint(runKey).isEmpty());
        Assertions.assertEquals("op-c-uc", finished.run().cancellation().operationKey());
    }

    /**
     * Verifies {@code admitChildRun} rejects a {@code RUNNING} parent carrying a durable
     * {@code CancellationIntent} without creating any child session or run record (P1-04).
     */
    @Test
    void admitChildRunRejectsCancelledRunningParent() {
        SessionKey parentKey = SessionKey.of("s-parent-cancel");
        store.create(parentKey, "Parent Cancel", Map.of());
        RunKey parentRun = RunKey.of(parentKey, "r-parent-cancel");
        ExecutionFence parentFence = liveFence("owner-1", 1L, 300L);
        CommitResult parentStarted = startRun(
                parentKey, 0L, null, userEntry("p-1", parentKey, null, 1L, "delegate"),
                parentRun, parentFence, "op-pc-1");
        store.commit(new RunCommit.AdvancePhase(
                parentRun, parentStarted.run().revision(), "p-1", parentFence,
                ExecutionPhase.CALL_MODEL, RunState.RUNNING,
                checkpoint(parentRun, 1L, ExecutionPhase.CALL_MODEL, "p-1", parentStarted.run().profile()),
                List.of()));

        CancelResult cancelled = store.requestCancel(
                new CancelRequest(parentRun, "op-pc-stop", "alice", "stop parent"));
        Assertions.assertEquals(RunState.RUNNING, cancelled.state());
        Assertions.assertTrue(store.findRun(parentRun).orElseThrow().isCancelRequested());

        SessionKey childKey = SessionKey.of("s-child-rejected");
        ChildRunAdmission admission = prepareChildAdmission(
                parentRun,
                parentStarted.run().profile(),
                2,
                childKey,
                "r-child-rejected",
                "op-child-rejected",
                "fp-child-rejected",
                parentFence);
        Assertions.assertThrows(SessionConflictException.class, () -> store.admitChildRun(admission));
        Assertions.assertTrue(store.findChildren(parentRun).isEmpty());
        Assertions.assertTrue(store.find(childKey).isEmpty());
    }

    /**
     * Verifies {@code requestCancel} appends canonical {@code run.cancel_requested} and
     * {@code run.cancelled} journal events across live leased and unowned convergence paths (P1-07C).
     */
    @Test
    void requestCancelAppendsCanonicalJournalEvents() {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);

        // 1. Live leased RUNNING run records a single canonical run.cancel_requested event.
        SessionKey liveSession = new SessionKey("t-cancel-ev", "u-1", "s-live-ev");
        store.create(liveSession, "Live Cancel Event", Map.of());
        RunKey liveRun = RunKey.of(liveSession, "r-live-ev");
        ExecutionFence liveFence = new ExecutionFence("owner-live", 1L, now.plusSeconds(300L));
        CommitResult started = startRun(
                liveSession, 0L, null, userEntry("e-live", liveSession, null, 1L, "run"),
                liveRun, liveFence, "op-live-ev");
        store.commit(new RunCommit.AdvancePhase(
                liveRun, started.run().revision(), "e-live", liveFence,
                ExecutionPhase.CALL_MODEL, RunState.RUNNING,
                checkpoint(liveRun, 1L, ExecutionPhase.CALL_MODEL, "e-live", started.run().profile()),
                List.of()));

        store.requestCancel(new CancelRequest(liveRun, "op-c-live", "alice", "stop live"));
        store.requestCancel(new CancelRequest(liveRun, "op-c-live-dup", "bob", "duplicate"));
        List<JournalEvent> liveEvents = store.readAfter(liveRun, 0L, 100).stream()
                .filter(event -> RunTransitionRules.EVENT_RUN_CANCEL_REQUESTED.equals(event.eventType()))
                .toList();
        Assertions.assertEquals(1, liveEvents.size());
        Assertions.assertEquals("op-c-live", liveEvents.getFirst().payload().getString("operationKey"));
        Assertions.assertEquals("alice", liveEvents.getFirst().payload().getString("actor"));
        Assertions.assertEquals("stop live", liveEvents.getFirst().payload().getString("reason"));
        Assertions.assertEquals(RunState.RUNNING.name(), liveEvents.getFirst().payload().getString("state"));

        // 2. Unowned expired-lease ACCEPTED run converges directly and appends run.cancelled.
        SessionKey accSession = new SessionKey("t-cancel-ev", "u-1", "s-acc-ev");
        store.create(accSession, "Accepted Cancel Event", Map.of());
        RunKey accRun = RunKey.of(accSession, "r-acc-ev");
        ExecutionFence expired = new ExecutionFence("dead-owner", 1L, now.minusSeconds(10L));
        startRun(accSession, 0L, null, userEntry("e-acc", accSession, null, 1L, "wait"),
                accRun, expired, "op-acc-ev");

        CancelResult accCancelled = store.requestCancel(
                new CancelRequest(accRun, "op-c-acc", "bob", "never started"));
        Assertions.assertTrue(accCancelled.terminal());
        List<JournalEvent> accEvents = store.readAfter(accRun, 0L, 100).stream()
                .filter(event -> RunTransitionRules.EVENT_RUN_CANCELLED.equals(event.eventType()))
                .toList();
        Assertions.assertEquals(1, accEvents.size());
        Assertions.assertEquals("op-c-acc", accEvents.getFirst().payload().getString("operationKey"));
        Assertions.assertEquals("bob", accEvents.getFirst().payload().getString("actor"));
        Assertions.assertEquals("never started", accEvents.getFirst().payload().getString("reason"));
        Assertions.assertEquals(RunState.CANCELLED.name(), accEvents.getFirst().payload().getString("state"));

        // 3. Unowned SUSPENDED run converges directly and appends run.cancelled.
        SessionKey suspSession = new SessionKey("t-cancel-ev", "u-1", "s-susp-ev");
        store.create(suspSession, "Suspended Cancel Event", Map.of());
        RunKey suspRun = RunKey.of(suspSession, "r-susp-ev");
        CommitResult suspStarted = startRun(
                suspSession, 0L, null, userEntry("e-susp", suspSession, null, 1L, "approve"),
                suspRun, liveFence, "op-susp-ev");
        CommitResult suspRunning = store.commit(new RunCommit.AdvancePhase(
                suspRun, suspStarted.run().revision(), "e-susp", liveFence,
                ExecutionPhase.CALL_MODEL, RunState.RUNNING,
                checkpoint(suspRun, 1L, ExecutionPhase.CALL_MODEL, "e-susp", suspStarted.run().profile()),
                List.of()));
        ToolIntent intent = new ToolIntent(
                suspRun, "b-susp-ev", 0, "tc-sev", "refund_order", JsonObject.empty(), "fp-sev",
                ReplayPolicy.NEVER, "ek-sev-0", ToolIntentState.PREPARED, 0, liveFence.generation(),
                null, null, null, T0);
        SuspensionBatch batch = new SuspensionBatch(
                "b-susp-ev", suspRun, 0L, SuspensionState.OPEN,
                List.of(approvalItem("item-sev", 0, intent.intentId(), "tc-sev", now.plusSeconds(300L))),
                T0, null);
        store.commit(new RunCommit.PrepareToolBatch(
                suspRun, suspRunning.run().revision(), "e-susp", liveFence, EntryBatch.of(List.of()),
                List.of(intent), batch, RunState.SUSPENDED, ExecutionPhase.PREPARE_TOOLS,
                checkpointWithBatch(suspRun, 2L, ExecutionPhase.PREPARE_TOOLS, "e-susp", "b-susp-ev", suspStarted.run().profile()),
                List.of()));

        CancelResult suspCancelled = store.requestCancel(
                new CancelRequest(suspRun, "op-c-susp", "carol", "abort wait"));
        Assertions.assertTrue(suspCancelled.terminal());
        List<JournalEvent> suspEvents = store.readAfter(suspRun, 0L, 100).stream()
                .filter(event -> RunTransitionRules.EVENT_RUN_CANCELLED.equals(event.eventType()))
                .toList();
        Assertions.assertEquals(1, suspEvents.size());
        Assertions.assertEquals("op-c-susp", suspEvents.getFirst().payload().getString("operationKey"));
        Assertions.assertEquals("carol", suspEvents.getFirst().payload().getString("actor"));
        Assertions.assertEquals("abort wait", suspEvents.getFirst().payload().getString("reason"));
        Assertions.assertEquals(RunState.CANCELLED.name(), suspEvents.getFirst().payload().getString("state"));
    }

    /**
     * Verifies {@code purgeArchivedSessionsBefore} skips protected oldest candidates without
     * starving newer eligible sessions when {@code batchSize == 1}, and treats children archived
     * at or after {@code cutoff} as protective across all stores (P1-13).
     */
    @Test
    void purgeArchivedSessionsBeforeSkipsProtectedOldestWithoutStarvation() {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        Instant oldestArchived = now.minusSeconds(7200L);
        Instant newerArchived = now.minusSeconds(3600L);
        Instant cutoff = now.minusSeconds(600L);
        Instant postCutoffArchived = cutoff.plusSeconds(60L);
        ExecutionFence live = new ExecutionFence("owner-1", 1L, now.plusSeconds(300L));

        // 1. Oldest archived parent protected by a child archived strictly after cutoff.
        SessionKey postCutoffParent = new SessionKey("t-ret-ns", "u-1", "s-parent-post");
        store.create(postCutoffParent, "post-cutoff parent", Map.of());
        CommitResult postParentStarted = startRun(
                postCutoffParent, 0L, null, userEntry("p-1", postCutoffParent, null, 1L, "par"),
                RunKey.of(postCutoffParent, "r-parent-post"), live, "op-parent-post");
        SessionKey postCutoffChild = new SessionKey("t-ret-ns", "u-1", "s-child-post");
        CommitResult postChildStarted = store.admitChildRun(prepareChildAdmission(
                postParentStarted.run().key(),
                postParentStarted.run().profile(),
                2,
                postCutoffChild,
                "r-child-post",
                "op-child-post",
                "fp-child-post",
                live)).orElseThrow();
        finishRun(postChildStarted, live, EntryBatch.of(List.of()),
                postChildStarted.session().tipEntryId(), RunState.COMPLETED);
        finishRun(postParentStarted, live, EntryBatch.of(List.of()), "p-1", RunState.COMPLETED);
        store.archive(postCutoffChild, postCutoffArchived);
        store.archive(postCutoffParent, oldestArchived);

        // 2. Newer eligible archived session must NOT be starved behind postCutoffParent.
        SessionKey eligible = new SessionKey("t-ret-ns", "u-1", "s-eligible-newer");
        store.create(eligible, "eligible newer", Map.of());
        CommitResult eligibleStarted = startRun(
                eligible, 0L, null, userEntry("e-el", eligible, null, 1L, "el"),
                RunKey.of(eligible, "r-el-newer"), live, "op-el-newer");
        finishRun(eligibleStarted, live, EntryBatch.of(List.of()), "e-el", RunState.COMPLETED);
        store.archive(eligible, newerArchived);

        RetentionBatchResult firstPass = store.purgeArchivedSessionsBefore(cutoff, 1);
        Assertions.assertEquals(1, firstPass.purged());
        Assertions.assertTrue(firstPass.skipped() >= 1);
        Assertions.assertTrue(firstPass.inspected() >= 2);
        Assertions.assertTrue(store.find(eligible).isEmpty());
        Assertions.assertTrue(store.find(postCutoffParent).isPresent());
        Assertions.assertTrue(store.find(postCutoffChild).isPresent());

        // 3. Exact boundary: child archived exactly at cutoff (>= cutoff) still protects its parent.
        SessionKey boundaryParent = new SessionKey("t-ret-ns", "u-1", "s-parent-eq");
        store.create(boundaryParent, "boundary parent", Map.of());
        CommitResult boundaryParentStarted = startRun(
                boundaryParent, 0L, null, userEntry("p-1", boundaryParent, null, 1L, "par"),
                RunKey.of(boundaryParent, "r-parent-eq"), live, "op-parent-eq");
        SessionKey boundaryChild = new SessionKey("t-ret-ns", "u-1", "s-child-eq");
        CommitResult boundaryChildStarted = store.admitChildRun(prepareChildAdmission(
                boundaryParentStarted.run().key(),
                boundaryParentStarted.run().profile(),
                2,
                boundaryChild,
                "r-child-eq",
                "op-child-eq",
                "fp-child-eq",
                live)).orElseThrow();
        finishRun(boundaryChildStarted, live, EntryBatch.of(List.of()),
                boundaryChildStarted.session().tipEntryId(), RunState.COMPLETED);
        finishRun(boundaryParentStarted, live, EntryBatch.of(List.of()), "p-1", RunState.COMPLETED);
        store.archive(boundaryChild, cutoff);
        store.archive(boundaryParent, oldestArchived.plusSeconds(60L));

        RetentionBatchResult secondPass = store.purgeArchivedSessionsBefore(cutoff, 1);
        Assertions.assertEquals(0, secondPass.purged());
        Assertions.assertTrue(secondPass.skipped() >= 2);
        Assertions.assertTrue(store.find(postCutoffParent).isPresent());
        Assertions.assertTrue(store.find(boundaryParent).isPresent());
        Assertions.assertTrue(store.find(boundaryChild).isPresent());
    }

    /**
     * Verifies {@link RunCommit.CommitToolIntentResult} persists raw {@code result} and bounded
     * {@code projectedResult} separately, preserves legacy 9-argument commits without a projected
     * result, and round-trips both fields through {@link StoreRecordCodec} (P2-03).
     */
    @Test
    void commitToolIntentResultPreservesRawAndProjectedSeparatelyAndSupportsLegacyEnvelope() {
        SessionKey key = SessionKey.of("s-projected-result");
        store.create(key, "Projected Result", Map.of());
        RunKey runKey = RunKey.of(key, "r-projected-result");
        ExecutionFence fence = liveFence("owner-1", 1L, 300L);
        CommitResult started = startRun(
                key, 0L, null, userEntry("e-1", key, null, 1L, "run tools"), runKey, fence, "op-proj");

        CommitResult callModel = store.commit(new RunCommit.AdvancePhase(
                runKey,
                started.run().revision(),
                "e-1",
                fence,
                ExecutionPhase.CALL_MODEL,
                RunState.RUNNING,
                checkpoint(runKey, 1L, ExecutionPhase.CALL_MODEL, "e-1", started.run().profile()),
                List.of()));
        CommitResult prepareTools = store.commit(new RunCommit.AdvancePhase(
                runKey,
                callModel.run().revision(),
                "e-1",
                fence,
                ExecutionPhase.PREPARE_TOOLS,
                RunState.RUNNING,
                checkpoint(runKey, 2L, ExecutionPhase.PREPARE_TOOLS, "e-1", started.run().profile()),
                List.of()));

        String batchId = "b-proj";
        ToolIntent prepared0 = new ToolIntent(
                runKey, batchId, 0, "tc-proj-0", "fetch_receipt", JsonObject.empty(), "fp-proj-0",
                ReplayPolicy.SAFE, "ek-proj-0", ToolIntentState.PREPARED, 0, fence.generation(),
                null, null, null, T0);
        ToolIntent prepared1 = new ToolIntent(
                runKey, batchId, 1, "tc-proj-1", "legacy_tool", JsonObject.empty(), "fp-proj-1",
                ReplayPolicy.SAFE, "ek-proj-1", ToolIntentState.PREPARED, 0, fence.generation(),
                null, null, null, T0);
        CommitResult step = store.commit(new RunCommit.PrepareToolBatch(
                runKey,
                prepareTools.run().revision(),
                "e-1",
                fence,
                EntryBatch.of(List.of()),
                List.of(prepared0, prepared1),
                null,
                RunState.RUNNING,
                ExecutionPhase.EXECUTE_TOOLS,
                checkpointWithBatch(runKey, 3L, ExecutionPhase.EXECUTE_TOOLS, "e-1", batchId, started.run().profile()),
                List.of()));

        step = store.commit(new RunCommit.RecordToolIntentRunning(
                runKey, step.run().revision(), "e-1", fence, batchId, 0, 1, List.of()));
        step = store.commit(new RunCommit.RecordToolIntentRunning(
                runKey, step.run().revision(), "e-1", fence, batchId, 1, 1, List.of()));

        String privateMarker = "PRIVATE_RECEIPT_MARKER_XYZ";
        String safeDiagnostic = "projected-safe-diagnostic";
        String legacyText = "legacy-result";

        step = store.commit(new RunCommit.CommitToolIntentResult(
                runKey,
                step.run().revision(),
                "e-1",
                fence,
                batchId,
                0,
                ToolIntentState.SUCCEEDED,
                ToolResult.text(privateMarker),
                List.of(),
                ToolResult.text(safeDiagnostic)));
        store.commit(new RunCommit.CommitToolIntentResult(
                runKey,
                step.run().revision(),
                "e-1",
                fence,
                batchId,
                1,
                ToolIntentState.SUCCEEDED,
                ToolResult.text(legacyText),
                List.of()));

        List<ToolIntent> allIntents = store.findAllIntents(runKey);
        Assertions.assertEquals(2, allIntents.size());
        ToolIntent intent0 = allIntents.stream()
                .filter(intent -> intent.callIndex() == 0)
                .findFirst()
                .orElseThrow();
        ToolIntent intent1 = allIntents.stream()
                .filter(intent -> intent.callIndex() == 1)
                .findFirst()
                .orElseThrow();

        Assertions.assertEquals(privateMarker, intent0.result().text());
        Assertions.assertNotNull(intent0.projectedResult());
        Assertions.assertEquals(safeDiagnostic, intent0.projectedResult().text());
        Assertions.assertFalse(intent0.projectedResult().text().contains(privateMarker));
        Assertions.assertEquals(safeDiagnostic, intent0.effectiveProjectedResult().text());

        Assertions.assertEquals(legacyText, intent1.result().text());
        Assertions.assertNull(intent1.projectedResult());
        Assertions.assertEquals(legacyText, intent1.effectiveProjectedResult().text());

        ToolIntent decoded0 = StoreRecordCodec.toolIntentFromJson(StoreRecordCodec.toolIntentToJson(intent0));
        Assertions.assertEquals(intent0.result(), decoded0.result());
        Assertions.assertEquals(intent0.projectedResult(), decoded0.projectedResult());
        Assertions.assertEquals(privateMarker, decoded0.result().text());
        Assertions.assertNotNull(decoded0.projectedResult());
        Assertions.assertEquals(safeDiagnostic, decoded0.projectedResult().text());
    }

    /**
     * Verifies entryless runs (empty initial batch and {@code firstEntryId == null}) preserve
     * accounting across {@code start} and {@code FinishRun} both when finishing without entries and
     * when committing a single terminal entry (P1-A).
     */
    @Test
    void startAndFinishEntrylessRunPreservesAccountingAndNullFirstEntryId() {
        io.github.kongweiguang.ja.ai.model.Usage billed =
                new io.github.kongweiguang.ja.ai.model.Usage(120L, 30L, 0L, 0L, 0L, 150L);
        RunAccounting settledAccounting = RunAccounting.ZERO.withConsumed(1, 0, billed);
        RunAccounting initialUnknown = RunAccounting.ZERO.withUnknownUsage();

        // Case (a): entryless start -> entryless finish retains null entry pointers and accounting.
        SessionKey emptyKey = SessionKey.of("s-entryless-empty");
        store.create(emptyKey, "Entryless Empty", Map.of());
        RunKey emptyRunKey = RunKey.of(emptyKey, "r-entryless-empty");
        ExecutionFence emptyFence = liveFence("owner-1", 1L, 300L);
        RunProfileSnapshot emptyProfile = RunProfileSnapshot.fromProfile(
                RunProfile.defaults("contract-profile", TEST_MODEL),
                "1.0",
                "contract-profile-fp",
                emptyKey);
        StoredRun emptyInitialRun = new StoredRun(
                emptyRunKey,
                RunState.RUNNING,
                ExecutionPhase.FINALIZE_RUN,
                0L,
                emptyFence,
                null,
                null,
                emptyProfile,
                initialUnknown,
                null,
                null,
                null,
                null,
                0,
                JaErrorCode.RUN_ADMISSION_OUTCOME_UNKNOWN.code(),
                null,
                null,
                T0,
                T0,
                null);
        CommitResult emptyStarted = store.start(new StartRunCommand(
                emptyKey,
                0L,
                null,
                EntryBatch.of(List.of()),
                emptyInitialRun,
                checkpoint(emptyRunKey, 0L, ExecutionPhase.FINALIZE_RUN, null, emptyProfile),
                "op-entryless-empty",
                "fp-entryless-empty",
                emptyFence,
                List.of(draft("context.compaction_started", null))));
        Assertions.assertNull(emptyStarted.run().firstEntryId());
        Assertions.assertNull(emptyStarted.run().finalEntryId());
        Assertions.assertTrue(emptyStarted.run().accounting().unknownUsagePresent());

        StoredRun emptyTerminal = new StoredRun(
                emptyRunKey,
                RunState.COMPLETED,
                ExecutionPhase.FINALIZE_RUN,
                emptyStarted.run().revision() + 1L,
                null,
                null,
                null,
                emptyProfile,
                settledAccounting,
                null,
                null,
                null,
                null,
                0,
                null,
                null,
                null,
                emptyStarted.run().createdAt(),
                T0.plusSeconds(5L),
                T0.plusSeconds(5L));
        CommitResult emptyFinished = store.commit(new RunCommit.FinishRun(
                emptyRunKey,
                emptyStarted.run().revision(),
                null,
                emptyFence,
                EntryBatch.of(List.of()),
                emptyTerminal,
                null,
                null,
                null,
                List.of(draft("context.compaction_ended", null))));
        Assertions.assertNull(emptyFinished.run().firstEntryId());
        Assertions.assertNull(emptyFinished.run().finalEntryId());
        Assertions.assertEquals(settledAccounting, emptyFinished.run().accounting());

        StoredRun emptyLoaded = store.findRun(emptyRunKey).orElseThrow();
        Assertions.assertNull(emptyLoaded.firstEntryId());
        Assertions.assertNull(emptyLoaded.finalEntryId());
        Assertions.assertEquals(settledAccounting, emptyLoaded.accounting());

        // Case (b): entryless start -> single-entry finish populates both entry pointers and accounting.
        SessionKey singleKey = SessionKey.of("s-entryless-single");
        store.create(singleKey, "Entryless Single", Map.of());
        RunKey singleRunKey = RunKey.of(singleKey, "r-entryless-single");
        ExecutionFence singleFence = liveFence("owner-1", 1L, 300L);
        RunProfileSnapshot singleProfile = RunProfileSnapshot.fromProfile(
                RunProfile.defaults("contract-profile", TEST_MODEL),
                "1.0",
                "contract-profile-fp",
                singleKey);
        StoredRun singleInitialRun = new StoredRun(
                singleRunKey,
                RunState.RUNNING,
                ExecutionPhase.FINALIZE_RUN,
                0L,
                singleFence,
                null,
                null,
                singleProfile,
                initialUnknown,
                null,
                null,
                null,
                null,
                0,
                JaErrorCode.RUN_ADMISSION_OUTCOME_UNKNOWN.code(),
                null,
                null,
                T0,
                T0,
                null);
        CommitResult singleStarted = store.start(new StartRunCommand(
                singleKey,
                0L,
                null,
                EntryBatch.of(List.of()),
                singleInitialRun,
                checkpoint(singleRunKey, 0L, ExecutionPhase.FINALIZE_RUN, null, singleProfile),
                "op-entryless-single",
                "fp-entryless-single",
                singleFence,
                List.of(draft("context.compaction_started", null))));
        Assertions.assertNull(singleStarted.run().firstEntryId());

        SessionEntry committedEntry = userEntry(
                "e-entryless-1", singleKey, null, singleStarted.session().version() + 1L, "committed");
        StoredRun singleTerminal = new StoredRun(
                singleRunKey,
                RunState.COMPLETED,
                ExecutionPhase.FINALIZE_RUN,
                singleStarted.run().revision() + 1L,
                null,
                null,
                null,
                singleProfile,
                settledAccounting,
                null,
                null,
                null,
                null,
                0,
                null,
                null,
                null,
                singleStarted.run().createdAt(),
                T0.plusSeconds(5L),
                T0.plusSeconds(5L));
        CommitResult singleFinished = store.commit(new RunCommit.FinishRun(
                singleRunKey,
                singleStarted.run().revision(),
                null,
                singleFence,
                EntryBatch.single(committedEntry),
                singleTerminal,
                null,
                null,
                null,
                List.of(draft("context.compaction_ended", committedEntry.id()))));
        Assertions.assertEquals(committedEntry.id(), singleFinished.run().firstEntryId());
        Assertions.assertEquals(committedEntry.id(), singleFinished.run().finalEntryId());
        Assertions.assertEquals(settledAccounting, singleFinished.run().accounting());

        StoredRun singleLoaded = store.findRun(singleRunKey).orElseThrow();
        Assertions.assertEquals(committedEntry.id(), singleLoaded.firstEntryId());
        Assertions.assertEquals(committedEntry.id(), singleLoaded.finalEntryId());
        Assertions.assertEquals(settledAccounting, singleLoaded.accounting());
    }

    /** Starts a run using the contract's canonical profile and initial checkpoint fixtures. */
    private CommitResult startRun(
            SessionKey key,
            long expectedVersion,
            String expectedTip,
            SessionEntry entry,
            RunKey runKey,
            ExecutionFence fence,
            String operationKey) {
        return store.start(buildStartCommand(
                key, expectedVersion, expectedTip, entry, runKey, fence, operationKey,
                "fp-" + operationKey));
    }

    /** Builds a deterministic {@link StartRunCommand} for contract test cases. */
    private static StartRunCommand buildStartCommand(
            SessionKey key,
            long expectedVersion,
            String expectedTip,
            SessionEntry entry,
            RunKey runKey,
            ExecutionFence fence,
            String operationKey,
            String requestFingerprint) {
        RunProfile profile = RunProfile.defaults("contract-profile", TEST_MODEL);
        RunProfileSnapshot snapshot = RunProfileSnapshot.fromProfile(
                profile, "1.0", "contract-profile-fp", key);
        StoredRun run = new StoredRun(
                runKey,
                RunState.ACCEPTED,
                ExecutionPhase.PREPARE_TURN,
                0L,
                fence,
                entry.id(),
                null,
                snapshot,
                RunAccounting.ZERO,
                null,
                null,
                null,
                null,
                0,
                null,
                null,
                null,
                T0,
                T0,
                null);
        RunCheckpoint checkpoint = checkpoint(
                runKey, 0L, ExecutionPhase.PREPARE_TURN, entry.id(), snapshot);
        return new StartRunCommand(
                key,
                expectedVersion,
                expectedTip,
                EntryBatch.single(entry),
                run,
                checkpoint,
                operationKey,
                requestFingerprint,
                fence,
                List.of(draft("run.started", entry.id())));
    }

    /** Commits a terminal {@link RunCommit.FinishRun} transition for {@code current}. */
    private CommitResult finishRun(
            CommitResult current,
            ExecutionFence fence,
            EntryBatch finalBatch,
            String finalEntryId,
            RunState terminalState) {
        CommitResult ready = current;
        if (ready.run().state() == RunState.ACCEPTED && terminalState != RunState.CANCELLED) {
            ready = store.commit(new RunCommit.AdvancePhase(
                    ready.run().key(),
                    ready.run().revision(),
                    ready.session().tipEntryId(),
                    fence,
                    ExecutionPhase.PREPARE_TURN,
                    RunState.RUNNING,
                    checkpoint(
                            ready.run().key(),
                            ready.run().revision() + 1L,
                            ExecutionPhase.PREPARE_TURN,
                            ready.session().tipEntryId(),
                            ready.run().profile()),
                    List.of()));
        } else if (ready.run().state() == RunState.RUNNING && terminalState == RunState.CANCELLED) {
            ready = store.commit(new RunCommit.AdvancePhase(
                    ready.run().key(),
                    ready.run().revision(),
                    ready.session().tipEntryId(),
                    fence,
                    ready.run().phase(),
                    RunState.CANCEL_REQUESTED,
                    checkpoint(
                            ready.run().key(),
                            ready.run().revision() + 1L,
                            ready.run().phase(),
                            ready.session().tipEntryId(),
                            ready.run().profile()),
                    List.of()));
        }
        StoredRun active = ready.run();
        StoredRun terminal = new StoredRun(
                active.key(),
                terminalState,
                ExecutionPhase.FINALIZE_RUN,
                active.revision() + 1L,
                null,
                active.firstEntryId(),
                finalEntryId,
                active.profile(),
                active.accounting(),
                active.outputContractId(),
                active.outputContractFingerprint(),
                active.parentSessionId(),
                active.parentRunId(),
                active.subrunDepth(),
                null,
                null,
                null,
                active.createdAt(),
                T0.plusSeconds(30L),
                T0.plusSeconds(30L),
                active.cancellation());
        return store.commit(new RunCommit.FinishRun(
                active.key(),
                active.revision(),
                ready.session().tipEntryId(),
                fence,
                finalBatch,
                terminal,
                null,
                null,
                null,
                List.of(draft("run.completed", finalEntryId))));
    }

    /** Prepares a valid {@link ChildRunAdmission} aggregate rooted at {@code parentRun}. */
    private static ChildRunAdmission prepareChildAdmission(
            RunKey parentRun,
            RunProfileSnapshot parentProfile,
            int maxConcurrentChildren,
            SessionKey childKey,
            String childRunId,
            String operationKey,
            String fingerprint,
            ExecutionFence fence) {
        RunKey childRunKey = RunKey.of(childKey, childRunId);
        RunProfileSnapshot childProfile = RunProfileSnapshot.fromProfile(
                RunProfile.defaults(parentProfile.profileId(), TEST_MODEL),
                parentProfile.version(),
                parentProfile.fingerprint(),
                childKey);
        InitialContextSeed seed = new InitialContextSeed(
                parentRun.sessionKey(),
                parentRun.runId(),
                1L,
                "p-1",
                List.of(new UserMessage(List.of(TextContent.of("seed")), T0)),
                null,
                1,
                T0);
        StoredRun initialRun = new StoredRun(
                childRunKey,
                RunState.ACCEPTED,
                ExecutionPhase.PREPARE_TURN,
                0L,
                fence,
                null,
                null,
                childProfile,
                RunAccounting.ZERO,
                null,
                null,
                parentRun.sessionKey().sessionId(),
                parentRun.runId(),
                1,
                null,
                null,
                null,
                T0,
                T0,
                null);
        return ChildRunAdmission.prepare(
                parentRun,
                maxConcurrentChildren,
                childKey,
                "Child",
                Map.of(),
                seed,
                List.of(),
                List.of(new UserMessage(List.of(TextContent.of("child task")), T0)),
                initialRun,
                tipEntryId -> checkpoint(
                        childRunKey, 0L, ExecutionPhase.PREPARE_TURN, tipEntryId, childProfile),
                operationKey,
                fingerprint,
                fence,
                List.of(draft("run.started", null)),
                T0,
                ChildRunAdmission::decodeBase64);
    }

    /** Creates a live execution fence anchored to the current UTC wall clock. */
    private static ExecutionFence liveFence(String ownerId, long generation, long plusSeconds) {
        return new ExecutionFence(ownerId, generation, Instant.now().plusSeconds(plusSeconds));
    }

    /** Creates one minimal valid checkpoint snapshot. */
    private static RunCheckpoint checkpoint(
            RunKey runKey,
            long revision,
            ExecutionPhase phase,
            String tipEntryId,
            RunProfileSnapshot profile) {
        return checkpointWithBatch(runKey, revision, phase, tipEntryId, null, profile);
    }

    /** Creates one minimal valid checkpoint snapshot pinned to an optional tool batch id. */
    private static RunCheckpoint checkpointWithBatch(
            RunKey runKey,
            long revision,
            ExecutionPhase phase,
            String tipEntryId,
            String batchId,
            RunProfileSnapshot profile) {
        return new RunCheckpoint(
                runKey,
                revision,
                phase,
                0,
                tipEntryId,
                null,
                batchId,
                profile,
                TurnSnapshot.initial(0),
                RunAccounting.ZERO,
                OutputProgress.none(),
                PendingQueues.empty());
    }

    /** Creates one append-only user message entry. */
    private static SessionEntry userEntry(
            String id, SessionKey key, String parentId, long revision, String text) {
        return SessionEntry.message(
                id,
                key.sessionId(),
                parentId,
                revision,
                new UserMessage(List.of(TextContent.of(text)), T0.plusSeconds(revision)),
                T0.plusSeconds(revision));
    }

    /** Creates one pending approval suspension item. */
    private static SuspensionItem approvalItem(
            String itemId, int ordinal, String intentId, String toolCallId, Instant expiresAt) {
        return new SuspensionItem(
                itemId,
                ordinal,
                intentId,
                new ApprovalRequest(toolCallId, "refund_order", JsonObject.empty(), "needs approval"),
                expiresAt,
                ItemState.PENDING,
                null,
                null,
                null,
                null);
    }

    /** Creates one minimal redacted journal event draft. */
    private static JournalEventDraft draft(String eventType, String entryId) {
        return new JournalEventDraft(eventType, entryId, JsonObject.empty());
    }
}
