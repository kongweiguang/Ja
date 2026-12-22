/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.store.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.execution.ExecutionPhase;
import io.github.kongweiguang.ja.agent.domain.execution.RunCheckpoint;
import io.github.kongweiguang.ja.agent.domain.governance.RunAccounting;
import io.github.kongweiguang.ja.agent.domain.intent.OutcomeDisposition;
import io.github.kongweiguang.ja.agent.domain.intent.OutcomeResolutionRequest;
import io.github.kongweiguang.ja.agent.domain.intent.ToolIntent;
import io.github.kongweiguang.ja.agent.domain.intent.ToolIntentState;
import io.github.kongweiguang.ja.agent.domain.run.ExecutionFence;
import io.github.kongweiguang.ja.agent.domain.run.RunKey;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.ChildRunAdmission;
import io.github.kongweiguang.ja.agent.domain.session.CommitResult;
import io.github.kongweiguang.ja.agent.domain.session.CompactionPayload;
import io.github.kongweiguang.ja.agent.domain.session.EntryBatch;
import io.github.kongweiguang.ja.agent.domain.session.EntryType;
import io.github.kongweiguang.ja.agent.domain.session.JournalEvent;
import io.github.kongweiguang.ja.agent.domain.session.JournalEventDraft;
import io.github.kongweiguang.ja.agent.domain.session.MessageCodec;
import io.github.kongweiguang.ja.agent.domain.session.RunCommit;
import io.github.kongweiguang.ja.agent.domain.session.SessionBusyException;
import io.github.kongweiguang.ja.agent.domain.session.SessionConflictException;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionReadView;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.domain.session.StartRunCommand;
import io.github.kongweiguang.ja.agent.domain.session.StoredAttachment;
import io.github.kongweiguang.ja.agent.domain.session.StoredRun;
import io.github.kongweiguang.ja.agent.domain.session.SuspensionSubmitResult;
import io.github.kongweiguang.ja.agent.domain.subrun.InitialContextSeed;
import io.github.kongweiguang.ja.agent.domain.suspension.ApprovalAnswer;
import io.github.kongweiguang.ja.agent.domain.suspension.ApprovalRequest;
import io.github.kongweiguang.ja.agent.domain.suspension.DueSuspension;
import io.github.kongweiguang.ja.agent.domain.suspension.InputRequest;
import io.github.kongweiguang.ja.agent.domain.suspension.ItemState;
import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionItem;
import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionState;
import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionSubmission;
import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.ImageContent;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Verifies the clean-slate 10-table Ja 1.0 JDBC adapter across H2 default and PostgreSQL modes
 * covering DB01, DB02, and DB05 through DB15.
 *
 * @author kongweiguang
 */
class JdbcAgentStoreContractTest {
    private static final Instant BASE = JdbcV1TestFixtures.BASE_TIME;

