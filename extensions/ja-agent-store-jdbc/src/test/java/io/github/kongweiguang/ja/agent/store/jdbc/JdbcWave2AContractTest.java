/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.execution.ExecutionPhase;
import io.github.kongweiguang.ja.agent.execution.RunCheckpoint;
import io.github.kongweiguang.ja.agent.execution.intent.OutcomeDisposition;
import io.github.kongweiguang.ja.agent.execution.intent.OutcomeResolutionRequest;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntent;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntentState;
import io.github.kongweiguang.ja.agent.governance.RunAccounting;
import io.github.kongweiguang.ja.agent.run.ExecutionFence;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.session.EntryBatch;
import io.github.kongweiguang.ja.agent.session.SessionEntry;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.store.CancelRequest;
import io.github.kongweiguang.ja.agent.store.CancelResult;
import io.github.kongweiguang.ja.agent.store.CancellationIntent;
import io.github.kongweiguang.ja.agent.store.DueSuspensionCursor;
import io.github.kongweiguang.ja.agent.store.JournalEvent;
import io.github.kongweiguang.ja.agent.store.JournalEventDraft;
import io.github.kongweiguang.ja.agent.store.LeaseStatus;
import io.github.kongweiguang.ja.agent.store.RecoveryCursor;
import io.github.kongweiguang.ja.agent.store.RenewResult;
import io.github.kongweiguang.ja.agent.store.RetentionBatchResult;
import io.github.kongweiguang.ja.agent.store.RunStatus;
import io.github.kongweiguang.ja.agent.store.StoredRun;
import io.github.kongweiguang.ja.agent.store.command.ChildRunAdmission;
import io.github.kongweiguang.ja.agent.store.command.CommitResult;
import io.github.kongweiguang.ja.agent.store.command.RunCommit;
import io.github.kongweiguang.ja.agent.store.command.StartRunCommand;
import io.github.kongweiguang.ja.agent.subrun.InitialContextSeed;
import io.github.kongweiguang.ja.agent.suspension.ApprovalRequest;
import io.github.kongweiguang.ja.agent.suspension.DueSuspension;
import io.github.kongweiguang.ja.agent.suspension.InputRequest;
import io.github.kongweiguang.ja.agent.suspension.ItemState;
import io.github.kongweiguang.ja.agent.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.agent.suspension.SuspensionItem;
import io.github.kongweiguang.ja.agent.suspension.SuspensionState;
import io.github.kongweiguang.ja.agent.tool.ReplayPolicy;
import io.github.kongweiguang.ja.agent.tool.ToolOrigin;
import io.github.kongweiguang.ja.agent.tool.ToolResult;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JacksonJsonCodec;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.model.UserMessage;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

/**
 * Verifies Wave 2A JDBC persistence contracts in default H2 mode and {@link JdbcCodec} round-trips
 * complementing the PostgreSQL-mode {@code StoreContract} executed by
 * {@link JdbcAgentStoreContractTest}.
 *
 * @author kongweiguang
 */
class JdbcWave2AContractTest {
    private static final Instant T0 = Instant.parse("2026-12-01T12:00:00Z");

