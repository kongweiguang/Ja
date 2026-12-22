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
import io.github.kongweiguang.ja.agent.suspension.ItemState;
import io.github.kongweiguang.ja.agent.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.agent.suspension.SuspensionItem;
import io.github.kongweiguang.ja.agent.suspension.SuspensionState;
import io.github.kongweiguang.ja.agent.suspension.SuspensionSubmission;
import io.github.kongweiguang.ja.agent.tool.ReplayPolicy;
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
        Assertions.assertTrue(store.renew(runKey, initialFence, now.plusSeconds(120L)));
        Assertions.assertFalse(store.renew(
                runKey, new ExecutionFence("owner-2", 1L, now.plusSeconds(20L)), now.plusSeconds(180L)));
        Assertions.assertFalse(store.renew(
                runKey, new ExecutionFence("owner-1", 0L, now.plusSeconds(20L)), now.plusSeconds(180L)));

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
        List<StoredRun> page2 = store.findRecoverable(afterExpiry, 1, page1.getFirst().runId());
        Assertions.assertEquals(1, page2.size());
        Assertions.assertNotEquals(page1.getFirst().runId(), page2.getFirst().runId());
        Assertions.assertTrue(store.findRecoverable(afterExpiry, 1, page2.getFirst().runId()).isEmpty());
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

        Assertions.assertFalse(store.renew(runKey, expired, Instant.now().plusSeconds(60L)));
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
        StoredRun active = current.run();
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
                T0.plusSeconds(30L));
        return store.commit(new RunCommit.FinishRun(
                active.key(),
                active.revision(),
                current.session().tipEntryId(),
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