    /** Exercises all nine sealed RunCommit variants atomically across all affected tables (DB06). */
    @ParameterizedTest
    @ValueSource(strings = {"", ";MODE=PostgreSQL"})
    void allNineRunCommitVariantsAndSuspensionLifecycleAreAtomic(String mode) throws SQLException {
        JdbcDataSource ds = JdbcTestSupport.dataSource(mode);
        JdbcSessionStore store = JdbcTestSupport.store(ds);
        SessionKey sessionKey = new SessionKey("t1", "u1", "s-commits");
        store.create(sessionKey, "Commits", Map.of("env", "test"));
        RunKey runKey = new RunKey(sessionKey, "r1");
        ExecutionFence initialFence = new ExecutionFence("owner-a", 1L, Instant.now().plusSeconds(60));

        StartRunCommand start = JdbcV1TestFixtures.startCommand(
                sessionKey, 0L, null, "r1", "op-start-1", "fp-start-1", initialFence, BASE);
        CommitResult started = store.start(start);
        assertFalse(started.idempotentReplay());
        assertEquals("r1", started.session().activeRunId());
        assertEquals(1L, started.journalHighWatermark());

        // 1. AdvancePhase: ACCEPTED/PREPARE_TURN -> RUNNING/CALL_MODEL
        RunCheckpoint cp1 = JdbcV1TestFixtures.checkpoint(
                runKey, 1L, ExecutionPhase.CALL_MODEL, 0, started.session().tipEntryId(), null, null);
        CommitResult advanced = store.commit(new RunCommit.AdvancePhase(
                runKey,
                0L,
                started.session().tipEntryId(),
                initialFence,
                ExecutionPhase.CALL_MODEL,
                RunState.RUNNING,
                cp1,
                List.of(milestone("turn.phase_advanced", started.session().tipEntryId()))));
        assertEquals(RunState.RUNNING, advanced.run().state());
        assertEquals(ExecutionPhase.CALL_MODEL, advanced.run().phase());

        // 2. CommitModelResponse: append assistant entry -> PREPARE_TOOLS
        SessionEntry assistantEntry = JdbcTestSupport.entry(
                sessionKey.sessionId(), "e-asst-1", advanced.session().tipEntryId(), 2L, "calling tool");
        RunCheckpoint cp2 = JdbcV1TestFixtures.checkpoint(
                runKey, 2L, ExecutionPhase.PREPARE_TOOLS, 0, assistantEntry.id(), assistantEntry.id(), "batch-1");
        CommitResult modelCommitted = store.commit(new RunCommit.CommitModelResponse(
                runKey,
                advanced.run().revision(),
                advanced.session().tipEntryId(),
                initialFence,
                EntryBatch.single(assistantEntry),
                RunState.RUNNING,
                ExecutionPhase.PREPARE_TOOLS,
                cp2,
                RunAccounting.ZERO,
                List.of(milestone("model.responded", assistantEntry.id()))));
        assertEquals(assistantEntry.id(), modelCommitted.session().tipEntryId());

        // 3. OpenSuspension: freeze intent + open approval batch -> SUSPENDED (clears lease, keeps gen 1)
        ToolIntent prepared = JdbcV1TestFixtures.intent(
                runKey,
                "batch-1",
                0,
                "tc-1",
                "refund_order",
                "exec-key-1",
                ToolIntentState.PREPARED,
                0,
                initialFence.generation(),
                null,
                BASE);
        SuspensionItem item = new SuspensionItem(
                "item-1",
                0,
                prepared.intentId(),
                new ApprovalRequest("tc-1", "refund_order", JsonObject.empty(), "refund approval"),
                Instant.now().plusSeconds(300),
                ItemState.PENDING,
                null,
                null,
                null,
                null);
        SuspensionBatch batch = new SuspensionBatch(
                "batch-1", runKey, 0L, SuspensionState.OPEN, List.of(item), BASE, null);
        CommitResult suspended = store.commit(new RunCommit.OpenSuspension(
                runKey,
                modelCommitted.run().revision(),
                modelCommitted.session().tipEntryId(),
                initialFence,
                EntryBatch.of(List.of()),
                List.of(prepared),
                batch,
                cp2,
                List.of(milestone("suspension.opened", assistantEntry.id()))));
        assertEquals(RunState.SUSPENDED, suspended.run().state());
        assertNull(suspended.run().fence());
        assertTrue(store.findOpen(runKey).isPresent());

        // Non-READY suspended run is not claimable or recoverable.
        assertTrue(store.claim(runKey, "owner-b", Instant.now(), Instant.now().plusSeconds(60)).isEmpty());

        // Submit approval with idempotency check (DB10).
        SuspensionSubmission submit = new SuspensionSubmission(
                "item-1", 0L, "op-approve-1", "alice", new ApprovalAnswer(true, "approved"));
        SuspensionSubmitResult resolved = store.submit(runKey, "batch-1", submit, Instant.now());
        assertTrue(resolved.becameReady());
        assertFalse(resolved.idempotentReplay());
        assertEquals(SuspensionState.READY, resolved.batch().state());
        assertTrue(store.submit(runKey, "batch-1", submit, Instant.now()).idempotentReplay());
        assertThrows(
                JaException.class,
                () -> store.submit(
                        runKey,
                        "batch-1",
                        new SuspensionSubmission(
                                "item-1", 0L, "op-approve-1", "bob", new ApprovalAnswer(false, "conflict")),
                        Instant.now()));

        // Claim resumed run -> generation MUST advance strictly from 1 to 2!
        ExecutionFence gen2 = store.claim(
                        runKey, "owner-b", Instant.now(), Instant.now().plusSeconds(60))
                .orElseThrow();
        assertEquals(2L, gen2.generation());
        // Old gen 1 owner must be rejected (DB09).
        assertThrows(
                SessionConflictException.class,
                () -> store.commit(new RunCommit.RecordToolIntentRunning(
                        runKey,
                        suspended.run().revision(),
                        suspended.session().tipEntryId(),
                        initialFence,
                        "batch-1",
                        0,
                        1,
                        List.of())));

        // 4. RecordToolIntentRunning
        CommitResult runningIntent = store.commit(new RunCommit.RecordToolIntentRunning(
                runKey,
                suspended.run().revision(),
                suspended.session().tipEntryId(),
                gen2,
                "batch-1",
                0,
                1,
                List.of(milestone("tool.started", assistantEntry.id()))));
        assertEquals(
                ToolIntentState.RUNNING,
                store.findIntents(runKey, "batch-1").getFirst().state());
        assertNotNull(runningIntent.checkpoint());
        assertEquals(runningIntent.run().revision(), runningIntent.checkpoint().revision());
        assertEquals(
                runningIntent.run().revision(),
                store.findCheckpoint(runKey).orElseThrow().revision());

        // 5. CommitToolIntentResult -> OUTCOME_UNKNOWN then ResolveUnknownOutcome
        CommitResult unknownIntent = store.commit(new RunCommit.CommitToolIntentResult(
                runKey,
                runningIntent.run().revision(),
                runningIntent.session().tipEntryId(),
                gen2,
                "batch-1",
                0,
                ToolIntentState.OUTCOME_UNKNOWN,
                null,
                List.of(milestone("tool.outcome_unknown", assistantEntry.id()))));
        assertNotNull(unknownIntent.checkpoint());
        assertEquals(unknownIntent.run().revision(), unknownIntent.checkpoint().revision());
        assertEquals(
                unknownIntent.run().revision(),
                store.findCheckpoint(runKey).orElseThrow().revision());
        RunCheckpoint cpUnknown = JdbcV1TestFixtures.checkpoint(
                runKey, 3L, ExecutionPhase.EXECUTE_TOOLS, 0, assistantEntry.id(), assistantEntry.id(), "batch-1");
        CommitResult unknownRun = store.commit(new RunCommit.AdvancePhase(
                runKey,
                unknownIntent.run().revision(),
                unknownIntent.session().tipEntryId(),
                gen2,
                ExecutionPhase.EXECUTE_TOOLS,
                RunState.OUTCOME_UNKNOWN,
                cpUnknown,
                List.of()));
        assertNull(unknownRun.run().fence());

        // Archive/delete MUST fail on OUTCOME_UNKNOWN run (DB15).
        assertThrows(SessionBusyException.class, () -> store.archive(sessionKey, Instant.now()));
        assertThrows(SessionBusyException.class, () -> store.purge(sessionKey));

        // 6. ResolveUnknownOutcome works without live lease after restart!
        var confirmedResult = JdbcV1TestFixtures.toolResult("refunded", false);
        ToolIntent confirmedIntent = new ToolIntent(
                runKey,
                "batch-1",
                0,
                "tc-1",
                "refund_order",
                JsonObject.builder().put("orderId", "ord-0").build(),
                "fp-refund_order",
                prepared.replayPolicy(),
                "exec-key-1",
                ToolIntentState.SUCCEEDED,
                1,
                2L,
                confirmedResult,
                "ops-admin",
                "verified in ledger",
                Instant.now());
        OutcomeResolutionRequest resolution = new OutcomeResolutionRequest(
                runKey,
                "batch-1",
                0,
                unknownRun.run().revision(),
                OutcomeDisposition.CONFIRM_SUCCEEDED,
                "ops-admin",
                "verified in ledger",
                "op-resolve-1",
                confirmedResult);
        ExecutionFence placeholderFence = new ExecutionFence("ops-admin", 0L, Instant.now());
        CommitResult afterResolve = store.commit(new RunCommit.ResolveUnknownOutcome(
                runKey,
                unknownRun.run().revision(),
                unknownRun.session().tipEntryId(),
                placeholderFence,
                resolution,
                confirmedIntent,
                RunState.RUNNING,
                ExecutionPhase.EXECUTE_TOOLS,
                cpUnknown,
                List.of(milestone("tool.outcome_resolved", assistantEntry.id()))));
        assertEquals(RunState.RUNNING, afterResolve.run().state());
        assertNull(afterResolve.run().fence());

        // Reclaim under gen 3 (gen 2 was preserved monotonically on OUTCOME_UNKNOWN -> RUNNING).
        ExecutionFence gen3 = store.claim(
                        runKey, "owner-c", Instant.now(), Instant.now().plusSeconds(60))
                .orElseThrow();
        assertEquals(3L, gen3.generation());

        // 7. CommitToolBatch: closes tool result + consumes READY suspension batch
        SessionEntry toolResultEntry = JdbcV1TestFixtures.toolResultEntry(
                sessionKey.sessionId(),
                "e-tr-1",
                afterResolve.session().tipEntryId(),
                3L,
                "tc-1",
                "refund_order",
                "refunded",
                false,
                BASE);
        RunCheckpoint cpFinalizeTurn = JdbcV1TestFixtures.checkpoint(
                runKey, 4L, ExecutionPhase.FINALIZE_TURN, 0, toolResultEntry.id(), null, null);
        CommitResult batchClosed = store.commit(new RunCommit.CommitToolBatch(
                runKey,
                afterResolve.run().revision(),
                afterResolve.session().tipEntryId(),
                gen3,
                EntryBatch.single(toolResultEntry),
                List.of(confirmedIntent),
                "batch-1",
                ExecutionPhase.FINALIZE_TURN,
                cpFinalizeTurn,
                RunAccounting.ZERO,
                List.of(milestone("tool.batch_closed", toolResultEntry.id()))));
        assertEquals(
                SuspensionState.CONSUMED,
                store.findBatch(runKey, "batch-1").orElseThrow().state());

        // 8. CommitCompaction
        SessionEntry compaction = SessionEntry.compaction(
                "e-comp-1",
                sessionKey.sessionId(),
                batchClosed.session().tipEntryId(),
                4L,
                new CompactionPayload("e-comp-1", "summary", 100L, 20L),
                BASE);
        RunCheckpoint cpCompact = JdbcV1TestFixtures.checkpoint(
                runKey, 5L, ExecutionPhase.FINALIZE_TURN, 0, compaction.id(), null, null);
        CommitResult compacted = store.commit(new RunCommit.CommitCompaction(
                runKey,
                batchClosed.run().revision(),
                batchClosed.session().tipEntryId(),
                gen3,
                EntryBatch.single(compaction),
                cpCompact,
                RunAccounting.ZERO,
                List.of(milestone("context.compaction_ended", compaction.id()))));
        assertEquals(compaction.id(), compacted.session().tipEntryId());

        // 9. FinishRun: releases session slot and clears checkpoint
        SessionEntry finalEntry = JdbcTestSupport.entry(
                sessionKey.sessionId(), "e-final-1", compacted.session().tipEntryId(), 5L, "done");
        StoredRun terminalRun = JdbcV1TestFixtures.run(
                runKey,
                RunState.COMPLETED,
                ExecutionPhase.FINALIZE_RUN,
                compacted.run().revision(),
                null,
                started.run().firstEntryId(),
                null,
                0,
                BASE);
        CommitResult finished = store.commit(new RunCommit.FinishRun(
                runKey,
                compacted.run().revision(),
                compacted.session().tipEntryId(),
                gen3,
                EntryBatch.single(finalEntry),
                terminalRun,
                null,
                null,
                JsonObject.builder().put("status", "ok").build(),
                List.of(milestone("run.completed", finalEntry.id()))));
        assertEquals(RunState.COMPLETED, finished.run().state());
        assertNull(finished.session().activeRunId());
        assertTrue(store.findCheckpoint(runKey).isEmpty());
        assertEquals(10L, store.highWatermark(runKey));
        List<JournalEvent> replayed = store.readAfter(runKey, 2L, 10);
        assertEquals(8, replayed.size());
        assertEquals(3L, replayed.getFirst().cursor());
        assertEquals(10L, replayed.getLast().cursor());

        // Re-opening session store reads active path starting right after compaction node.
        JdbcSessionStore reopened = new JdbcSessionStore(ds);
        SessionReadView active = reopened.readActive(sessionKey);
        assertNotNull(active.boundary());
        assertEquals("summary", active.boundary().summary());
        assertEquals(List.of("e-final-1"), active.activeEntries().stream().map(SessionEntry::id).toList());
        assertEquals(5, reopened.readTree(sessionKey).allEntries().size());
        assertEquals(2, JdbcTestSupport.count(ds, JdbcSessionSchema.OPERATION_TABLE));
    }