    /** Verifies monotonic cancel intent, zero revision/fence mutation, renew, and tool guards. */
    @Test
    void requestCancelIsMonotonicExtendsLeaseAndGuardsToolTransitions() {
        JdbcDataSource ds = JdbcTestSupport.dataSource("");
        JdbcAgentSchema.install(ds);
        JdbcAgentStore store = new JdbcAgentStore(
                ds, new JacksonJsonCodec(), Clock.fixed(T0, ZoneOffset.UTC));
        SessionKey sessionKey = new SessionKey("tenant-cancel", "user-1", "s-cancel");
        store.create(sessionKey, "cancel", Map.of());
        RunKey runKey = new RunKey(sessionKey, "r-cancel");
        ExecutionFence fence = new ExecutionFence("owner-a", 1L, T0.plusSeconds(60));

        CommitResult started = store.start(JdbcV1TestFixtures.startCommand(
                sessionKey, 0L, null, runKey.runId(), "op-start", "fp-start", fence, T0));
        RunCheckpoint cpModel = JdbcV1TestFixtures.checkpoint(
                runKey, 1L, ExecutionPhase.CALL_MODEL, 0, started.session().tipEntryId(), null, null);
        CommitResult running = store.commit(new RunCommit.AdvancePhase(
                runKey, 0L, started.session().tipEntryId(), fence,
                ExecutionPhase.CALL_MODEL, RunState.RUNNING, cpModel, List.of()));

        ToolOrigin mcpOrigin = ToolOrigin.mcp("billing-srv", "refund_charge");
        ToolOrigin extOrigin = ToolOrigin.extension("audit-ext");
        ToolIntent inFlight = new ToolIntent(
                runKey, "b-1", 0, "tc-0", "refund_charge",
                JsonObject.builder().put("id", "c-0").build(), "fp-0", ReplayPolicy.NEVER,
                "ek-0", ToolIntentState.PREPARED, 0, fence.generation(), null, null, null, T0,
                mcpOrigin);
        ToolIntent notStarted = new ToolIntent(
                runKey, "b-1", 1, "tc-1", "audit_note",
                JsonObject.builder().put("id", "c-1").build(), "fp-1", ReplayPolicy.SAFE,
                "ek-1", ToolIntentState.PREPARED, 0, fence.generation(), null, null, null, T0,
                extOrigin);
        RunCheckpoint cpPrep = JdbcV1TestFixtures.checkpoint(
                runKey, 2L, ExecutionPhase.PREPARE_TOOLS, 0, running.session().tipEntryId(), null, "b-1");
        CommitResult prepared = store.commit(new RunCommit.PrepareToolBatch(
                runKey, running.run().revision(), running.session().tipEntryId(), fence,
                EntryBatch.of(List.of()), List.of(inFlight, notStarted), null,
                RunState.RUNNING, ExecutionPhase.PREPARE_TOOLS, cpPrep, List.of()));

        // Start intent 0 before cancellation so it is already RUNNING when cancel arrives.
        CommitResult intent0Running = store.commit(new RunCommit.RecordToolIntentRunning(
                runKey, prepared.run().revision(), prepared.session().tipEntryId(), fence,
                "b-1", 0, 1, List.of()));
        long revisionBeforeCancel = intent0Running.run().revision();

        // First requestCancel records durable intent without mutating owner, generation, or revision.
        CancelResult first = store.requestCancel(
                new CancelRequest(runKey, "op-c1", "alice", "user pressed stop"));
        assertEquals(RunState.RUNNING, first.state());
        assertTrue(first.newlyRequested());
        assertFalse(first.terminal());

        StoredRun afterCancel = store.findRun(runKey).orElseThrow();
        assertEquals(revisionBeforeCancel, afterCancel.revision());
        assertEquals(fence.ownerId(), afterCancel.fence().ownerId());
        assertEquals(fence.generation(), afterCancel.fence().generation());
        assertEquals(fence.leaseUntil(), afterCancel.fence().leaseUntil());
        assertNotNull(afterCancel.cancellation());
        assertEquals("op-c1", afterCancel.cancellation().operationKey());
        assertEquals("alice", afterCancel.cancellation().actor());
        assertEquals("user pressed stop", afterCancel.cancellation().reason());

        // Second requestCancel is monotonic and must not overwrite the original intent.
        CancelResult second = store.requestCancel(
                new CancelRequest(runKey, "op-c2", "bob", "duplicate cancel"));
        assertEquals(RunState.RUNNING, second.state());
        assertFalse(second.newlyRequested());
        assertFalse(second.terminal());
        assertEquals("op-c1", store.findRun(runKey).orElseThrow().cancellation().operationKey());

        // Renew MUST still extend lease_until_ms and report CANCEL_REQUESTED.
        Instant extendedLease = T0.plusSeconds(180);
        RenewResult renewed = store.renew(runKey, fence, extendedLease);
        assertTrue(renewed.isOwned());
        assertTrue(renewed.isCancelRequested());
        assertEquals(LeaseStatus.CANCEL_REQUESTED, renewed.status());
        assertEquals(extendedLease, renewed.fence().leaseUntil());
        assertEquals(extendedLease, store.findRun(runKey).orElseThrow().fence().leaseUntil());
        assertEquals("op-c1", renewed.cancellation().operationKey());

        // Starting PREPARED intent 1 MUST be blocked after cancellation is requested.
        JaException blocked = assertThrows(
                JaException.class,
                () -> store.commit(new RunCommit.RecordToolIntentRunning(
                        runKey, revisionBeforeCancel, intent0Running.session().tipEntryId(),
                        renewed.fence(), "b-1", 1, 1, List.of())));
        assertEquals(JaErrorCode.CANCELLED, blocked.errorCode());
        assertEquals(
                ToolIntentState.PREPARED,
                store.findIntents(runKey, "b-1").get(1).state());

        // Already-RUNNING non-SAFE intent 0 MUST be allowed to persist its confirmed result.
        ToolResult confirmed = JdbcV1TestFixtures.toolResult("refund confirmed", false);
        CommitResult resultCommitted = store.commit(new RunCommit.CommitToolIntentResult(
                runKey, revisionBeforeCancel, intent0Running.session().tipEntryId(),
                renewed.fence(), "b-1", 0, ToolIntentState.SUCCEEDED, confirmed, List.of()));
        assertTrue(resultCommitted.run().isCancelRequested());
        assertEquals("op-c1", resultCommitted.run().cancellation().operationKey());
        List<ToolIntent> persisted = store.findIntents(runKey, "b-1");
        assertEquals(ToolIntentState.SUCCEEDED, persisted.get(0).state());
        assertEquals(mcpOrigin, persisted.get(0).origin());
        assertEquals(extOrigin, persisted.get(1).origin());

        // Terminal run preserves original CancellationIntent and reports terminal=true idempotently.
        RunCheckpoint cpCancelReq = JdbcV1TestFixtures.checkpoint(
                runKey, resultCommitted.run().revision() + 1L,
                resultCommitted.run().phase(), 0, resultCommitted.session().tipEntryId(), null, null);
        CommitResult cancelRequested = store.commit(new RunCommit.AdvancePhase(
                runKey, resultCommitted.run().revision(), resultCommitted.session().tipEntryId(),
                renewed.fence(), resultCommitted.run().phase(), RunState.CANCEL_REQUESTED,
                cpCancelReq, List.of()));
        StoredRun finishReq = JdbcV1TestFixtures.run(
                runKey, RunState.CANCELLED, ExecutionPhase.FINALIZE_RUN,
                cancelRequested.run().revision(), null, started.run().firstEntryId(), null, 0, T0);
        CommitResult finished = store.commit(new RunCommit.FinishRun(
                runKey, cancelRequested.run().revision(), cancelRequested.session().tipEntryId(),
                renewed.fence(), EntryBatch.of(List.of()), finishReq, null, null, null, List.of()));
        assertEquals(RunState.CANCELLED, finished.run().state());
        assertEquals("op-c1", finished.run().cancellation().operationKey());

        CancelResult onTerminal = store.requestCancel(
                new CancelRequest(runKey, "op-c3", "carol", "too late"));
        assertEquals(RunState.CANCELLED, onTerminal.state());
        assertFalse(onTerminal.newlyRequested());
        assertTrue(onTerminal.terminal());
    }

    /** Verifies ACCEPTED/SUSPENDED direct cancel convergence and OUTCOME_UNKNOWN cancel blocking. */
    @Test
    void requestCancelHandlesAcceptedSuspendedAndOutcomeUnknownStates() {
        JdbcDataSource ds = JdbcTestSupport.dataSource("");
        JdbcAgentSchema.install(ds);
        JdbcAgentStore store = new JdbcAgentStore(
                ds, new JacksonJsonCodec(), Clock.fixed(T0, ZoneOffset.UTC));

        // 1. Unleased ACCEPTED converges directly to CANCELLED and releases active slot.
        SessionKey accSession = new SessionKey("t1", "u1", "s-acc");
        store.create(accSession, "acc", Map.of());
        ExecutionFence expired = new ExecutionFence("owner-old", 1L, T0.minusSeconds(1));
        CommitResult accStarted = store.start(JdbcV1TestFixtures.startCommand(
                accSession, 0L, null, "r-acc", "op-acc", "fp-acc", expired, T0));
        CancelResult accCancelled = store.requestCancel(
                new CancelRequest(accStarted.run().key(), "op-c-acc", "alice", "never ran"));
        assertEquals(RunState.CANCELLED, accCancelled.state());
        assertTrue(accCancelled.newlyRequested());
        assertTrue(accCancelled.terminal());
        assertNull(store.find(accSession).orElseThrow().activeRunId());
        assertTrue(store.findCheckpoint(accStarted.run().key()).isEmpty());
        assertEquals(RunState.CANCELLED, store.findRun(accStarted.run().key()).orElseThrow().state());

        // 2. SUSPENDED with no live lease closes open suspension batch and converges to CANCELLED.
        SessionKey suspSession = new SessionKey("t1", "u1", "s-susp");
        store.create(suspSession, "susp", Map.of());
        ExecutionFence live = new ExecutionFence("owner-live", 1L, T0.plusSeconds(60));
        CommitResult suspStarted = store.start(JdbcV1TestFixtures.startCommand(
                suspSession, 0L, null, "r-susp", "op-susp", "fp-susp", live, T0));
        RunKey suspRun = suspStarted.run().key();
        RunCheckpoint cpModel = JdbcV1TestFixtures.checkpoint(
                suspRun, 1L, ExecutionPhase.CALL_MODEL, 0, suspStarted.session().tipEntryId(), null, null);
        CommitResult suspRunning = store.commit(new RunCommit.AdvancePhase(
                suspRun, 0L, suspStarted.session().tipEntryId(), live,
                ExecutionPhase.CALL_MODEL, RunState.RUNNING, cpModel, List.of()));
        ToolIntent suspIntent = JdbcV1TestFixtures.intent(
                suspRun, "b-susp", 0, "tc-s", "refund_order", "ek-susp",
                ToolIntentState.PREPARED, 0, live.generation(), null, T0);
        SuspensionItem item = new SuspensionItem(
                "item-susp", 0, suspIntent.intentId(),
                new ApprovalRequest("tc-s", "refund_order", JsonObject.empty(), "approve"),
                T0.plusSeconds(300), ItemState.PENDING, null, null, null, null);
        SuspensionBatch batch = new SuspensionBatch(
                "b-susp", suspRun, 0L, SuspensionState.OPEN, List.of(item), T0, null);
        RunCheckpoint cpSusp = JdbcV1TestFixtures.checkpoint(
                suspRun, 2L, ExecutionPhase.PREPARE_TOOLS, 0, suspRunning.session().tipEntryId(), null, "b-susp");
        store.commit(new RunCommit.PrepareToolBatch(
                suspRun, suspRunning.run().revision(), suspRunning.session().tipEntryId(), live,
                EntryBatch.of(List.of()), List.of(suspIntent), batch,
                RunState.SUSPENDED, ExecutionPhase.PREPARE_TOOLS, cpSusp, List.of()));

        CancelResult suspCancelled = store.requestCancel(
                new CancelRequest(suspRun, "op-c-susp", "alice", "abort wait"));
        assertEquals(RunState.CANCELLED, suspCancelled.state());
        assertTrue(suspCancelled.newlyRequested());
        assertTrue(suspCancelled.terminal());
        assertEquals(SuspensionState.CANCELLED, store.findBatch(suspRun, "b-susp").orElseThrow().state());
        assertEquals(ItemState.CANCELLED, store.findBatch(suspRun, "b-susp").orElseThrow().items().getFirst().state());
        assertNull(store.find(suspSession).orElseThrow().activeRunId());
        assertTrue(store.findOpen(suspRun).isEmpty());
    }