    /** Races eight virtual threads on expired-lease claim and verifies single winner (DB07, DB08). */
    @ParameterizedTest
    @ValueSource(strings = {"", ";MODE=PostgreSQL"})
    void concurrentClaimRaceAndHeartbeatFence(String mode) throws Exception {
        JdbcDataSource ds = JdbcTestSupport.dataSource(mode);
        JdbcSessionStore store = JdbcTestSupport.store(ds);
        SessionKey key = SessionKey.of("s-claim-race");
        store.create(key, "race", Map.of());
        Instant t0 = Instant.parse("2026-12-01T00:00:00Z");
        ExecutionFence initial = new ExecutionFence("owner-0", 1L, t0.plusSeconds(10));
        CommitResult started = store.start(JdbcV1TestFixtures.startCommand(
                key, 0L, null, "r-race", "op-race", "fp-race", initial, t0));
        RunKey runKey = started.run().key();

        // Active heartbeat prevents stealing before expiry (DB08).
        assertTrue(store.renew(runKey, initial, t0.plusSeconds(60)));
        assertTrue(store.claim(runKey, "thief", t0.plusSeconds(20), t0.plusSeconds(120)).isEmpty());

        // After renewed lease expires, 8 workers race and strictly 1 wins (DB07).
        int racers = 8;
        CountDownLatch ready = new CountDownLatch(racers);
        CountDownLatch go = new CountDownLatch(1);
        List<Optional<ExecutionFence>> results = new ArrayList<>();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Optional<ExecutionFence>>> futures = new ArrayList<>();
            for (int i = 0; i < racers; i++) {
                String owner = "worker-" + i;
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    go.await();
                    return store.claim(runKey, owner, t0.plusSeconds(61), t0.plusSeconds(180));
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            go.countDown();
            for (Future<Optional<ExecutionFence>> future : futures) {
                results.add(future.get(15, TimeUnit.SECONDS));
            }
        }
        List<ExecutionFence> winners = results.stream().flatMap(Optional::stream).toList();
        assertEquals(1, winners.size());
        assertEquals(2L, winners.getFirst().generation());
        assertFalse(store.renew(runKey, initial, t0.plusSeconds(300)));
    }

    /** Rejects conflicting operationKey reuse and isolates identical IDs across tenants (DB10, DB11). */
    @Test
    void operationKeyConflictAndMultiTenantIsolation() {
        JdbcDataSource ds = JdbcTestSupport.dataSource("");
        JdbcSessionStore store = JdbcTestSupport.store(ds);
        SessionKey tenantA = new SessionKey("tenant-a", "user-1", "shared-session");
        SessionKey tenantB = new SessionKey("tenant-b", "user-1", "shared-session");
        store.create(tenantA, "A", Map.of("tenant", "a"));
        store.create(tenantB, "B", Map.of("tenant", "b"));
        ExecutionFence fence = new ExecutionFence("owner", 1L, Instant.now().plusSeconds(60));

        StartRunCommand cmdA = JdbcV1TestFixtures.startCommand(
                tenantA, 0L, null, "shared-run", "op-shared", "fp-a", fence, BASE);
        StartRunCommand cmdB = JdbcV1TestFixtures.startCommand(
                tenantB, 0L, null, "shared-run", "op-shared", "fp-b", fence, BASE);

        CommitResult resA = store.start(cmdA);
        CommitResult resB = store.start(cmdB);
        assertFalse(resA.idempotentReplay());
        assertFalse(resB.idempotentReplay());
        assertTrue(store.start(cmdA).idempotentReplay());
        assertThrows(
                SessionConflictException.class,
                () -> store.start(JdbcV1TestFixtures.startCommand(
                        tenantA, 0L, null, "shared-run-2", "op-shared", "fp-different", fence, BASE)));

        assertEquals("a", store.find(tenantA).orElseThrow().metadata().get("tenant"));
        assertEquals("b", store.find(tenantB).orElseThrow().metadata().get("tenant"));
        assertEquals(1, store.listRuns(tenantA).size());
        assertEquals(1, store.listRuns(tenantB).size());
    }

    /** Isolates tool-intent execution keys per tenant/user/session while rejecting same-session duplicates. */
    @ParameterizedTest
    @ValueSource(strings = {"", ";MODE=PostgreSQL"})
    void toolIntentExecutionKeyIsTenantScopedAndRejectsSameSessionDuplicate(String mode) {
        JdbcDataSource ds = JdbcTestSupport.dataSource(mode);
        JdbcSessionStore store = JdbcTestSupport.store(ds);
        SessionKey tenantA = new SessionKey("tenant-a", "user-1", "shared-session");
        SessionKey tenantB = new SessionKey("tenant-b", "user-1", "shared-session");
        store.create(tenantA, "Tenant A", Map.of());
        store.create(tenantB, "Tenant B", Map.of());
        ExecutionFence fence = new ExecutionFence("owner-a", 1L, Instant.now().plusSeconds(60));
        String sharedExecKey = "exec-key-shared";

        CommitResult startedA = store.start(JdbcV1TestFixtures.startCommand(
                tenantA, 0L, null, "shared-run", "op-a", "fp-a", fence, BASE));
        CommitResult startedB = store.start(JdbcV1TestFixtures.startCommand(
                tenantB, 0L, null, "shared-run", "op-b", "fp-b", fence, BASE));

        openSuspensionWithIntent(store, startedA, fence, "batch-1", 0, "tc-1", sharedExecKey);
        openSuspensionWithIntent(store, startedB, fence, "batch-1", 0, "tc-1", sharedExecKey);

        assertEquals(
                sharedExecKey,
                store.findIntents(startedA.run().key(), "batch-1").getFirst().executionKey());
        assertEquals(
                sharedExecKey,
                store.findIntents(startedB.run().key(), "batch-1").getFirst().executionKey());

        // Duplicate execution_key inside the same tenant/user/session partition must fail.
        SessionKey sameSession = tenantA;
        RunKey runA = startedA.run().key();
        store.submit(
                runA,
                "batch-1",
                new SuspensionSubmission(
                        "item-batch-1-0", 0L, "op-app-a", "alice", new ApprovalAnswer(true, "ok")),
                Instant.now());
        ExecutionFence gen2 = store.claim(
                        runA, "owner-a", Instant.now(), Instant.now().plusSeconds(60))
                .orElseThrow();
        StoredRun claimedA = store.findRun(runA).orElseThrow();
        SessionSnapshot sessionAfterClaim = store.find(sameSession).orElseThrow();
        StoredRun doneA = JdbcV1TestFixtures.run(
                runA,
                RunState.COMPLETED,
                ExecutionPhase.FINALIZE_RUN,
                claimedA.revision(),
                null,
                claimedA.firstEntryId(),
                null,
                0,
                BASE);
        store.commit(new RunCommit.FinishRun(
                runA,
                claimedA.revision(),
                sessionAfterClaim.tipEntryId(),
                gen2,
                EntryBatch.of(List.of()),
                doneA,
                null,
                null,
                null,
                List.of()));

        RunKey runA2 = new RunKey(sameSession, "run-a2");
        SessionSnapshot sessionAfterFinish = store.find(sameSession).orElseThrow();
        CommitResult startedA2 = store.start(JdbcV1TestFixtures.startCommand(
                sameSession,
                sessionAfterFinish.version(),
                sessionAfterFinish.tipEntryId(),
                runA2.runId(),
                "op-a2",
                "fp-a2",
                gen2,
                BASE));
        assertThrows(
                JaException.class,
                () -> openSuspensionWithIntent(
                        store, startedA2, gen2, "batch-2", 0, "tc-2", sharedExecKey));
    }