    /** Requires all sibling OUTCOME_UNKNOWN intents to be resolved before leaving OUTCOME_UNKNOWN. */
    @Test
    void multiOutcomeUnknownBlocksPrematureResumeAndRetryAfterCancel() {
        JdbcDataSource ds = JdbcTestSupport.dataSource("");
        JdbcAgentSchema.install(ds);
        JdbcAgentStore store = new JdbcAgentStore(
                ds, new JacksonJsonCodec(), Clock.fixed(T0, ZoneOffset.UTC));
        SessionKey sessionKey = new SessionKey("t1", "u1", "s-multi-unk");
        store.create(sessionKey, "multi-unk", Map.of());
        RunKey runKey = new RunKey(sessionKey, "r-multi-unk");
        ExecutionFence fence = new ExecutionFence("owner-1", 1L, T0.plusSeconds(60));

        CommitResult started = store.start(JdbcV1TestFixtures.startCommand(
                sessionKey, 0L, null, runKey.runId(), "op-mu", "fp-mu", fence, T0));
        RunCheckpoint cpModel = JdbcV1TestFixtures.checkpoint(
                runKey, 1L, ExecutionPhase.CALL_MODEL, 0, started.session().tipEntryId(), null, null);
        CommitResult running = store.commit(new RunCommit.AdvancePhase(
                runKey, 0L, started.session().tipEntryId(), fence,
                ExecutionPhase.CALL_MODEL, RunState.RUNNING, cpModel, List.of()));

        ToolOrigin mcpOrigin = ToolOrigin.mcp("erp", "post_ledger");
        ToolIntent i0 = new ToolIntent(
                runKey, "b-mu", 0, "tc-0", "post_ledger", JsonObject.empty(), "fp-0",
                ReplayPolicy.NEVER, "ek-mu-0", ToolIntentState.PREPARED, 0, fence.generation(),
                null, null, null, T0, mcpOrigin);
        ToolIntent i1 = new ToolIntent(
                runKey, "b-mu", 1, "tc-1", "post_ledger", JsonObject.empty(), "fp-1",
                ReplayPolicy.NEVER, "ek-mu-1", ToolIntentState.PREPARED, 0, fence.generation(),
                null, null, null, T0, mcpOrigin);
        RunCheckpoint cpPrep = JdbcV1TestFixtures.checkpoint(
                runKey, 2L, ExecutionPhase.PREPARE_TOOLS, 0, running.session().tipEntryId(), null, "b-mu");
        CommitResult step = store.commit(new RunCommit.PrepareToolBatch(
                runKey, running.run().revision(), running.session().tipEntryId(), fence,
                EntryBatch.of(List.of()), List.of(i0, i1), null,
                RunState.RUNNING, ExecutionPhase.PREPARE_TOOLS, cpPrep, List.of()));
        step = store.commit(new RunCommit.RecordToolIntentRunning(
                runKey, step.run().revision(), step.session().tipEntryId(), fence, "b-mu", 0, 1, List.of()));
        step = store.commit(new RunCommit.RecordToolIntentRunning(
                runKey, step.run().revision(), step.session().tipEntryId(), fence, "b-mu", 1, 1, List.of()));
        step = store.commit(new RunCommit.CommitToolIntentResult(
                runKey, step.run().revision(), step.session().tipEntryId(), fence,
                "b-mu", 0, ToolIntentState.OUTCOME_UNKNOWN, null, List.of()));
        step = store.commit(new RunCommit.CommitToolIntentResult(
                runKey, step.run().revision(), step.session().tipEntryId(), fence,
                "b-mu", 1, ToolIntentState.OUTCOME_UNKNOWN, null, List.of()));
        RunCheckpoint cpUnk = JdbcV1TestFixtures.checkpoint(
                runKey, step.run().revision() + 1L, ExecutionPhase.EXECUTE_TOOLS, 0,
                step.session().tipEntryId(), null, "b-mu");
        CommitResult unkRun = store.commit(new RunCommit.AdvancePhase(
                runKey, step.run().revision(), step.session().tipEntryId(), fence,
                ExecutionPhase.EXECUTE_TOOLS, RunState.OUTCOME_UNKNOWN, cpUnk, List.of()));

        // Request cancel while OUTCOME_UNKNOWN: state must stay OUTCOME_UNKNOWN.
        CancelResult cancelRes = store.requestCancel(
                new CancelRequest(runKey, "op-c-mu", "ops", "cancel pending review"));
        assertEquals(RunState.OUTCOME_UNKNOWN, cancelRes.state());

        ToolResult ok = JdbcV1TestFixtures.toolResult("confirmed", false);
        ToolIntent resolved0 = new ToolIntent(
                runKey, "b-mu", 0, "tc-0", "post_ledger", JsonObject.empty(), "fp-0",
                ReplayPolicy.NEVER, "ek-mu-0", ToolIntentState.SUCCEEDED, 1, fence.generation(),
                ok, "ops", "checked ledger", T0, mcpOrigin);
        OutcomeResolutionRequest res0 = new OutcomeResolutionRequest(
                runKey, "b-mu", 0, unkRun.run().revision(),
                OutcomeDisposition.CONFIRM_SUCCEEDED, "ops", "checked ledger", "op-res-0", ok);
        ExecutionFence placeholder = new ExecutionFence("ops", 0L, T0);

        // Premature transition to RUNNING while intent 1 is still OUTCOME_UNKNOWN must fail.
        assertThrows(
                JaException.class,
                () -> store.commit(new RunCommit.ResolveUnknownOutcome(
                        runKey, unkRun.run().revision(), unkRun.session().tipEntryId(), placeholder,
                        res0, resolved0, RunState.RUNNING, ExecutionPhase.EXECUTE_TOOLS, cpUnk, List.of())));

        // Resolving intent 0 while staying in OUTCOME_UNKNOWN succeeds.
        CommitResult partial = store.commit(new RunCommit.ResolveUnknownOutcome(
                runKey, unkRun.run().revision(), unkRun.session().tipEntryId(), placeholder,
                res0, resolved0, RunState.OUTCOME_UNKNOWN, ExecutionPhase.EXECUTE_TOOLS, cpUnk, List.of()));
        assertEquals(RunState.OUTCOME_UNKNOWN, partial.run().state());

        // AUTHORIZE_RETRY on intent 1 MUST be blocked because cancellation intent exists.
        ToolIntent retry1 = new ToolIntent(
                runKey, "b-mu", 1, "tc-1", "post_ledger", JsonObject.empty(), "fp-1",
                ReplayPolicy.NEVER, "ek-mu-1", ToolIntentState.PREPARED, 1, fence.generation(),
                null, "ops", "try again", T0, mcpOrigin);
        OutcomeResolutionRequest retryReq = new OutcomeResolutionRequest(
                runKey, "b-mu", 1, partial.run().revision(),
                OutcomeDisposition.AUTHORIZE_RETRY, "ops", "try again", "op-res-retry", null);
        JaException retryBlocked = assertThrows(
                JaException.class,
                () -> store.commit(new RunCommit.ResolveUnknownOutcome(
                        runKey, partial.run().revision(), partial.session().tipEntryId(), placeholder,
                        retryReq, retry1, RunState.RUNNING, ExecutionPhase.EXECUTE_TOOLS, cpUnk, List.of())));
        assertEquals(JaErrorCode.CANCELLED, retryBlocked.errorCode());

        // Confirming intent 1 now satisfies the batch guard and allows resuming to RUNNING.
        ToolIntent resolved1 = new ToolIntent(
                runKey, "b-mu", 1, "tc-1", "post_ledger", JsonObject.empty(), "fp-1",
                ReplayPolicy.NEVER, "ek-mu-1", ToolIntentState.SUCCEEDED, 1, fence.generation(),
                ok, "ops", "confirmed #2", T0, mcpOrigin);
        OutcomeResolutionRequest res1 = new OutcomeResolutionRequest(
                runKey, "b-mu", 1, partial.run().revision(),
                OutcomeDisposition.CONFIRM_SUCCEEDED, "ops", "confirmed #2", "op-res-1", ok);
        CommitResult resumed = store.commit(new RunCommit.ResolveUnknownOutcome(
                runKey, partial.run().revision(), partial.session().tipEntryId(), placeholder,
                res1, resolved1, RunState.RUNNING, ExecutionPhase.EXECUTE_TOOLS, cpUnk, List.of()));
        assertEquals(RunState.RUNNING, resumed.run().state());
        assertEquals(mcpOrigin, store.findIntents(runKey, "b-mu").get(0).origin());
        assertEquals(mcpOrigin, store.findIntents(runKey, "b-mu").get(1).origin());
    }