    /** Verifies ResolveUnknownOutcome idempotent replay after termination and FAILED error fields. */
    @ParameterizedTest
    @ValueSource(strings = {"", ";MODE=PostgreSQL"})
    void resolveUnknownOutcomeSupportsTerminalReplayAndErrorFields(String mode) {
        JdbcDataSource ds = JdbcTestSupport.dataSource(mode);
        JdbcSessionStore store = JdbcTestSupport.store(ds);
        SessionKey sessionKey = new SessionKey("t-res", "u-res", "s-res");
        store.create(sessionKey, "Resolution", Map.of());
        RunKey runKey = new RunKey(sessionKey, "r-res");
        ExecutionFence fence = new ExecutionFence("owner-1", 1L, Instant.now().plusSeconds(60));

        CommitResult started = store.start(JdbcV1TestFixtures.startCommand(
                sessionKey, 0L, null, runKey.runId(), "op-start", "fp-start", fence, BASE));
        openSuspensionWithIntent(store, started, fence, "batch-1", 0, "tc-1", "exec-term-1");

        // Resolve suspension so we can claim and transition the intent to OUTCOME_UNKNOWN.
        store.submit(
                runKey,
                "batch-1",
                new SuspensionSubmission(
                        "item-batch-1-0", 0L, "op-app", "alice", new ApprovalAnswer(true, "ok")),
                Instant.now());
        ExecutionFence gen2 = store.claim(
                        runKey, "owner-2", Instant.now(), Instant.now().plusSeconds(60))
                .orElseThrow();
        StoredRun claimed = store.findRun(runKey).orElseThrow();
        SessionSnapshot afterClaimSession = store.find(sessionKey).orElseThrow();

        CommitResult runningIntent = store.commit(new RunCommit.RecordToolIntentRunning(
                runKey,
                claimed.revision(),
                afterClaimSession.tipEntryId(),
                gen2,
                "batch-1",
                0,
                1,
                List.of()));
        assertEquals(runningIntent.run().revision(), runningIntent.checkpoint().revision());

        CommitResult unknownIntent = store.commit(new RunCommit.CommitToolIntentResult(
                runKey,
                runningIntent.run().revision(),
                runningIntent.session().tipEntryId(),
                gen2,
                "batch-1",
                0,
                ToolIntentState.OUTCOME_UNKNOWN,
                null,
                List.of()));
        assertEquals(unknownIntent.run().revision(), unknownIntent.checkpoint().revision());

        RunCheckpoint cpUnknown = JdbcV1TestFixtures.checkpoint(
                runKey,
                unknownIntent.run().revision() + 1L,
                ExecutionPhase.EXECUTE_TOOLS,
                0,
                unknownIntent.session().tipEntryId(),
                unknownIntent.session().tipEntryId(),
                "batch-1");
        CommitResult unknownRun = store.commit(new RunCommit.AdvancePhase(
                runKey,
                unknownIntent.run().revision(),
                unknownIntent.session().tipEntryId(),
                gen2,
                ExecutionPhase.EXECUTE_TOOLS,
                RunState.OUTCOME_UNKNOWN,
                cpUnknown,
                List.of()));
        assertNull(unknownRun.run().fence());

        String reason = "external ledger unavailable; aborted run";
        OutcomeResolutionRequest terminateReq = new OutcomeResolutionRequest(
                runKey,
                "batch-1",
                0,
                unknownRun.run().revision(),
                OutcomeDisposition.TERMINATE_RUN,
                "ops-admin",
                reason,
                "op-term-1",
                null);
        ToolIntent failedIntent = new ToolIntent(
                runKey,
                "batch-1",
                0,
                "tc-1",
                "refund_order",
                JsonObject.builder().put("orderId", "ord-0").build(),
                "fp-refund_order",
                store.findIntents(runKey, "batch-1").getFirst().replayPolicy(),
                "exec-term-1",
                ToolIntentState.FAILED,
                1,
                gen2.generation(),
                JdbcV1TestFixtures.toolResult(reason, true),
                "ops-admin",
                reason,
                Instant.now());
        ExecutionFence placeholderFence = new ExecutionFence("ops-admin", 0L, Instant.now());
        RunCheckpoint cpFinalize = JdbcV1TestFixtures.checkpoint(
                runKey,
                unknownRun.run().revision() + 1L,
                ExecutionPhase.FINALIZE_RUN,
                0,
                unknownRun.session().tipEntryId(),
                unknownRun.session().tipEntryId(),
                "batch-1");
        RunCommit.ResolveUnknownOutcome terminateCommit = new RunCommit.ResolveUnknownOutcome(
                runKey,
                unknownRun.run().revision(),
                unknownRun.session().tipEntryId(),
                placeholderFence,
                terminateReq,
                failedIntent,
                RunState.FAILED,
                ExecutionPhase.FINALIZE_RUN,
                cpFinalize,
                List.of(milestone("tool.outcome_resolved", unknownRun.session().tipEntryId())));

        CommitResult terminated = store.commit(terminateCommit);
        assertFalse(terminated.idempotentReplay());
        assertEquals(RunState.FAILED, terminated.run().state());
        assertEquals(JaErrorCode.RUN_OUTCOME_UNKNOWN.code(), terminated.run().errorCode());
        assertEquals(reason, terminated.run().errorMessage());
        assertNull(terminated.checkpoint());
        assertNull(terminated.run().fence());
        assertNull(terminated.session().activeRunId());

        StoredRun reloaded = store.findRun(runKey).orElseThrow();
        assertEquals(JaErrorCode.RUN_OUTCOME_UNKNOWN.code(), reloaded.errorCode());
        assertEquals(reason, reloaded.errorMessage());

        // Retrying the identical resolution succeeds as an idempotent replay even on a terminal run.
        CommitResult replay = store.commit(terminateCommit);
        assertTrue(replay.idempotentReplay());
        assertEquals(RunState.FAILED, replay.run().state());
        assertEquals(JaErrorCode.RUN_OUTCOME_UNKNOWN.code(), replay.run().errorCode());
        assertEquals(reason, replay.run().errorMessage());
        assertNull(replay.checkpoint());

        // Reusing the same operationKey with a different disposition/actor must still conflict.
        OutcomeResolutionRequest conflictingReq = new OutcomeResolutionRequest(
                runKey,
                "batch-1",
                0,
                unknownRun.run().revision(),
                OutcomeDisposition.AUTHORIZE_RETRY,
                "other-admin",
                "conflicting retry",
                "op-term-1",
                null);
        assertThrows(
                SessionConflictException.class,
                () -> store.commit(new RunCommit.ResolveUnknownOutcome(
                        runKey,
                        unknownRun.run().revision(),
                        unknownRun.session().tipEntryId(),
                        placeholderFence,
                        conflictingReq,
                        failedIntent,
                        RunState.RUNNING,
                        ExecutionPhase.EXECUTE_TOOLS,
                        cpFinalize,
                        List.of())));
    }