    /** Preserves non-local ToolOrigin across CommitToolBatch even when audit metadata is merged. */
    @Test
    void commitToolBatchPreservesNonLocalToolOrigin() {
        JdbcDataSource ds = JdbcTestSupport.dataSource("");
        JdbcAgentSchema.install(ds);
        JdbcAgentStore store = new JdbcAgentStore(
                ds, new JacksonJsonCodec(), Clock.fixed(T0, ZoneOffset.UTC));
        SessionKey sessionKey = new SessionKey("t1", "u1", "s-origin");
        store.create(sessionKey, "origin", Map.of());
        RunKey runKey = new RunKey(sessionKey, "r-origin");
        ExecutionFence fence = new ExecutionFence("owner-1", 1L, T0.plusSeconds(60));
        CommitResult started = store.start(JdbcV1TestFixtures.startCommand(
                sessionKey, 0L, null, runKey.runId(), "op-o", "fp-o", fence, T0));
        RunCheckpoint cpModel = JdbcV1TestFixtures.checkpoint(
                runKey, 1L, ExecutionPhase.CALL_MODEL, 0, started.session().tipEntryId(), null, null);
        CommitResult running = store.commit(new RunCommit.AdvancePhase(
                runKey, 0L, started.session().tipEntryId(), fence,
                ExecutionPhase.CALL_MODEL, RunState.RUNNING, cpModel, List.of()));

        ToolOrigin mcpOrigin = ToolOrigin.mcp("srv-alpha", "do_work");
        ToolIntent preparedIntent = new ToolIntent(
                runKey, "b-o", 0, "tc-o", "do_work", JsonObject.empty(), "fp-o",
                ReplayPolicy.NEVER, "ek-o", ToolIntentState.PREPARED, 0, 5L,
                null, "auditor", "approved note", T0, mcpOrigin);
        RunCheckpoint cpPrep = JdbcV1TestFixtures.checkpoint(
                runKey, 2L, ExecutionPhase.PREPARE_TOOLS, 0, running.session().tipEntryId(), null, "b-o");
        CommitResult prep = store.commit(new RunCommit.PrepareToolBatch(
                runKey, running.run().revision(), running.session().tipEntryId(), fence,
                EntryBatch.of(List.of()), List.of(preparedIntent), null,
                RunState.RUNNING, ExecutionPhase.PREPARE_TOOLS, cpPrep, List.of()));

        // Simulate stale executor snapshot with lower generation and null resolution metadata.
        ToolResult res = JdbcV1TestFixtures.toolResult("done", false);
        ToolIntent staleCopy = new ToolIntent(
                runKey, "b-o", 0, "tc-o", "do_work", JsonObject.empty(), "fp-o",
                ReplayPolicy.NEVER, "ek-o", ToolIntentState.SUCCEEDED, 1, 1L,
                res, null, null, T0, mcpOrigin);
        SessionEntry tr = JdbcV1TestFixtures.toolResultEntry(
                sessionKey.sessionId(), "e-tr-o", prep.session().tipEntryId(), 2L,
                "tc-o", "do_work", "done", false, T0);
        RunCheckpoint cpFin = JdbcV1TestFixtures.checkpoint(
                runKey, 3L, ExecutionPhase.FINALIZE_TURN, 0, "e-tr-o", null, null);
        store.commit(new RunCommit.CommitToolBatch(
                runKey, prep.run().revision(), prep.session().tipEntryId(), fence,
                EntryBatch.single(tr), List.of(staleCopy), null, ExecutionPhase.FINALIZE_TURN,
                cpFin, RunAccounting.ZERO, List.of()));

        ToolIntent stored = store.findIntents(runKey, "b-o").getFirst();
        assertEquals(5L, stored.generation());
        assertEquals("auditor", stored.resolutionActor());
        assertEquals("approved note", stored.resolutionReason());
        assertEquals(mcpOrigin, stored.origin());
    }