    /** Verifies readActive compaction-window slicing, branch switching, and seeded sessions (DB12). */
    @Test
    void readActiveSupportsBranchAndSeededSessionsAndAttachmentRoundTrip() {
        JdbcDataSource ds = JdbcTestSupport.dataSource("");
        JdbcSessionStore store = JdbcTestSupport.store(ds);
        SessionKey parentKey = SessionKey.of("s-attach");
        byte[] bytes = JdbcV1TestFixtures.bytes(65_537, 7);
        StoredAttachment attachment = JdbcV1TestFixtures.imageAttachment("att-1", bytes);
        ImageContent image = new ImageContent(Base64.getEncoder().encodeToString(bytes), "image/png");
        UserMessage msg = new UserMessage(List.of(TextContent.of("see image"), image), BASE);
        JsonObject payload = MessageCodec.toJson(msg, ignored -> attachment.reference());
        SessionEntry imgEntry = new SessionEntry(
                "e-img-1", parentKey.sessionId(), null, 1L, EntryType.MESSAGE, payload, BASE);
        RunKey runKey = new RunKey(parentKey, "r-img");
        ExecutionFence fence = new ExecutionFence("owner", 1L, Instant.now().plusSeconds(60));
        store.create(parentKey, "images", Map.of());
        CommitResult started = store.start(new StartRunCommand(
                parentKey,
                0L,
                null,
                new EntryBatch(List.of(imgEntry), List.of(attachment)),
                JdbcV1TestFixtures.run(
                        runKey, RunState.ACCEPTED, ExecutionPhase.PREPARE_TURN, 0L, fence,
                        imgEntry.id(), null, 0, BASE),
                JdbcV1TestFixtures.checkpoint(
                        runKey, 0L, ExecutionPhase.PREPARE_TURN, 0, imgEntry.id(), null, null),
                "op-img",
                "fp-img",
                fence,
                List.of()));

        StoredAttachment loaded = store.findAttachment(parentKey, "att-1").orElseThrow();
        assertArrayEquals(bytes, loaded.content());

        // Kept-window compaction retains entries starting at firstKeptEntryId.
        SessionEntry e2 = JdbcTestSupport.entry(parentKey.sessionId(), "e-2", imgEntry.id(), 2L);
        SessionEntry e3 = JdbcTestSupport.entry(parentKey.sessionId(), "e-3", e2.id(), 3L);
        SessionEntry comp = SessionEntry.compaction(
                "e-comp", parentKey.sessionId(), e3.id(), 4L,
                new CompactionPayload("e-2", "older summarized", 50L, 15L), BASE);
        SessionEntry e5 = JdbcTestSupport.entry(parentKey.sessionId(), "e-5", comp.id(), 5L);
        RunCheckpoint cp = JdbcV1TestFixtures.checkpoint(
                runKey, 1L, ExecutionPhase.FINALIZE_TURN, 0, e5.id(), null, null);
        store.commit(new RunCommit.CommitCompaction(
                runKey,
                started.run().revision(),
                started.session().tipEntryId(),
                fence,
                EntryBatch.of(List.of(e2, e3, comp, e5)),
                cp,
                RunAccounting.ZERO,
                List.of()));
        SessionReadView view = store.readActive(parentKey);
        assertEquals("older summarized", view.boundary().summary());
        assertEquals(List.of("e-2", "e-3", "e-5"), view.activeEntries().stream().map(SessionEntry::id).toList());

        // Seeded child session copies messages and attachments cleanly.
        SessionKey seededKey = SessionKey.of("s-seeded");
        InitialContextSeed seed = new InitialContextSeed(
                parentKey, "r-img", 5L, e5.id(),
                List.of(UserMessage.text("inherited")),
                "bg", 1, BASE);
        SessionSnapshot seeded = store.createSeededSession(seededKey, "seeded", Map.of(), seed, List.of());
        assertEquals(2L, seeded.version());
        assertEquals(2, store.readTree(seededKey).allEntries().size());
    }