    /** Verifies findRunStatuses handles empty, duplicate, missing, cancelled, and >256 keys. */
    @Test
    void findRunStatusesBatchesAndChunksWithoutHeavyPayloads() {
        JdbcDataSource ds = JdbcTestSupport.dataSource("");
        JdbcAgentSchema.install(ds);
        JdbcAgentStore store = new JdbcAgentStore(
                ds, new JacksonJsonCodec(), Clock.fixed(T0, ZoneOffset.UTC));
        assertTrue(store.findRunStatuses(List.of()).isEmpty());

        List<RunKey> queryKeys = new ArrayList<>();
        ExecutionFence live = new ExecutionFence("owner-1", 1L, T0.plusSeconds(120));
        for (int i = 0; i < 260; i++) {
            SessionKey s = new SessionKey("t1", "u1", "s-st-" + i);
            store.create(s, "st-" + i, Map.of());
            String runId = "r-st-" + i;
            store.start(JdbcV1TestFixtures.startCommand(
                    s, 0L, null, runId, "op-" + i, "fp-" + i, live, T0));
            queryKeys.add(new RunKey(s, runId));
        }
        RunKey cancelledTarget = queryKeys.getFirst();
        store.requestCancel(new CancelRequest(cancelledTarget, "op-c", "alice", "stop"));
        queryKeys.add(cancelledTarget); // duplicate
        RunKey missing = new RunKey(new SessionKey("t1", "u1", "missing"), "r-missing");
        queryKeys.add(missing);

        Map<RunKey, RunStatus> statuses = store.findRunStatuses(queryKeys);
        assertEquals(260, statuses.size());
        assertNull(statuses.get(missing));
        RunStatus cancelledStatus = statuses.get(cancelledTarget);
        assertTrue(cancelledStatus.isCancelRequested());
        assertEquals("op-c", cancelledStatus.cancellation().operationKey());
        assertEquals(live, cancelledStatus.fence());
        assertFalse(statuses.get(queryKeys.get(259)).isCancelRequested());
    }

    /** Paginates colliding local runId and itemId across tenants without skipping any row. */
    @Test
    void compositeCursorsPaginateCollidingLocalIdsAcrossTenants() {
        JdbcDataSource ds = JdbcTestSupport.dataSource("");
        JdbcAgentSchema.install(ds);
        JdbcAgentStore store = new JdbcAgentStore(
                ds, new JacksonJsonCodec(), Clock.fixed(T0, ZoneOffset.UTC));
        ExecutionFence expired = new ExecutionFence("old", 1L, T0.minusSeconds(10));
        ExecutionFence live = new ExecutionFence("live", 1L, T0.plusSeconds(300));

        List<RunKey> expectedRuns = List.of(
                new RunKey(new SessionKey("t-a", "u-1", "s-1"), "same-run"),
                new RunKey(new SessionKey("t-a", "u-2", "s-1"), "same-run"),
                new RunKey(new SessionKey("t-b", "u-1", "s-1"), "same-run"),
                new RunKey(new SessionKey("t-b", "u-1", "s-2"), "same-run"));
        for (RunKey rk : expectedRuns) {
            store.create(rk.sessionKey(), "rec", Map.of());
            store.start(JdbcV1TestFixtures.startCommand(
                    rk.sessionKey(), 0L, null, rk.runId(), "op", "fp", expired, T0));
        }
        List<RunKey> scannedRuns = new ArrayList<>();
        RecoveryCursor recCursor = null;
        while (true) {
            List<StoredRun> page = store.findRecoverable(T0, 1, recCursor);
            if (page.isEmpty()) {
                break;
            }
            assertEquals(1, page.size());
            scannedRuns.add(page.getFirst().key());
            recCursor = RecoveryCursor.of(page.getFirst());
        }
        assertEquals(expectedRuns, scannedRuns);

        // Colliding local itemId across distinct (tenant, user, session, run, batch).
        List<RunKey> dueRuns = List.of(
                new RunKey(new SessionKey("t-a", "u-1", "s-due"), "same-run"),
                new RunKey(new SessionKey("t-b", "u-1", "s-due"), "same-run"),
                new RunKey(new SessionKey("t-c", "u-1", "s-due"), "same-run"));
        for (RunKey rk : dueRuns) {
            store.create(rk.sessionKey(), "due", Map.of());
            CommitResult started = store.start(JdbcV1TestFixtures.startCommand(
                    rk.sessionKey(), 0L, null, rk.runId(), "op-d", "fp-d", live, T0));
            RunCheckpoint cpModel = JdbcV1TestFixtures.checkpoint(
                    rk, 1L, ExecutionPhase.CALL_MODEL, 0, started.session().tipEntryId(), null, null);
            CommitResult running = store.commit(new RunCommit.AdvancePhase(
                    rk, 0L, started.session().tipEntryId(), live,
                    ExecutionPhase.CALL_MODEL, RunState.RUNNING, cpModel, List.of()));
            SuspensionItem item = new SuspensionItem(
                    "same-item", 0, null,
                    new InputRequest("info", null, JsonObject.empty()),
                    T0.minusSeconds(1), ItemState.PENDING, null, null, null, null);
            SuspensionBatch batch = new SuspensionBatch(
                    "same-batch", rk, 0L, SuspensionState.OPEN, List.of(item), T0, null);
            RunCheckpoint cpSusp = JdbcV1TestFixtures.checkpoint(
                    rk, 2L, ExecutionPhase.PREPARE_TOOLS, 0, running.session().tipEntryId(), null, "same-batch");
            store.commit(new RunCommit.PrepareToolBatch(
                    rk, running.run().revision(), running.session().tipEntryId(), live,
                    EntryBatch.of(List.of()), List.of(), batch,
                    RunState.SUSPENDED, ExecutionPhase.PREPARE_TOOLS, cpSusp, List.of()));
        }
        List<RunKey> scannedDue = new ArrayList<>();
        DueSuspensionCursor dueCursor = null;
        while (true) {
            List<DueSuspension> page = store.findDue(T0, 1, dueCursor);
            if (page.isEmpty()) {
                break;
            }
            assertEquals(1, page.size());
            scannedDue.add(page.getFirst().runKey());
            dueCursor = DueSuspensionCursor.of(page.getFirst());
        }
        assertEquals(dueRuns, scannedDue);
    }

    /** Populates CommitResult.appendedEvents on writes and returns empty list on idempotent replay. */
    @Test
    void commitResultReturnsExactAppendedEventsAndEmptyOnReplay() {
        JdbcDataSource ds = JdbcTestSupport.dataSource("");
        JdbcAgentSchema.install(ds);
        JdbcAgentStore store = new JdbcAgentStore(
                ds, new JacksonJsonCodec(), Clock.fixed(T0, ZoneOffset.UTC));
        SessionKey sessionKey = new SessionKey("t1", "u1", "s-events");
        store.create(sessionKey, "events", Map.of());
        ExecutionFence fence = new ExecutionFence("owner-1", 1L, T0.plusSeconds(60));
        StartRunCommand cmd = JdbcV1TestFixtures.startCommand(
                sessionKey, 0L, null, "r-ev", "op-ev", "fp-ev", fence, T0);

        CommitResult started = store.start(cmd);
        assertFalse(started.idempotentReplay());
        assertEquals(1, started.appendedEvents().size());
        assertEquals(1L, started.appendedEvents().getFirst().cursor());
        assertEquals("run.started", started.appendedEvents().getFirst().eventType());

        CommitResult replay = store.start(cmd);
        assertTrue(replay.idempotentReplay());
        assertTrue(replay.appendedEvents().isEmpty());
        assertEquals(1L, replay.journalHighWatermark());

        RunCheckpoint cp = JdbcV1TestFixtures.checkpoint(
                started.run().key(), 1L, ExecutionPhase.CALL_MODEL, 0,
                started.session().tipEntryId(), null, null);
        CommitResult advanced = store.commit(new RunCommit.AdvancePhase(
                started.run().key(), 0L, started.session().tipEntryId(), fence,
                ExecutionPhase.CALL_MODEL, RunState.RUNNING, cp,
                List.of(
                        new JournalEventDraft("turn.started", started.session().tipEntryId(), JsonObject.empty()),
                        new JournalEventDraft("model.requested", started.session().tipEntryId(), JsonObject.empty()))));
        assertEquals(List.of(2L, 3L), advanced.appendedEvents().stream().map(JournalEvent::cursor).toList());
        assertEquals(
                List.of("turn.started", "model.requested"),
                advanced.appendedEvents().stream().map(JournalEvent::eventType).toList());
    }