    /** Enforces maxConcurrentChildren atomically under the parent session lock. */
    @Test
    void admitChildRunEnforcesParentCapacityLimit() {
        JdbcDataSource ds = JdbcTestSupport.dataSource("");
        JdbcSessionStore store = JdbcTestSupport.store(ds);
        SessionKey parentKey = new SessionKey("t-sub", "u-sub", "parent-s");
        store.create(parentKey, "parent", Map.of());
        ExecutionFence fence = new ExecutionFence("owner", 1L, Instant.now().plusSeconds(60));
        CommitResult parentStarted = store.start(JdbcV1TestFixtures.startCommand(
                parentKey, 0L, null, "parent-r", "op-parent", "fp-parent", fence, BASE));
        RunKey parentRun = parentStarted.run().key();

        ChildRunAdmission child1 = prepareChild(parentRun, 1, "child-s-1", "child-r-1", "op-c1", fence);
        ChildRunAdmission child2 = prepareChild(parentRun, 1, "child-s-2", "child-r-2", "op-c2", fence);

        assertTrue(store.admitChildRun(child1).isPresent());
        assertTrue(store.admitChildRun(child1).orElseThrow().idempotentReplay());
        assertTrue(store.admitChildRun(child2).isEmpty());
        assertEquals(1, store.findChildren(parentRun).size());
    }

    /** Verifies keyset pagination for findRecoverable and findDue (DB13). */
    @Test
    void findRecoverableAndFindDueSupportKeysetPagination() {
        JdbcDataSource ds = JdbcTestSupport.dataSource("");
        JdbcSessionStore store = JdbcTestSupport.store(ds);
        Instant t0 = Instant.parse("2026-12-01T00:00:00Z");
        ExecutionFence expired = new ExecutionFence("old", 1L, t0.minusSeconds(10));

        for (String id : List.of("r-a", "r-b", "r-c")) {
            SessionKey s = SessionKey.of("s-" + id);
            store.create(s, id, Map.of());
            store.start(JdbcV1TestFixtures.startCommand(
                    s, 0L, null, id, "op-" + id, "fp-" + id, expired, t0));
        }
        List<StoredRun> page1 = store.findRecoverable(t0, 2, null);
        assertEquals(List.of("r-a", "r-b"), page1.stream().map(StoredRun::runId).toList());
        List<StoredRun> page2 = store.findRecoverable(t0, 2, "r-b");
        assertEquals(List.of("r-c"), page2.stream().map(StoredRun::runId).toList());

        // Add overdue suspension items across two runs and paginate via afterItemId.
        suspendWithDueItem(store, "s-due-1", "r-due-1", "item-a", t0.minusSeconds(5), expired, t0);
        suspendWithDueItem(store, "s-due-2", "r-due-2", "item-b", t0.minusSeconds(1), expired, t0);
        suspendWithDueItem(store, "s-due-3", "r-due-3", "item-c", t0.plusSeconds(60), expired, t0);
        List<DueSuspension> due1 = store.findDue(t0, 1, null);
        assertEquals(List.of("item-a"), due1.stream().map(DueSuspension::itemId).toList());
        List<DueSuspension> due2 = store.findDue(t0, 5, "item-a");
        assertEquals(List.of("item-b"), due2.stream().map(DueSuspension::itemId).toList());
    }

    /** Rejects streaming token deltas in ja_run_event and enforces milestone-only journal (DB14). */
    @Test
    void journalRejectsTokenDeltasAndMaintenanceListsAllSessions() throws SQLException {
        JdbcDataSource ds = JdbcTestSupport.dataSource("");
        JdbcSessionStore store = JdbcTestSupport.store(ds);
        SessionKey s1 = new SessionKey("t1", "u1", "s-1");
        SessionKey s2 = new SessionKey("t1", "u1", "s-2");
        SessionKey s3 = new SessionKey("t2", "u2", "s-3");
        store.create(s1, "idle", Map.of());
        store.create(s2, "active", Map.of());
        store.create(s3, "other-tenant", Map.of());
        JdbcTestSupport.setUpdatedAt(ds, s1, 100L);
        JdbcTestSupport.setUpdatedAt(ds, s2, 200L);
        JdbcTestSupport.setUpdatedAt(ds, s3, 300L);

        ExecutionFence fence = new ExecutionFence("owner", 1L, Instant.now().plusSeconds(60));
        StartRunCommand badDelta = new StartRunCommand(
                s1,
                0L,
                null,
                EntryBatch.single(JdbcTestSupport.entry(s1.sessionId(), "e-bad", null, 1L)),
                JdbcV1TestFixtures.run(
                        new RunKey(s1, "r-bad"), RunState.ACCEPTED, ExecutionPhase.PREPARE_TURN, 0L,
                        fence, "e-bad", null, 0, BASE),
                JdbcV1TestFixtures.checkpoint(
                        new RunKey(s1, "r-bad"), 0L, ExecutionPhase.PREPARE_TURN, 0, "e-bad", null, null),
                "op-bad",
                "fp-bad",
                fence,
                List.of(new JournalEventDraft("assistant.token_delta", null, JsonObject.empty())));
        assertThrows(JaException.class, () -> store.start(badDelta));

        store.start(JdbcV1TestFixtures.startCommand(
                s2, 0L, null, "r-active", "op-active", "fp-active", fence, BASE));

        // Maintenance lists ALL sessions (idle, active, other tenant), never filtered to waiting (DB15).
        assertEquals(2, store.listSessions("t1", "u1", 10, 0).size());
        assertEquals(3, store.listAllSessions(10, 0).size());
        assertThrows(SessionBusyException.class, () -> store.archive(s2, Instant.now()));
        assertThrows(SessionBusyException.class, () -> store.purge(s2));

        SessionSnapshot archived = store.archive(s1, Instant.now());
        assertNotNull(archived.archivedAt());
        store.purge(s1);
        assertTrue(store.find(s1).isEmpty());
    }

    private static ChildRunAdmission prepareChild(
            RunKey parentRun,
            int maxConcurrent,
            String childSessionId,
            String childRunId,
            String opKey,
            ExecutionFence fence) {
        SessionKey childKey = new SessionKey(parentRun.tenantId(), parentRun.userId(), childSessionId);
        RunKey childRunKey = new RunKey(childKey, childRunId);
        InitialContextSeed seed = new InitialContextSeed(
                parentRun.sessionKey(), parentRun.runId(), 1L, "entry-parent-r-init",
                List.of(UserMessage.text("ctx")), null, 1, BASE);
        StoredRun initialRun = JdbcV1TestFixtures.run(
                childRunKey, RunState.ACCEPTED, ExecutionPhase.PREPARE_TURN, 0L, fence, null,
                parentRun, 1, BASE);
        return ChildRunAdmission.prepare(
                parentRun,
                maxConcurrent,
                childKey,
                childSessionId,
                Map.of(),
                seed,
                List.of(),
                List.of(UserMessage.text("task")),
                initialRun,
                tip -> JdbcV1TestFixtures.checkpoint(
                        childRunKey, 0L, ExecutionPhase.PREPARE_TURN, 0, tip, null, null),
                opKey,
                "fp-" + opKey,
                fence,
                List.of(milestone("subrun.admitted", null)),
                BASE,
                ChildRunAdmission::decodeBase64);
    }

    private static void suspendWithDueItem(
            JdbcSessionStore store,
            String sessionId,
            String runId,
            String itemId,
            Instant expiresAt,
            ExecutionFence fence,
            Instant t0) {
        SessionKey s = SessionKey.of(sessionId);
        store.create(s, sessionId, Map.of());
        CommitResult started = store.start(JdbcV1TestFixtures.startCommand(
                s, 0L, null, runId, "op-" + runId, "fp-" + runId, fence, t0));
        RunKey runKey = started.run().key();
        RunCheckpoint cpRunning = JdbcV1TestFixtures.checkpoint(
                runKey, 1L, ExecutionPhase.CALL_MODEL, 0, started.session().tipEntryId(), null, null);
        CommitResult running = store.commit(new RunCommit.AdvancePhase(
                runKey, 0L, started.session().tipEntryId(), fence,
                ExecutionPhase.CALL_MODEL, RunState.RUNNING, cpRunning, List.of()));
        RunCheckpoint cp = JdbcV1TestFixtures.checkpoint(
                runKey, 2L, ExecutionPhase.PREPARE_TOOLS, 0, running.session().tipEntryId(), null, "b-" + runId);
        SuspensionItem item = new SuspensionItem(
                itemId, 0, null,
                new InputRequest("Need info", null, JsonObject.empty()),
                expiresAt, ItemState.PENDING, null, null, null, null);
        SuspensionBatch batch = new SuspensionBatch(
                "b-" + runId, runKey, 0L, SuspensionState.OPEN, List.of(item), t0, null);
        store.commit(new RunCommit.OpenSuspension(
                runKey, running.run().revision(), running.session().tipEntryId(), fence,
                EntryBatch.of(List.of()), List.of(), batch, cp, List.of()));
    }

    private static void openSuspensionWithIntent(
            JdbcSessionStore store,
            CommitResult started,
            ExecutionFence fence,
            String batchId,
            int callIndex,
            String toolCallId,
            String executionKey) {
        RunKey runKey = started.run().key();
        RunCheckpoint cpModel = JdbcV1TestFixtures.checkpoint(
                runKey,
                started.run().revision() + 1L,
                ExecutionPhase.CALL_MODEL,
                0,
                started.session().tipEntryId(),
                null,
                null);
        CommitResult running = store.commit(new RunCommit.AdvancePhase(
                runKey,
                started.run().revision(),
                started.session().tipEntryId(),
                fence,
                ExecutionPhase.CALL_MODEL,
                RunState.RUNNING,
                cpModel,
                List.of()));
        RunCheckpoint cpPrepare = JdbcV1TestFixtures.checkpoint(
                runKey,
                running.run().revision() + 1L,
                ExecutionPhase.PREPARE_TOOLS,
                0,
                running.session().tipEntryId(),
                running.session().tipEntryId(),
                batchId);
        ToolIntent prepared = JdbcV1TestFixtures.intent(
                runKey,
                batchId,
                callIndex,
                toolCallId,
                "refund_order",
                executionKey,
                ToolIntentState.PREPARED,
                0,
                fence.generation(),
                null,
                BASE);
        SuspensionItem item = new SuspensionItem(
                "item-" + batchId + "-" + callIndex,
                callIndex,
                prepared.intentId(),
                new ApprovalRequest(toolCallId, "refund_order", JsonObject.empty(), "approve"),
                Instant.now().plusSeconds(300),
                ItemState.PENDING,
                null,
                null,
                null,
                null);
        SuspensionBatch batch = new SuspensionBatch(
                batchId, runKey, 0L, SuspensionState.OPEN, List.of(item), BASE, null);
        store.commit(new RunCommit.OpenSuspension(
                runKey,
                running.run().revision(),
                running.session().tipEntryId(),
                fence,
                EntryBatch.of(List.of()),
                List.of(prepared),
                batch,
                cpPrepare,
                List.of()));
    }

    private static JournalEventDraft milestone(String type, String entryId) {
        return new JournalEventDraft(type, entryId, JsonObject.builder().put("event", type).build());
    }
}