    /** Safely purges only eligible archived sessions while keeping blocked/live sessions intact. */
    @Test
    void purgeArchivedSessionsBeforeEnforcesRetentionSafetyGuards() {
        JdbcDataSource ds = JdbcTestSupport.dataSource("");
        JdbcAgentSchema.install(ds);
        JdbcAgentStore store = new JdbcAgentStore(
                ds, new JacksonJsonCodec(), Clock.fixed(T0, ZoneOffset.UTC));
        Instant parentArchived = T0.minusSeconds(3700);
        Instant oldArchived = T0.minusSeconds(3600);
        Instant cutoff = T0.minusSeconds(600);
        Instant recentArchived = T0.minusSeconds(60);
        ExecutionFence live = new ExecutionFence("owner-1", 1L, T0.plusSeconds(300));

        // 1. Eligible archived session with completed run & journal/operation rows.
        SessionKey eligible = new SessionKey("t1", "u1", "s-eligible");
        store.create(eligible, "eligible", Map.of());
        completeRun(store, eligible, "r-el", "op-el", live);
        store.archive(eligible, oldArchived);

        // 2. Archived too recently (>= cutoff).
        SessionKey recent = new SessionKey("t1", "u1", "s-recent");
        store.create(recent, "recent", Map.of());
        completeRun(store, recent, "r-rec", "op-rec", live);
        store.archive(recent, recentArchived);

        // 3. Unarchived live session.
        SessionKey active = new SessionKey("t1", "u1", "s-active");
        store.create(active, "active", Map.of());
        store.start(JdbcV1TestFixtures.startCommand(
                active, 0L, null, "r-act", "op-act", "fp-act", live, T0));

        // 4. Archived parent session with an unarchived child session outside this purge.
        SessionKey parent = new SessionKey("t1", "u1", "s-parent");
        store.create(parent, "parent", Map.of());
        CommitResult parentStarted = store.start(JdbcV1TestFixtures.startCommand(
                parent, 0L, null, "r-parent", "op-parent", "fp-parent", live, T0));
        RunKey parentRun = parentStarted.run().key();
        SessionKey child = new SessionKey("t1", "u1", "s-child");
        RunKey childRun = new RunKey(child, "r-child");
        InitialContextSeed seed = new InitialContextSeed(
                parent, parentRun.runId(), 1L, parentStarted.session().tipEntryId(),
                List.of(UserMessage.text("ctx")), null, 1, T0);
        StoredRun childInit = JdbcV1TestFixtures.run(
                childRun, RunState.ACCEPTED, ExecutionPhase.PREPARE_TURN, 0L, live, null,
                parentRun, 1, T0);
        ChildRunAdmission admission = ChildRunAdmission.prepare(
                parentRun, 2, child, "child", Map.of(), seed, List.of(),
                List.of(UserMessage.text("task")), childInit,
                tip -> JdbcV1TestFixtures.checkpoint(
                        childRun, 0L, ExecutionPhase.PREPARE_TURN, 0, tip, null, null),
                "op-child", "fp-child", live, List.of(), T0, ChildRunAdmission::decodeBase64);
        CommitResult childStarted = store.admitChildRun(admission).orElseThrow();
        finishExisting(store, childStarted, live);
        finishExisting(store, parentStarted, live);
        store.archive(parent, parentArchived);

        RetentionBatchResult res = store.purgeArchivedSessionsBefore(cutoff, 10);
        assertEquals(2, res.inspected());
        assertEquals(1, res.purged());
        assertEquals(1, res.skipped());

        assertTrue(store.find(eligible).isEmpty());
        assertTrue(store.find(recent).isPresent());
        assertTrue(store.find(active).isPresent());
        assertTrue(store.find(parent).isPresent());
        assertTrue(store.find(child).isPresent());
        // Non-purged sessions retain their idempotency operation bindings and journal rows.
        assertTrue(store.findOperation(recent, "op-rec").isPresent());
        assertTrue(store.findOperation(active, "op-act").isPresent());
        assertTrue(store.findOperation(parent, "op-parent").isPresent());
        assertTrue(store.findOperation(child, "op-child").isPresent());
        assertTrue(store.highWatermark(new RunKey(recent, "r-rec")) > 0L);

        // Once child is archived before cutoff, oldest parent is eligible under batchSize=1.
        store.archive(child, oldArchived);
        RetentionBatchResult bounded = store.purgeArchivedSessionsBefore(cutoff, 1);
        assertEquals(1, bounded.inspected());
        assertEquals(1, bounded.purged());
        assertEquals(0, bounded.skipped());
        assertTrue(store.find(parent).isEmpty());
        assertTrue(store.find(child).isPresent());
        assertTrue(store.findOperation(child, "op-child").isPresent());
    }

    /** Verifies JdbcCodec round-trips CancellationIntent and all ToolOrigin variants strictly. */
    @Test
    void jdbcCodecRoundTripsCancellationIntentAndToolOrigin() {
        JdbcCodec codec = new JdbcCodec(new JacksonJsonCodec());
        CancellationIntent intent = new CancellationIntent("op-k", "actor-a", "stop now", T0);
        assertEquals(intent, codec.decodeCancellationIntent(codec.encodeCancellationIntent(intent)));

        for (ToolOrigin origin : List.of(
                ToolOrigin.local(),
                ToolOrigin.extension("ext.fs"),
                ToolOrigin.mcp("srv-1", "tools/query:v2"))) {
            assertEquals(origin, codec.decodeToolOrigin(codec.encodeToolOrigin(origin)));
        }
        assertThrows(JaException.class, () -> codec.decodeToolOrigin("{\"kind\":\"UNKNOWN\"}"));
    }

    private static void completeRun(
            JdbcAgentStore store, SessionKey key, String runId, String opKey, ExecutionFence fence) {
        CommitResult started = store.start(JdbcV1TestFixtures.startCommand(
                key, 0L, null, runId, opKey, "fp-" + opKey, fence, T0));
        finishExisting(store, started, fence);
    }

    private static void finishExisting(
            JdbcAgentStore store, CommitResult started, ExecutionFence fence) {
        RunKey runKey = started.run().key();
        CommitResult ready = started;
        if (ready.run().state() == RunState.ACCEPTED) {
            RunCheckpoint cp = JdbcV1TestFixtures.checkpoint(
                    runKey, ready.run().revision() + 1L, ExecutionPhase.PREPARE_TURN, 0,
                    ready.session().tipEntryId(), null, null);
            ready = store.commit(new RunCommit.AdvancePhase(
                    runKey, ready.run().revision(), ready.session().tipEntryId(), fence,
                    ExecutionPhase.PREPARE_TURN, RunState.RUNNING, cp, List.of()));
        }
        StoredRun done = JdbcV1TestFixtures.run(
                runKey, RunState.COMPLETED, ExecutionPhase.FINALIZE_RUN,
                ready.run().revision(), null, ready.run().firstEntryId(), null, 0, T0);
        store.commit(new RunCommit.FinishRun(
                runKey, ready.run().revision(), ready.session().tipEntryId(),
                fence, EntryBatch.of(List.of()), done, null, null, null, List.of()));
    }
}
