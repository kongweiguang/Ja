/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store.local;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import io.github.kongweiguang.ja.agent.session.attachment.AttachmentRef;
import io.github.kongweiguang.ja.agent.store.command.ChildRunAdmission;
import io.github.kongweiguang.ja.agent.store.command.CommitResult;
import io.github.kongweiguang.ja.agent.context.CompactionPayload;
import io.github.kongweiguang.ja.agent.session.EntryBatch;
import io.github.kongweiguang.ja.agent.session.EntryType;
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
import io.github.kongweiguang.ja.agent.store.codec.MessageCodec;
import io.github.kongweiguang.ja.agent.store.command.RunCommit;
import io.github.kongweiguang.ja.agent.session.SessionBusyException;
import io.github.kongweiguang.ja.agent.session.SessionConflictException;
import io.github.kongweiguang.ja.agent.session.SessionEntry;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.session.SessionReadView;
import io.github.kongweiguang.ja.agent.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.session.SessionTree;
import io.github.kongweiguang.ja.agent.store.command.StartRunCommand;
import io.github.kongweiguang.ja.agent.session.attachment.StoredAttachment;
import io.github.kongweiguang.ja.agent.store.StoredOperation;
import io.github.kongweiguang.ja.agent.store.StoredRun;
import io.github.kongweiguang.ja.agent.store.command.SuspensionSubmitResult;
import io.github.kongweiguang.ja.agent.store.transition.RunTransitionRules;
import io.github.kongweiguang.ja.agent.subrun.InitialContextSeed;
import io.github.kongweiguang.ja.agent.suspension.ApprovalAnswer;
import io.github.kongweiguang.ja.agent.suspension.ApprovalRequest;
import io.github.kongweiguang.ja.agent.suspension.ChildOutcomeSummary;
import io.github.kongweiguang.ja.agent.suspension.ChildWaitRequest;
import io.github.kongweiguang.ja.agent.suspension.ChildWaitResult;
import io.github.kongweiguang.ja.agent.suspension.DueSuspension;
import io.github.kongweiguang.ja.agent.suspension.InputRequest;
import io.github.kongweiguang.ja.agent.suspension.InputSubmission;
import io.github.kongweiguang.ja.agent.suspension.ItemState;
import io.github.kongweiguang.ja.agent.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.agent.suspension.SuspensionItem;
import io.github.kongweiguang.ja.agent.suspension.SuspensionState;
import io.github.kongweiguang.ja.agent.suspension.SuspensionSubmission;
import io.github.kongweiguang.ja.agent.tool.ReplayPolicy;
import io.github.kongweiguang.ja.agent.tool.ToolOrigin;
import io.github.kongweiguang.ja.agent.tool.ToolResult;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.model.DocumentContent;
import io.github.kongweiguang.ja.ai.model.MediaModality;
import io.github.kongweiguang.ja.ai.model.Message;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.StopReason;
import io.github.kongweiguang.ja.ai.model.TextContent;
import io.github.kongweiguang.ja.ai.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.model.Usage;
import io.github.kongweiguang.ja.ai.model.UserMessage;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Shared JUnit 5 contract suite exercising all five ports of {@link AgentStore} for Ja 1.0.
 *
 * <p>Concrete subclasses supply fresh isolated store instances so in-memory, JSONL, and future
 * adapters prove identical semantics across session trees, execution fencing, tool intents,
 * suspensions, milestone journals, and maintenance operations.
 *
 * @author kongweiguang
 */
public abstract class StoreContractTests {
    static final Instant T0 = Instant.parse("2026-12-22T07:00:00Z");
    static final String SYSTEM_EXPIRY_ACTOR = "system:expiry";

    private AgentStore store;

    /** Supplies a fresh empty store instance per test method. */
    protected abstract AgentStore createStore();

    /** Initializes a clean store instance before each contract test. */
    @BeforeEach
    void setUpStore() {
        store = createStore();
    }

    /** Verifies session creation, duplicate conflict, tenant isolation, metadata CAS, and deletion. */
    @Test
    void sessionCreateFindUpdateMetadataAndIdleDelete() {
        SessionKey keyA = new SessionKey("tenant-a", "user-1", "shared-id");
        SessionKey keyB = new SessionKey("tenant-b", "user-1", "shared-id");

        assertTrue(store.find(keyA).isEmpty());
        SessionSnapshot createdA = store.create(keyA, "First", Map.of("env", "test"));
        SessionSnapshot createdB = store.create(keyB, "Other", Map.of("env", "prod"));

        assertEquals(0L, createdA.version());
        assertNull(createdA.tipEntryId());
        assertNull(createdA.activeRunId());
        assertEquals(createdA, store.find(keyA).orElseThrow());
        assertEquals(createdB, store.find(keyB).orElseThrow());
        assertThrows(
                SessionConflictException.class,
                () -> store.create(keyA, "Duplicate", Map.of()));

        SessionSnapshot updated = store.updateMetadata(
                keyA, 0L, "Renamed", Map.of("env", "staging"));
        assertEquals(1L, updated.version());
        assertEquals("Renamed", updated.title());
        assertEquals(Map.of("env", "staging"), updated.metadata());
        assertThrows(
                SessionConflictException.class,
                () -> store.updateMetadata(keyA, 0L, "Stale", Map.of()));
        assertEquals("Renamed", store.find(keyA).orElseThrow().title());
        assertEquals("Other", store.find(keyB).orElseThrow().title());

        store.delete(keyA);
        assertTrue(store.find(keyA).isEmpty());
        assertTrue(store.find(keyB).isPresent());
        // Deleting an absent session is a safe no-op.
        store.delete(keyA);
    }

    /** Verifies delete rejects active, suspended, and OUTCOME_UNKNOWN sessions while allowing terminal ones. */
    @Test
    void sessionDeleteRejectsActiveSuspendedAndOutcomeUnknown() {
        // Active run
        SessionKey activeKey = new SessionKey("tenant-a", "user-1", "del-active");
        RunKey activeRun = RunKey.of(activeKey, "run-active");
        store.create(activeKey, "active", Map.of());
        startRun(activeRun, 0L, null, List.of(), liveFence("owner-1", 1L, 300), "op-active", "fp-a");
        assertThrows(SessionBusyException.class, () -> store.delete(activeKey));

        // Suspended run
        SessionKey suspendedKey = new SessionKey("tenant-a", "user-1", "del-suspended");
        RunKey suspendedRun = RunKey.of(suspendedKey, "run-susp");
        store.create(suspendedKey, "suspended", Map.of());
        ExecutionFence suspFence = liveFence("owner-1", 1L, 300);
        CommitResult startedSusp = startRun(suspendedRun, 0L, null, List.of(), suspFence, "op-susp", "fp-s");
        CommitResult suspCall = store.commit(new RunCommit.AdvancePhase(
                suspendedRun, startedSusp.run().revision(), startedSusp.session().tipEntryId(), suspFence,
                ExecutionPhase.CALL_MODEL, RunState.RUNNING,
                checkpoint(suspendedRun, 1L, ExecutionPhase.CALL_MODEL, startedSusp.session().tipEntryId(), null),
                List.of()));
        CommitResult suspPrep = store.commit(new RunCommit.AdvancePhase(
                suspendedRun, suspCall.run().revision(), suspCall.session().tipEntryId(), suspFence,
                ExecutionPhase.PREPARE_TOOLS, RunState.RUNNING,
                checkpoint(suspendedRun, 2L, ExecutionPhase.PREPARE_TOOLS, suspCall.session().tipEntryId(), null),
                List.of()));
        ToolIntent intent = preparedIntent(suspendedRun, "b1", 0, "tc-1", "pay", "ek-susp-del");
        SuspensionBatch batch = openApprovalBatch(suspendedRun, "b1", "item-1", "tc-1", "pay", T0.plusSeconds(300));
        store.commit(new RunCommit.PrepareToolBatch(
                suspendedRun,
                suspPrep.run().revision(),
                suspPrep.session().tipEntryId(),
                suspFence,
                EntryBatch.of(List.of()),
                List.of(intent),
                batch, RunState.SUSPENDED, ExecutionPhase.PREPARE_TOOLS,
                checkpoint(suspendedRun, 3L, ExecutionPhase.PREPARE_TOOLS, suspPrep.session().tipEntryId(), "b1"),
                List.of(milestone("suspension_opened", null))));
        assertThrows(SessionBusyException.class, () -> store.delete(suspendedKey));

        // OUTCOME_UNKNOWN run (advance through legal phase steps: PREPARE_TURN -> CALL_MODEL -> PREPARE_TOOLS -> EXECUTE_TOOLS)
        SessionKey unknownKey = new SessionKey("tenant-a", "user-1", "del-unknown");
        RunKey unknownRun = RunKey.of(unknownKey, "run-unk");
        store.create(unknownKey, "unknown", Map.of());
        ExecutionFence unkFence = liveFence("owner-1", 1L, 300);
        CommitResult startedUnk = startRun(unknownRun, 0L, null, List.of(), unkFence, "op-unk", "fp-u");
        CommitResult unkCall = store.commit(new RunCommit.AdvancePhase(
                unknownRun,
                startedUnk.run().revision(),
                startedUnk.session().tipEntryId(),
                unkFence,
                ExecutionPhase.CALL_MODEL,
                RunState.RUNNING,
                checkpoint(unknownRun, 1L, ExecutionPhase.CALL_MODEL, startedUnk.session().tipEntryId(), null),
                List.of()));
        CommitResult unkPrepTools = store.commit(new RunCommit.AdvancePhase(
                unknownRun,
                unkCall.run().revision(),
                unkCall.session().tipEntryId(),
                unkFence,
                ExecutionPhase.PREPARE_TOOLS,
                RunState.RUNNING,
                checkpoint(unknownRun, 2L, ExecutionPhase.PREPARE_TOOLS, unkCall.session().tipEntryId(), null),
                List.of()));
        store.commit(new RunCommit.AdvancePhase(
                unknownRun,
                unkPrepTools.run().revision(),
                unkPrepTools.session().tipEntryId(),
                unkFence,
                ExecutionPhase.EXECUTE_TOOLS,
                RunState.OUTCOME_UNKNOWN,
                checkpoint(unknownRun, 3L, ExecutionPhase.EXECUTE_TOOLS, unkPrepTools.session().tipEntryId(), null),
                List.of(milestone("outcome_unknown", null))));
        assertThrows(SessionBusyException.class, () -> store.delete(unknownKey));

        // Finishing the active run makes the session idle and deletable.
        StoredRun currentActive = store.findRun(activeRun).orElseThrow();
        SessionSnapshot activeSnap = store.find(activeKey).orElseThrow();
        store.commit(new RunCommit.FinishRun(
                activeRun,
                currentActive.revision(),
                activeSnap.tipEntryId(),
                currentActive.fence(),
                EntryBatch.of(List.of()),
                terminalCopy(currentActive, RunState.COMPLETED, T0.plusSeconds(20)),
                null,
                null,
                null,
                List.of(milestone("run_completed", null))));
        store.delete(activeKey);
        assertTrue(store.find(activeKey).isEmpty());
    }

    /** Verifies readActive follows tip to latest compaction boundary while readTree retains all branches. */
    @Test
    void readActiveWalksFromTipToCompactionBoundaryAndBranchMovesTipOnly() {
        SessionKey key = new SessionKey("tenant-a", "user-1", "tree-session");
        RunKey runKey = RunKey.of(key, "run-tree");
        store.create(key, "tree", Map.of());
        ExecutionFence f = liveFence("owner-1", 1L, 300);

        SessionEntry e1 = userEntry("e1", key, null, 1L, "one", T0);
        SessionEntry e2 = assistantEntry("e2", key, "e1", 2L, "two", T0.plusSeconds(1));
        CommitResult started = startRun(runKey, 0L, null, List.of(e1, e2), f, "op-tree", "fp-tree");
        assertEquals("e2", started.session().tipEntryId());

        // Commit compaction retaining from e2 onward and append e3 after compaction.
        SessionEntry c1 = SessionEntry.compaction(
                "c1",
                key.sessionId(),
                "e2",
                3L,
                new CompactionPayload("e2", "summary-1", 200L, 40L),
                T0.plusSeconds(2));
        CommitResult compacted = store.commit(new RunCommit.CommitCompaction(
                runKey,
                started.run().revision(),
                "e2",
                f,
                EntryBatch.single(c1),
                checkpoint(runKey, 1L, ExecutionPhase.PREPARE_TURN, "c1", null),
                RunAccounting.ZERO,
                List.of(milestone("compaction_committed", "c1"))));

        CommitResult toCallModel = store.commit(new RunCommit.AdvancePhase(
                runKey,
                compacted.run().revision(),
                "c1",
                f,
                ExecutionPhase.CALL_MODEL,
                RunState.RUNNING,
                checkpoint(runKey, 2L, ExecutionPhase.CALL_MODEL, "c1", null),
                List.of()));
        SessionEntry e3 = userEntry("e3", key, "c1", 4L, "three", T0.plusSeconds(3));
        CommitResult afterCompact = store.commit(new RunCommit.CommitModelResponse(
                runKey,
                toCallModel.run().revision(),
                "c1",
                f,
                EntryBatch.single(e3),
                RunState.RUNNING,
                ExecutionPhase.FINALIZE_TURN,
                checkpoint(runKey, 3L, ExecutionPhase.FINALIZE_TURN, "e3", null),
                RunAccounting.ZERO,
                List.of(milestone("model_response", "e3"))));

        SessionReadView view = store.readActive(key);
        assertNotNull(view.boundary());
        assertEquals("summary-1", view.boundary().summary());
        assertEquals(List.of("e2", "e3"),
                view.activeEntries().stream().map(SessionEntry::id).toList());
        assertEquals(4L, view.revision());

        // Finish run so we can branch back to e1 and create a separate branch.
        store.commit(new RunCommit.FinishRun(
                runKey,
                afterCompact.run().revision(),
                "e3",
                f,
                EntryBatch.of(List.of()),
                terminalCopy(afterCompact.run(), RunState.COMPLETED, T0.plusSeconds(4)),
                null,
                null,
                null,
                List.of(milestone("run_completed", "e3"))));

        long afterFinishVersion = store.find(key).orElseThrow().version();
        assertThrows(
                SessionConflictException.class,
                () -> store.branch(key, afterFinishVersion - 1L, "e1"));
        assertThrows(
                JaException.class,
                () -> store.branch(key, afterFinishVersion, "nonexistent"));

        SessionSnapshot branched = store.branch(key, afterFinishVersion, "e1");
        assertEquals("e1", branched.tipEntryId());
        assertEquals(afterFinishVersion + 1L, branched.version());
        // Targeting current tip is a no-op without bumping version.
        assertEquals(branched, store.branch(key, branched.version(), "e1"));

        SessionReadView branchedView = store.readActive(key);
        assertNull(branchedView.boundary());
        assertEquals(List.of("e1"), branchedView.activeEntries().stream().map(SessionEntry::id).toList());

        SessionTree fullTree = store.readTree(key);
        assertEquals(4, fullTree.allEntries().size());
        assertEquals(List.of("e1", "e2", "c1", "e3"),
                fullTree.allEntries().stream().map(SessionEntry::id).toList());
    }

    /** Verifies createSeededSession persists inherited messages and attachments and enforces conflicts. */
    @Test
    void createSeededSessionPersistsMessagesAndAttachments() {
        SessionKey sourceKey = new SessionKey("tenant-a", "user-1", "parent-seed");
        SessionKey childKey = new SessionKey("tenant-a", "user-1", "child-seed");
        byte[] pdfBytes = "PDF-SEED-CONTENT".getBytes(StandardCharsets.UTF_8);
        String base64 = Base64.getEncoder().encodeToString(pdfBytes);
        StoredAttachment explicit = attachment("seed-att-1", MediaModality.PDF, "application/pdf", "spec.pdf", pdfBytes);
        Message seededMsg = new UserMessage(List.of(
                TextContent.of("Context document"),
                new DocumentContent(base64, "application/pdf", "spec.pdf")), T0);
        InitialContextSeed seed = new InitialContextSeed(
                sourceKey, "parent-run-1", 3L, "p-tip", List.of(seededMsg), "summary", 1, T0);

        SessionSnapshot created = store.createSeededSession(
                childKey, "Seeded Child", Map.of("role", "reviewer"), seed, List.of(explicit));
        assertEquals(2L, created.version());
        assertNotNull(created.tipEntryId());

        StoredAttachment loaded = store.findAttachment(childKey, "seed-att-1").orElseThrow();
        assertEquals(explicit.reference(), loaded.reference());
        assertArrayEquals(pdfBytes, loaded.content());
        // Mutating the returned byte array must not corrupt stored state.
        byte[] mutated = loaded.content();
        mutated[0] ^= 0x55;
        assertArrayEquals(pdfBytes, store.findAttachment(childKey, "seed-att-1").orElseThrow().content());
        assertTrue(store.findAttachment(sourceKey, "seed-att-1").isEmpty());

        SessionReadView active = store.readActive(childKey);
        assertEquals(2, active.activeEntries().size());
        assertEquals(EntryType.MESSAGE, active.activeEntries().get(0).type());
        assertEquals(EntryType.CUSTOM, active.activeEntries().get(1).type());

        assertThrows(
                SessionConflictException.class,
                () -> store.createSeededSession(childKey, "Dup", Map.of(), seed, List.of(explicit)));
        assertThrows(
                JaException.class,
                () -> store.createSeededSession(
                        new SessionKey("tenant-b", "user-1", "cross-tenant-child"),
                        "Bad",
                        Map.of(),
                        seed,
                        List.of(explicit)));
    }

    /** Verifies start idempotency, fingerprint conflict detection, and activeRunId busy rejection. */
    @Test
    void startIdempotencyConflictAndActiveRunBusyCheck() {
        SessionKey key = new SessionKey("tenant-a", "user-1", "start-idem");
        RunKey run1 = RunKey.of(key, "run-1");
        RunKey run2 = RunKey.of(key, "run-2");
        store.create(key, "idem", Map.of());

        ExecutionFence f = liveFence("owner-1", 1L, 300);
        CommitResult first = startRun(run1, 0L, null, List.of(), f, "op-1", "fp-1");
        assertFalse(first.idempotentReplay());
        assertEquals("run-1", first.session().activeRunId());
        assertEquals(1L, first.session().version());

        // Same operationKey + same fingerprint replays even when session version already moved.
        CommitResult replay = startRun(run2, 0L, null, List.of(), f, "op-1", "fp-1");
        assertTrue(replay.idempotentReplay());
        assertTrue(replay.appendedEvents().isEmpty());
        assertEquals("run-1", replay.run().runId());

        // Same operationKey + different fingerprint fails with conflict.
        assertThrows(
                SessionConflictException.class,
                () -> startRun(run2, 0L, null, List.of(), f, "op-1", "fp-different"));

        // Distinct operationKey while run-1 holds the active slot fails with busy.
        assertThrows(
                SessionBusyException.class,
                () -> startRun(run2, first.session().version(), null, List.of(), f, "op-2", "fp-2"));
    }

    /** Verifies claim generation fencing, lease expiry, renew matching, and stale-owner rejection. */
    @Test
    void claimGenerationFencingLeaseExpiryAndRenew() {
        SessionKey key = new SessionKey("tenant-a", "user-1", "lease-session");
        RunKey runKey = RunKey.of(key, "run-lease");
        store.create(key, "lease", Map.of());

        ExecutionFence initialFence = liveFence("owner-1", 1L, 30);
        CommitResult started = startRun(runKey, 0L, null, List.of(), initialFence, "op-lease", "fp-lease");

        // Live unexpired lease cannot be stolen.
        Instant now = Instant.now();
        assertTrue(store.claim(runKey, "owner-2", now.minusSeconds(5), now.plusSeconds(60)).isEmpty());

        // Renew succeeds only for matching owner and generation.
        assertEquals(
                LeaseStatus.FENCE_LOST,
                store.renew(runKey, fence("owner-2", 1L, now.plusSeconds(60)), now.plusSeconds(90)).status());
        assertEquals(
                LeaseStatus.FENCE_LOST,
                store.renew(runKey, fence("owner-1", 99L, now.plusSeconds(60)), now.plusSeconds(90)).status());
        RenewResult renewed = store.renew(runKey, initialFence, now.plusSeconds(90));
        assertEquals(LeaseStatus.RENEWED, renewed.status());
        assertTrue(renewed.isOwned());
        assertFalse(renewed.isCancelRequested());

        // Still live at now+60s because lease was extended to now+90s.
        assertTrue(store.claim(runKey, "owner-2", now.plusSeconds(60), now.plusSeconds(120)).isEmpty());

        // At lease expiry (now+90s), owner-2 steals with incremented generation 2.
        Instant expectedLeaseUntil = now.plusSeconds(150).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        ExecutionFence reclaimed = store.claim(
                runKey, "owner-2", now.plusSeconds(90), expectedLeaseUntil).orElseThrow();
        assertEquals("owner-2", reclaimed.ownerId());
        assertEquals(2L, reclaimed.generation());
        assertEquals(expectedLeaseUntil, reclaimed.leaseUntil());

        // Stale owner-1 fence is rejected by commit.
        assertThrows(
                SessionConflictException.class,
                () -> store.commit(new RunCommit.AdvancePhase(
                        runKey,
                        started.run().revision(),
                        started.session().tipEntryId(),
                        initialFence,
                        ExecutionPhase.CALL_MODEL,
                        RunState.RUNNING,
                        checkpoint(runKey, 1L, ExecutionPhase.CALL_MODEL, started.session().tipEntryId(), null),
                        List.of(milestone("stale_attempt", null)))));

        // New owner-2 fence commits cleanly.
        CommitResult advanced = store.commit(new RunCommit.AdvancePhase(
                runKey,
                started.run().revision(),
                started.session().tipEntryId(),
                reclaimed,
                ExecutionPhase.CALL_MODEL,
                RunState.RUNNING,
                checkpoint(runKey, 1L, ExecutionPhase.CALL_MODEL, started.session().tipEntryId(), null),
                List.of(milestone("phase_advanced", null))));
        assertEquals(ExecutionPhase.CALL_MODEL, advanced.run().phase());
        assertEquals(RunState.RUNNING, advanced.run().state());
    }

    /** Verifies all nine sealed RunCommit variants end-to-end including tool batch closure and restart-safe resolution. */
    @Test
    void allNineRunCommitVariantsWorkAtomically() {
        SessionKey key = new SessionKey("tenant-a", "user-1", "all-commits");
        RunKey runKey = RunKey.of(key, "run-all");
        store.create(key, "all", Map.of());
        ExecutionFence f1 = liveFence("owner-1", 1L, 600);

        SessionEntry u1 = userEntry("u1", key, null, 1L, "start", T0);
        CommitResult s = startRun(runKey, 0L, null, List.of(u1), f1, "op-all", "fp-all");
        long rev = s.run().revision();
        String tip = "u1";

        // 1. AdvancePhase
        CommitResult r1 = store.commit(new RunCommit.AdvancePhase(
                runKey,
                rev,
                tip,
                f1,
                ExecutionPhase.CALL_MODEL,
                RunState.RUNNING,
                checkpoint(runKey, 1L, ExecutionPhase.CALL_MODEL, tip, null),
                List.of(milestone("advance_phase", null))));
        rev = r1.run().revision();

        // 2. CommitModelResponse
        SessionEntry a1 = assistantEntry("a1", key, tip, 2L, "calling tool", T0.plusSeconds(1));
        CommitResult r2 = store.commit(new RunCommit.CommitModelResponse(
                runKey,
                rev,
                tip,
                f1,
                EntryBatch.single(a1),
                RunState.RUNNING,
                ExecutionPhase.PREPARE_TOOLS,
                checkpoint(runKey, 2L, ExecutionPhase.PREPARE_TOOLS, "a1", "batch-1"),
                RunAccounting.ZERO.withConsumed(1, 0, Usage.ZERO),
                List.of(milestone("model_response", "a1"))));
        rev = r2.run().revision();
        tip = "a1";
        assertEquals(1, r2.run().accounting().modelCalls());

        // 3. OpenSuspension
        ToolIntent i0 = preparedIntent(runKey, "batch-1", 0, "tc-0", "refund", "ek-all-0");
        ToolIntent i1 = preparedIntent(runKey, "batch-1", 1, "tc-1", "notify", "ek-all-1");
        SuspensionBatch suspBatch = new SuspensionBatch(
                "batch-1",
                runKey,
                0L,
                SuspensionState.OPEN,
                List.of(
                        new SuspensionItem(
                                "item-0",
                                0,
                                i0.intentId(),
                                new ApprovalRequest("tc-0", "refund", JsonObject.builder().build(), "refund check"),
                                T0.plusSeconds(300),
                                ItemState.PENDING,
                                null,
                                null,
                                null,
                                null)),
                T0.plusSeconds(2),
                null);
        CommitResult r3 = store.commit(new RunCommit.PrepareToolBatch(
                runKey,
                rev,
                tip,
                f1,
                EntryBatch.of(List.of()),
                List.of(i0, i1),
                suspBatch, RunState.SUSPENDED, (checkpoint(runKey, 3L, ExecutionPhase.PREPARE_TOOLS, tip, "batch-1")).phase(),
                checkpoint(runKey, 3L, ExecutionPhase.PREPARE_TOOLS, tip, "batch-1"),
                List.of(milestone("suspension_opened", null))));
        rev = r3.run().revision();
        assertEquals(RunState.SUSPENDED, r3.run().state());
        assertNull(r3.run().fence());
        assertEquals(2, store.findIntents(runKey, "batch-1").size());
        assertEquals(2, store.findAllIntents(runKey).size());
        assertTrue(store.findOpen(runKey).isPresent());

        // Resolve suspension -> READY, then claim run with generation 2.
        SuspensionSubmitResult approved = store.submit(
                runKey,
                "batch-1",
                new SuspensionSubmission("item-0", 0L, "sub-0", "alice", new ApprovalAnswer(true, "approved")),
                T0.plusSeconds(5));
        assertTrue(approved.becameReady());
        ExecutionFence f2 = store.claim(runKey, "owner-2", T0.plusSeconds(6), Instant.now().plusSeconds(600)).orElseThrow();
        assertEquals(2L, f2.generation());

        // 4. RecordToolIntentRunning
        CommitResult r4 = store.commit(new RunCommit.RecordToolIntentRunning(
                runKey, rev, tip, f2, "batch-1", 0, 1, List.of(milestone("intent_running", null))));
        rev = r4.run().revision();
        assertEquals(ToolIntentState.RUNNING, store.findIntents(runKey, "batch-1").get(0).state());

        // 5. CommitToolIntentResult (transition intent 0 to OUTCOME_UNKNOWN to exercise ResolveUnknownOutcome)
        CommitResult r5 = store.commit(new RunCommit.CommitToolIntentResult(
                runKey,
                rev,
                tip,
                f2,
                "batch-1",
                0,
                ToolIntentState.OUTCOME_UNKNOWN,
                null,
                List.of(milestone("intent_unknown", null))));
        rev = r5.run().revision();
        assertEquals(ToolIntentState.OUTCOME_UNKNOWN, store.findIntents(runKey, "batch-1").get(0).state());

        // Put run into OUTCOME_UNKNOWN (clears live fence) to test restart-safe ResolveUnknownOutcome.
        CommitResult toUnknown = store.commit(new RunCommit.AdvancePhase(
                runKey,
                rev,
                tip,
                f2,
                ExecutionPhase.EXECUTE_TOOLS,
                RunState.OUTCOME_UNKNOWN,
                checkpoint(runKey, 4L, ExecutionPhase.EXECUTE_TOOLS, tip, "batch-1"),
                List.of(milestone("run_unknown", null))));
        rev = toUnknown.run().revision();
        assertNull(toUnknown.run().fence());

        // 6. ResolveUnknownOutcome (restart-safe with null persisted fence)
        ToolResult confirmedResult = ToolResult.text("refunded-ok");
        ToolIntent resolvedIntent0 = new ToolIntent(
                runKey,
                "batch-1",
                0,
                "tc-0",
                "refund",
                JsonObject.builder().build(),
                "fp-refund",
                ReplayPolicy.NEVER,
                "ek-all-0",
                ToolIntentState.SUCCEEDED,
                1,
                f2.generation(),
                confirmedResult,
                "operator-1",
                "verified ledger",
                T0.plusSeconds(10));
        OutcomeResolutionRequest resolution = new OutcomeResolutionRequest(
                runKey,
                "batch-1",
                0,
                rev,
                OutcomeDisposition.CONFIRM_SUCCEEDED,
                "operator-1",
                "verified ledger",
                "res-op-1",
                confirmedResult);
        ExecutionFence restartFence = fence("restart-caller", 0L, T0.plusSeconds(120));
        CommitResult r6 = store.commit(new RunCommit.ResolveUnknownOutcome(
                runKey,
                rev,
                tip,
                restartFence,
                resolution,
                resolvedIntent0,
                RunState.RUNNING,
                ExecutionPhase.EXECUTE_TOOLS,
                checkpoint(runKey, 5L, ExecutionPhase.EXECUTE_TOOLS, tip, "batch-1"),
                List.of(milestone("outcome_resolved", null))));
        rev = r6.run().revision();
        assertEquals(RunState.RUNNING, r6.run().state());
        assertEquals(ToolIntentState.SUCCEEDED, store.findIntents(runKey, "batch-1").get(0).state());

        // Re-claim run because ResolveUnknownOutcome preserved null fence while moving back to RUNNING.
        ExecutionFence f3 = store.claim(runKey, "owner-3", T0.plusSeconds(11), Instant.now().plusSeconds(600)).orElseThrow();
        assertEquals(3L, f3.generation());

        // Duplicate resolution replay with same operationKey and payload is idempotent; conflicting payload fails.
        CommitResult resReplay = store.commit(new RunCommit.ResolveUnknownOutcome(
                runKey,
                rev,
                tip,
                f3,
                resolution,
                resolvedIntent0,
                RunState.RUNNING,
                ExecutionPhase.EXECUTE_TOOLS,
                checkpoint(runKey, 5L, ExecutionPhase.EXECUTE_TOOLS, tip, "batch-1"),
                List.of()));
        assertTrue(resReplay.idempotentReplay());
        OutcomeResolutionRequest conflictingRes = new OutcomeResolutionRequest(
                runKey,
                "batch-1",
                0,
                rev,
                OutcomeDisposition.TERMINATE_RUN,
                "operator-2",
                "conflict",
                "res-op-1",
                null);
        long conflictRev = rev;
        String conflictTip = tip;
        assertThrows(
                SessionConflictException.class,
                () -> store.commit(new RunCommit.ResolveUnknownOutcome(
                        runKey,
                        conflictRev,
                        conflictTip,
                        f3,
                        conflictingRes,
                        resolvedIntent0,
                        RunState.FAILED,
                        ExecutionPhase.FINALIZE_RUN,
                        checkpoint(runKey, 6L, ExecutionPhase.FINALIZE_RUN, conflictTip, "batch-1"),
                        List.of())));

        // 7. CommitToolBatch (original order, consumes READY suspension batch)
        ToolIntent doneIntent1 = new ToolIntent(
                runKey,
                "batch-1",
                1,
                "tc-1",
                "notify",
                JsonObject.builder().build(),
                "fp-notify",
                ReplayPolicy.SAFE,
                "ek-all-1",
                ToolIntentState.FAILED,
                1,
                f3.generation(),
                ToolResult.error("smtp down"),
                null,
                null,
                T0.plusSeconds(12));
        SessionEntry tr0 = toolResultEntry("tr-0", key, "a1", 3L, "tc-0", "refund", "refunded-ok", false, T0.plusSeconds(12));
        SessionEntry tr1 = toolResultEntry("tr-1", key, "tr-0", 4L, "tc-1", "notify", "smtp down", true, T0.plusSeconds(12));

        // Out-of-order tool results must be rejected by BatchClosureValidator.
        SessionEntry trWrong0 = toolResultEntry("tr-w0", key, "a1", 3L, "tc-1", "notify", "smtp down", true, T0.plusSeconds(12));
        SessionEntry trWrong1 = toolResultEntry("tr-w1", key, "tr-w0", 4L, "tc-0", "refund", "refunded-ok", false, T0.plusSeconds(12));
        long revBeforeBatch = rev;
        String tipBeforeBatch = tip;
        assertThrows(
                JaException.class,
                () -> store.commit(new RunCommit.CommitToolBatch(
                        runKey,
                        revBeforeBatch,
                        tipBeforeBatch,
                        f3,
                        EntryBatch.of(List.of(trWrong0, trWrong1)),
                        List.of(resolvedIntent0, doneIntent1),
                        "batch-1",
                        ExecutionPhase.FINALIZE_TURN,
                        checkpoint(runKey, 6L, ExecutionPhase.FINALIZE_TURN, "tr-w1", null),
                        RunAccounting.ZERO.withConsumed(1, 2, Usage.ZERO),
                        List.of())));

        CommitResult r7 = store.commit(new RunCommit.CommitToolBatch(
                runKey,
                rev,
                tip,
                f3,
                EntryBatch.of(List.of(tr0, tr1)),
                List.of(resolvedIntent0, doneIntent1),
                "batch-1",
                ExecutionPhase.FINALIZE_TURN,
                checkpoint(runKey, 6L, ExecutionPhase.FINALIZE_TURN, "tr-1", null),
                RunAccounting.ZERO.withConsumed(1, 2, Usage.ZERO),
                List.of(milestone("tool_batch_committed", "tr-1"))));
        rev = r7.run().revision();
        tip = "tr-1";
        assertTrue(store.findOpen(runKey).isEmpty());
        assertEquals(SuspensionState.CONSUMED, store.findBatch(runKey, "batch-1").orElseThrow().state());

        // 8. CommitCompaction
        SessionEntry comp = SessionEntry.compaction(
                "comp-1",
                key.sessionId(),
                tip,
                5L,
                new CompactionPayload("tr-0", "summary-after-tools", 500L, 120L),
                T0.plusSeconds(13));
        CommitResult r8 = store.commit(new RunCommit.CommitCompaction(
                runKey,
                rev,
                tip,
                f3,
                EntryBatch.single(comp),
                checkpoint(runKey, 7L, ExecutionPhase.FINALIZE_TURN, "comp-1", null),
                RunAccounting.ZERO.withConsumed(1, 2, Usage.ZERO),
                List.of(milestone("compaction_committed", "comp-1"))));
        rev = r8.run().revision();
        tip = "comp-1";

        // 9. FinishRun
        SessionEntry finalAssistant = assistantEntry("a-final", key, tip, 6L, "all done", T0.plusSeconds(14));
        CommitResult r9 = store.commit(new RunCommit.FinishRun(
                runKey,
                rev,
                tip,
                f3,
                EntryBatch.single(finalAssistant),
                terminalCopy(r8.run(), RunState.COMPLETED, T0.plusSeconds(14)),
                null,
                null,
                JsonObject.builder().put("status", "ok").build(),
                List.of(milestone("run_completed", "a-final"))));
        assertEquals(RunState.COMPLETED, r9.run().state());
        assertEquals(ExecutionPhase.FINALIZE_RUN, r9.run().phase());
        assertNull(r9.checkpoint());
        assertTrue(store.findCheckpoint(runKey).isEmpty());
        assertNull(store.find(key).orElseThrow().activeRunId());
        assertEquals(1, store.listRuns(key).size());
        assertEquals(11L, store.highWatermark(runKey));
    }

    /** Verifies ResolveUnknownOutcome with TERMINATE_RUN clears checkpoint and frees activeRunId. */
    @Test
    void resolveUnknownOutcomeTerminateRunFreesSessionSlot() {
        SessionKey key = new SessionKey("tenant-a", "user-1", "unk-terminate");
        RunKey runKey = RunKey.of(key, "run-unk-term");
        store.create(key, "term", Map.of());
        ExecutionFence f1 = liveFence("owner-1", 1L, 300);
        CommitResult s0 = startRun(runKey, 0L, null, List.of(), f1, "op-ut", "fp-ut");
        CommitResult sCall = store.commit(new RunCommit.AdvancePhase(
                runKey, s0.run().revision(), null, f1,
                ExecutionPhase.CALL_MODEL, RunState.RUNNING,
                checkpoint(runKey, 1L, ExecutionPhase.CALL_MODEL, null, null), List.of()));
        CommitResult s = store.commit(new RunCommit.AdvancePhase(
                runKey, sCall.run().revision(), null, f1,
                ExecutionPhase.PREPARE_TOOLS, RunState.RUNNING,
                checkpoint(runKey, 2L, ExecutionPhase.PREPARE_TOOLS, null, null), List.of()));
        ToolIntent intent = preparedIntent(runKey, "b-ut", 0, "tc-ut", "charge", "ek-ut");
        SuspensionBatch batch = openApprovalBatch(runKey, "b-ut", "item-ut", "tc-ut", "charge", T0.plusSeconds(300));
        CommitResult opened = store.commit(new RunCommit.PrepareToolBatch(
                runKey,
                s.run().revision(),
                null,
                f1,
                EntryBatch.of(List.of()),
                List.of(intent),
                batch, RunState.SUSPENDED, ExecutionPhase.PREPARE_TOOLS,
                checkpoint(runKey, 3L, ExecutionPhase.PREPARE_TOOLS, null, "b-ut"),
                List.of()));
        store.submit(
                runKey,
                "b-ut",
                new SuspensionSubmission("item-ut", 0L, "sub-ut", "alice", new ApprovalAnswer(true, "go")),
                T0.plusSeconds(1));
        ExecutionFence f2 = store.claim(runKey, "owner-2", T0.plusSeconds(2), Instant.now().plusSeconds(300)).orElseThrow();
        CommitResult running = store.commit(new RunCommit.RecordToolIntentRunning(
                runKey, opened.run().revision(), null, f2, "b-ut", 0, 1, List.of()));
        CommitResult unkIntent = store.commit(new RunCommit.CommitToolIntentResult(
                runKey, running.run().revision(), null, f2, "b-ut", 0, ToolIntentState.OUTCOME_UNKNOWN, null, List.of()));
        CommitResult unkRun = store.commit(new RunCommit.AdvancePhase(
                runKey,
                unkIntent.run().revision(),
                null,
                f2,
                ExecutionPhase.EXECUTE_TOOLS,
                RunState.OUTCOME_UNKNOWN,
                checkpoint(runKey, 2L, ExecutionPhase.EXECUTE_TOOLS, null, "b-ut"),
                List.of()));

        ToolIntent failedIntent = new ToolIntent(
                runKey, "b-ut", 0, "tc-ut", "charge", JsonObject.builder().build(), "fp-charge",
                ReplayPolicy.NEVER, "ek-ut", ToolIntentState.FAILED, 1, f2.generation(),
                ToolResult.error("terminated"), "admin", "abort run", T0.plusSeconds(10));
        OutcomeResolutionRequest req = new OutcomeResolutionRequest(
                runKey, "b-ut", 0, unkRun.run().revision(), OutcomeDisposition.TERMINATE_RUN,
                "admin", "abort run", "res-term-1", null);
        CommitResult terminated = store.commit(new RunCommit.ResolveUnknownOutcome(
                runKey,
                unkRun.run().revision(),
                null,
                fence("restart-admin", 0L, T0.plusSeconds(120)),
                req,
                failedIntent,
                RunState.FAILED,
                ExecutionPhase.FINALIZE_RUN,
                checkpoint(runKey, 3L, ExecutionPhase.FINALIZE_RUN, null, "b-ut"),
                List.of(milestone("terminated_unknown", null))));

        assertEquals(RunState.FAILED, terminated.run().state());
        assertNull(terminated.checkpoint());
        assertTrue(store.findCheckpoint(runKey).isEmpty());
        assertNull(store.find(key).orElseThrow().activeRunId());
        store.delete(key);
        assertTrue(store.find(key).isEmpty());
    }

    /** Verifies findRecoverable keyset pagination and excludes live, OPEN-suspended, OUTCOME_UNKNOWN, and terminal runs. */
    @Test
    void findRecoverablePaginatesFairlyAndFiltersUnclaimableRuns() {
        String[] runIds = {"run-rec-1", "run-rec-2", "run-rec-3", "run-rec-4"};
        for (int index = 0; index < runIds.length; index++) {
            SessionKey key = new SessionKey("tenant-" + index, "user-1", "s-" + runIds[index]);
            RunKey rk = RunKey.of(key, runIds[index]);
            store.create(key, runIds[index], Map.of());
            // Expired lease at T0+10s
            startRun(rk, 0L, null, List.of(), fence("owner-dead", 1L, T0.plusSeconds(10)), "op-" + index, "fp-" + index);
        }

        // Unexpired lease at T0+120s must be excluded at T0+20s.
        SessionKey liveKey = new SessionKey("tenant-live", "user-1", "s-live");
        store.create(liveKey, "live", Map.of());
        startRun(RunKey.of(liveKey, "run-live"), 0L, null, List.of(), fence("owner-live", 1L, T0.plusSeconds(120)), "op-live", "fp-live");

        // OPEN suspension must be excluded.
        SessionKey suspKey = new SessionKey("tenant-susp", "user-1", "s-susp");
        RunKey suspRun = RunKey.of(suspKey, "run-susp-open");
        store.create(suspKey, "susp", Map.of());
        ExecutionFence sf = liveFence("owner-s", 1L, 300);
        CommitResult ss0 = startRun(suspRun, 0L, null, List.of(), sf, "op-so", "fp-so");
        CommitResult ssCall = store.commit(new RunCommit.AdvancePhase(
                suspRun, ss0.run().revision(), null, sf,
                ExecutionPhase.CALL_MODEL, RunState.RUNNING,
                checkpoint(suspRun, 1L, ExecutionPhase.CALL_MODEL, null, null), List.of()));
        CommitResult ss = store.commit(new RunCommit.AdvancePhase(
                suspRun, ssCall.run().revision(), null, sf,
                ExecutionPhase.PREPARE_TOOLS, RunState.RUNNING,
                checkpoint(suspRun, 2L, ExecutionPhase.PREPARE_TOOLS, null, null), List.of()));
        store.commit(new RunCommit.PrepareToolBatch(
                suspRun, ss.run().revision(), null, sf, EntryBatch.of(List.of()),
                List.of(preparedIntent(suspRun, "b-so", 0, "tc-so", "tool", "ek-so")),
                openApprovalBatch(suspRun, "b-so", "item-so", "tc-so", "tool", T0.plusSeconds(300)),
                RunState.SUSPENDED, ExecutionPhase.PREPARE_TOOLS,
                checkpoint(suspRun, 3L, ExecutionPhase.PREPARE_TOOLS, null, "b-so"),
                List.of()));

        Instant now = T0.plusSeconds(20);
        List<StoredRun> page1 = store.findRecoverable(now, 2, null);
        assertEquals(List.of("run-rec-1", "run-rec-2"), page1.stream().map(StoredRun::runId).toList());
        List<StoredRun> page2 = store.findRecoverable(now, 2, RecoveryCursor.of(page1.getLast()));
        assertEquals(List.of("run-rec-3", "run-rec-4"), page2.stream().map(StoredRun::runId).toList());
        assertTrue(store.findRecoverable(now, 2, RecoveryCursor.of(page2.getLast())).isEmpty());
        assertTrue(store.findRecoverable(now, 0, null).isEmpty());
        assertThrows(JaException.class, () -> store.findRecoverable(now, -1, null));
    }

    /** Verifies concurrent admitChildRun enforces maxConcurrentChildren atomically and isolates findChildren. */
    @Test
    void admitChildRunEnforcesConcurrentParentCapacity() throws Exception {
        SessionKey parentKey = new SessionKey("tenant-a", "user-1", "parent-cap");
        RunKey parentRun = RunKey.of(parentKey, "run-parent");
        store.create(parentKey, "parent", Map.of());
        startRun(parentRun, 0L, null, List.of(), liveFence("owner-p", 1L, 300), "op-parent", "fp-p");

        int attempts = 8;
        int maxConcurrent = 2;
        CountDownLatch ready = new CountDownLatch(attempts);
        CountDownLatch go = new CountDownLatch(1);
        List<Optional<CommitResult>> results = new ArrayList<>();

        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Optional<CommitResult>>> futures = new ArrayList<>();
            for (int index = 0; index < attempts; index++) {
                int idx = index;
                futures.add(pool.submit(() -> {
                    ChildRunAdmission admission = prepareChild(
                            parentRun, maxConcurrent, "child-sess-" + idx, "child-run-" + idx, "op-c-" + idx, "fp-c-" + idx);
                    ready.countDown();
                    await(go);
                    return store.admitChildRun(admission);
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            go.countDown();
            for (Future<Optional<CommitResult>> future : futures) {
                results.add(future.get(20, TimeUnit.SECONDS));
            }
        }

        long admitted = results.stream().filter(Optional::isPresent).count();
        assertEquals(maxConcurrent, admitted);
        assertEquals(maxConcurrent, store.findChildren(parentRun).size());
        // Cross-tenant/user lookup with same sessionId/runId sees zero children.
        assertTrue(store.findChildren(RunKey.of(new SessionKey("tenant-b", "user-1", "parent-cap"), "run-parent")).isEmpty());

        // Idempotent replay of an admitted child returns idempotentReplay=true even at capacity.
        ChildRunAdmission winner = results.stream()
                .filter(Optional::isPresent)
                .map(Optional::get)
                .findFirst()
                .map(c -> prepareChild(
                        parentRun,
                        maxConcurrent,
                        c.session().key().sessionId(),
                        c.run().runId(),
                        "op-c-" + c.run().runId().substring("child-run-".length()),
                        "fp-c-" + c.run().runId().substring("child-run-".length())))
                .orElseThrow();
        CommitResult replayed = store.admitChildRun(winner).orElseThrow();
        assertTrue(replayed.idempotentReplay());
        assertEquals(winner.childRunKey(), replayed.run().key());
    }

    /** Verifies SuspensionStore CAS, operationKey idempotency, all three request/answer kinds, and due expiry. */
    @Test
    void suspensionSubmitIdempotencyKindSymmetryAndDueExpiry() {
        SessionKey key = new SessionKey("tenant-a", "user-1", "susp-full");
        RunKey runKey = RunKey.of(key, "run-susp-full");
        store.create(key, "susp", Map.of());
        ExecutionFence f = liveFence("owner-1", 1L, 300);
        CommitResult started = startRun(runKey, 0L, null, List.of(), f, "op-sf", "fp-sf");

        ToolIntent i0 = preparedIntent(runKey, "b-mix", 0, "tc-0", "approve_me", "ek-sf-0");
        ToolIntent i1 = preparedIntent(runKey, "b-mix", 1, "tc-1", "ask_user", "ek-sf-1");
        ToolIntent i2 = preparedIntent(runKey, "b-mix", 2, "tc-2", "wait_subtasks", "ek-sf-2");
        RunKey childRef = RunKey.of(new SessionKey("tenant-a", "user-1", "c-ref"), "cr-1");

        SuspensionBatch batch = new SuspensionBatch(
                "b-mix",
                runKey,
                0L,
                SuspensionState.OPEN,
                List.of(
                        new SuspensionItem(
                                "item-a", 0, i0.intentId(),
                                new ApprovalRequest("tc-0", "approve_me", JsonObject.builder().build(), "check"),
                                T0.plusSeconds(10), ItemState.PENDING, null, null, null, null),
                        new SuspensionItem(
                                "item-b", 1, i1.intentId(),
                                new InputRequest("Reason", "Provide reason", JsonObject.builder().put("type", "object").build()),
                                T0.plusSeconds(20), ItemState.PENDING, null, null, null, null),
                        new SuspensionItem(
                                "item-c", 2, i2.intentId(),
                                new ChildWaitRequest(List.of(childRef), true, T0.plusSeconds(30)),
                                T0.plusSeconds(30), ItemState.PENDING, null, null, null, null)),
                T0,
                null);
        CommitResult startedCall = store.commit(new RunCommit.AdvancePhase(
                runKey, started.run().revision(), null, f,
                ExecutionPhase.CALL_MODEL, RunState.RUNNING,
                checkpoint(runKey, 1L, ExecutionPhase.CALL_MODEL, null, null), List.of()));
        CommitResult startedPrep = store.commit(new RunCommit.AdvancePhase(
                runKey, startedCall.run().revision(), null, f,
                ExecutionPhase.PREPARE_TOOLS, RunState.RUNNING,
                checkpoint(runKey, 2L, ExecutionPhase.PREPARE_TOOLS, null, null), List.of()));
        store.commit(new RunCommit.PrepareToolBatch(
                runKey, startedPrep.run().revision(), null, f, EntryBatch.of(List.of()),
                List.of(i0, i1, i2), batch, RunState.SUSPENDED, ExecutionPhase.PREPARE_TOOLS,
                checkpoint(runKey, 3L, ExecutionPhase.PREPARE_TOOLS, null, "b-mix"),
                List.of()));

        // Wrong answer kind rejected.
        assertThrows(
                JaException.class,
                () -> store.submit(
                        runKey,
                        "b-mix",
                        new SuspensionSubmission("item-a", 0L, "op-bad-kind", "alice", new InputSubmission(JsonObject.builder().build())),
                        T0.plusSeconds(1)));

        // Premature expiry by system:expiry rejected.
        assertThrows(
                JaException.class,
                () -> store.submit(
                        runKey,
                        "b-mix",
                        new SuspensionSubmission("item-a", 0L, "op-early-exp", SYSTEM_EXPIRY_ACTOR, new ApprovalAnswer(false, "early")),
                        T0.plusSeconds(5)));

        // findDue returns overdue items paired with runKey and batchId in itemId cursor order.
        List<DueSuspension> dueAt15 = store.findDue(T0.plusSeconds(15), 10, null);
        assertEquals(1, dueAt15.size());
        assertEquals(runKey, dueAt15.getFirst().runKey());
        assertEquals("b-mix", dueAt15.getFirst().batchId());
        assertEquals("item-a", dueAt15.getFirst().itemId());

        List<DueSuspension> dueAt35Page1 = store.findDue(T0.plusSeconds(35), 2, null);
        assertEquals(List.of("item-a", "item-b"), dueAt35Page1.stream().map(DueSuspension::itemId).toList());
        List<DueSuspension> dueAt35Page2 = store.findDue(
                T0.plusSeconds(35), 2, DueSuspensionCursor.of(dueAt35Page1.getLast()));
        assertEquals(List.of("item-c"), dueAt35Page2.stream().map(DueSuspension::itemId).toList());

        // Regular actor cannot submit after expiry.
        assertThrows(
                JaException.class,
                () -> store.submit(
                        runKey,
                        "b-mix",
                        new SuspensionSubmission("item-a", 0L, "op-late", "alice", new ApprovalAnswer(true, "late")),
                        T0.plusSeconds(15)));

        // System expiry transitions item-a to EXPIRED.
        SuspensionSubmitResult expired = store.submit(
                runKey,
                "b-mix",
                new SuspensionSubmission("item-a", 0L, "op-exp-a", SYSTEM_EXPIRY_ACTOR, new ApprovalAnswer(false, "expired")),
                T0.plusSeconds(15));
        assertEquals(ItemState.EXPIRED, expired.item().state());
        assertEquals(1L, expired.batch().revision());
        assertEquals(SuspensionState.OPEN, expired.batch().state());
        assertFalse(expired.becameReady());

        // Stale revision rejected.
        assertThrows(
                JaException.class,
                () -> store.submit(
                        runKey,
                        "b-mix",
                        new SuspensionSubmission("item-b", 0L, "op-stale-rev", "alice", new InputSubmission(JsonObject.builder().build())),
                        T0.plusSeconds(15)));

        // Submit InputSubmission for item-b with idempotent replay and conflicting payload rejection.
        SuspensionSubmission inputSub = new SuspensionSubmission(
                "item-b", 1L, "op-in-b", "alice",
                new InputSubmission(JsonObject.builder().put("reason", "damaged").build()));
        SuspensionSubmitResult inputRes = store.submit(runKey, "b-mix", inputSub, T0.plusSeconds(15));
        assertEquals(ItemState.ANSWERED, inputRes.item().state());
        assertEquals(2L, inputRes.batch().revision());
        assertFalse(inputRes.idempotentReplay());
        assertFalse(inputRes.becameReady());

        SuspensionSubmitResult inputReplay = store.submit(runKey, "b-mix", inputSub, T0.plusSeconds(16));
        assertTrue(inputReplay.idempotentReplay());
        assertEquals(2L, inputReplay.batch().revision());

        assertThrows(
                JaException.class,
                () -> store.submit(
                        runKey,
                        "b-mix",
                        new SuspensionSubmission(
                                "item-b", 1L, "op-in-b", "bob",
                                new InputSubmission(JsonObject.builder().put("reason", "tampered").build())),
                        T0.plusSeconds(16)));

        // Final ChildWaitResult transitions batch OPEN -> READY.
        SuspensionSubmitResult childRes = store.submit(
                runKey,
                "b-mix",
                new SuspensionSubmission(
                        "item-c", 2L, "op-cw-c", "system:subrun",
                        new ChildWaitResult(List.of(new ChildOutcomeSummary(childRef, RunState.COMPLETED, "ok", null, null)), false)),
                T0.plusSeconds(16));
        assertEquals(ItemState.ANSWERED, childRes.item().state());
        assertTrue(childRes.becameReady());
        assertEquals(SuspensionState.READY, childRes.batch().state());
        assertEquals(3L, childRes.batch().revision());
        assertNotNull(childRes.batch().readyAt());
    }

    /** Verifies RunEventJournal assigns monotonic 1-based cursors and supports readAfter, watermark, and snapshot. */
    @Test
    void runEventJournalMonotonicCursorsAndSnapshot() {
        SessionKey key = new SessionKey("tenant-a", "user-1", "journal-session");
        RunKey runKey = RunKey.of(key, "run-j");
        assertEquals(0L, store.highWatermark(runKey));
        assertTrue(store.readAfter(runKey, 0L, 10).isEmpty());
        assertTrue(store.snapshot(runKey).isEmpty());
        assertThrows(JaException.class, () -> store.readAfter(runKey, -1L, 10));
        assertThrows(JaException.class, () -> store.readAfter(runKey, 0L, -1));

        store.create(key, "journal", Map.of());
        ExecutionFence f = liveFence("owner-1", 1L, 300);
        CommitResult s = startRun(runKey, 0L, null, List.of(), f, "op-j", "fp-j");
        assertEquals(1L, s.journalHighWatermark());
        assertEquals(1L, store.highWatermark(runKey));
        assertEquals(List.of(1L), s.appendedEvents().stream().map(JournalEvent::cursor).toList());
        assertEquals(List.of("run_started"), s.appendedEvents().stream().map(JournalEvent::eventType).toList());

        CommitResult c1 = store.commit(new RunCommit.AdvancePhase(
                runKey,
                s.run().revision(),
                null,
                f,
                ExecutionPhase.CALL_MODEL,
                RunState.RUNNING,
                checkpoint(runKey, 1L, ExecutionPhase.CALL_MODEL, null, null),
                List.of(milestone("m1", null), milestone("m2", null))));
        assertEquals(3L, c1.journalHighWatermark());
        assertEquals(3L, store.highWatermark(runKey));
        assertEquals(List.of(2L, 3L), c1.appendedEvents().stream().map(JournalEvent::cursor).toList());
        assertEquals(List.of("m1", "m2"), c1.appendedEvents().stream().map(JournalEvent::eventType).toList());

        List<JournalEvent> firstTwo = store.readAfter(runKey, 0L, 2);
        assertEquals(List.of(1L, 2L), firstTwo.stream().map(JournalEvent::cursor).toList());
        assertEquals(List.of("run_started", "m1"), firstTwo.stream().map(JournalEvent::eventType).toList());

        List<JournalEvent> rest = store.readAfter(runKey, 2L, 5);
        assertEquals(List.of(3L), rest.stream().map(JournalEvent::cursor).toList());
        assertEquals("m2", rest.getFirst().eventType());
        assertTrue(store.readAfter(runKey, 3L, 5).isEmpty());
        assertEquals(RunState.RUNNING, store.snapshot(runKey).orElseThrow().state());
    }

    /** Verifies SessionMaintenanceStore pagination across tenants, archive guards, and purge guards. */
    @Test
    void maintenancePaginationArchiveAndPurgeGuards() {
        SessionKey a1 = new SessionKey("tenant-a", "user-1", "s1");
        SessionKey a2 = new SessionKey("tenant-a", "user-1", "s2");
        SessionKey b1 = new SessionKey("tenant-b", "user-2", "s1");
        SessionKey active = new SessionKey("tenant-a", "user-2", "s-active");
        store.create(a1, "a1", Map.of());
        store.create(a2, "a2", Map.of());
        store.create(b1, "b1", Map.of());
        store.create(active, "active", Map.of());
        startRun(RunKey.of(active, "r-act"), 0L, null, List.of(), liveFence("o", 1L, 300), "op-act", "fp-act");

        assertEquals(2, store.listSessions("tenant-a", "user-1", 10, 0).size());
        assertEquals(1, store.listSessions("tenant-a", "user-1", 1, 0).size());
        assertEquals(1, store.listSessions("tenant-a", "user-1", 1, 1).size());
        assertTrue(store.listSessions("tenant-a", "user-1", 1, 2).isEmpty());
        assertEquals(1, store.listSessions("tenant-b", "user-2", 10, 0).size());

        List<SessionSnapshot> allPage1 = store.listAllSessions(2, 0);
        List<SessionSnapshot> allPage2 = store.listAllSessions(2, 2);
        assertEquals(2, allPage1.size());
        assertEquals(2, allPage2.size());
        assertTrue(store.listAllSessions(0, 0).isEmpty());
        assertThrows(JaException.class, () -> store.listAllSessions(-1, 0));
        assertThrows(JaException.class, () -> store.listSessions("tenant-a", "user-1", 1, -1));

        // Archive and purge refuse active session.
        assertThrows(SessionBusyException.class, () -> store.archive(active, T0.plusSeconds(10)));
        assertThrows(SessionBusyException.class, () -> store.purge(active));

        // Archive idle session is idempotent and prevents starting new runs, while purge removes it.
        SessionSnapshot archived = store.archive(a1, T0.plusSeconds(10));
        assertEquals(T0.plusSeconds(10), archived.archivedAt());
        assertEquals(archived, store.archive(a1, T0.plusSeconds(20)));
        assertThrows(
                JaException.class,
                () -> startRun(RunKey.of(a1, "r-blocked"), archived.version(), null, List.of(),
                        fence("o", 1L, T0.plusSeconds(60)), "op-blk", "fp-blk"));

        store.purge(a1);
        assertTrue(store.find(a1).isEmpty());
        assertEquals(3, store.listAllSessions(10, 0).size());
    }

    /** Starts a run with standard fixtures and one initial milestone journal event. */
    private CommitResult startRun(
            RunKey runKey,
            long expectedVersion,
            String expectedTip,
            List<SessionEntry> initialEntries,
            ExecutionFence fence,
            String operationKey,
            String fingerprint) {
        RunProfileSnapshot profile = profileSnapshot(runKey.sessionKey());
        String firstEntryId = initialEntries.isEmpty() ? null : initialEntries.getFirst().id();
        String tip = initialEntries.isEmpty() ? expectedTip : initialEntries.getLast().id();
        StoredRun run = new StoredRun(
                runKey,
                RunState.RUNNING,
                ExecutionPhase.PREPARE_TURN,
                0L,
                fence,
                firstEntryId,
                null,
                profile,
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
        RunCheckpoint cp = checkpoint(runKey, 0L, ExecutionPhase.PREPARE_TURN, tip, null);
        return store.start(new StartRunCommand(
                runKey.sessionKey(),
                expectedVersion,
                expectedTip,
                EntryBatch.of(initialEntries),
                run,
                cp,
                operationKey,
                fingerprint,
                fence,
                List.of(milestone("run_started", firstEntryId))));
    }

    /** Builds a child-run admission aggregate referencing the supplied parent run. */
    private static ChildRunAdmission prepareChild(
            RunKey parentRun,
            int maxConcurrent,
            String childSessionId,
            String childRunId,
            String operationKey,
            String fingerprint) {
        SessionKey childKey = new SessionKey(parentRun.tenantId(), parentRun.userId(), childSessionId);
        RunKey childRunKey = RunKey.of(childKey, childRunId);
        ExecutionFence childFence = liveFence("child-owner", 1L, 300);
        InitialContextSeed seed = new InitialContextSeed(
                parentRun.sessionKey(), parentRun.runId(), 1L, null, List.of(UserMessage.text("parent ctx")), "bg", 1, T0);
        StoredRun initialRun = new StoredRun(
                childRunKey,
                RunState.RUNNING,
                ExecutionPhase.PREPARE_TURN,
                0L,
                childFence,
                null,
                null,
                profileSnapshot(childKey),
                RunAccounting.ZERO,
                null,
                null,
                parentRun.sessionId(),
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
                maxConcurrent,
                childKey,
                "Child " + childRunId,
                Map.of(),
                seed,
                List.of(),
                List.of(UserMessage.text("child task")),
                initialRun,
                tip -> checkpoint(childRunKey, 0L, ExecutionPhase.PREPARE_TURN, tip, null),
                operationKey,
                fingerprint,
                childFence,
                List.of(milestone("child_started", null)),
                T0,
                ChildRunAdmission::decodeBase64);
    }

    /** Creates a deterministic profile snapshot scoped to one session key. */
    static RunProfileSnapshot profileSnapshot(SessionKey key) {
        RunProfile profile = RunProfile.defaults("test-profile", ModelRef.mock("mock-model"));
        return RunProfileSnapshot.fromProfile(profile, "1.0", "fp-profile-1", key);
    }

    /** Creates a checkpoint value with standard empty turn, output, and queue state. */
    static RunCheckpoint checkpoint(
            RunKey runKey, long revision, ExecutionPhase phase, String expectedTip, String batchId) {
        return new RunCheckpoint(
                runKey,
                revision,
                phase,
                0,
                expectedTip,
                null,
                batchId,
                profileSnapshot(runKey.sessionKey()),
                TurnSnapshot.initial(0),
                RunAccounting.ZERO,
                OutputProgress.none(),
                PendingQueues.empty());
    }

    /** Creates a prepared ToolIntent with an empty JSON arguments object. */
    static ToolIntent preparedIntent(
            RunKey runKey, String batchId, int callIndex, String toolCallId, String toolName, String executionKey) {
        return new ToolIntent(
                runKey,
                batchId,
                callIndex,
                toolCallId,
                toolName,
                JsonObject.builder().build(),
                "fp-" + toolName,
                ReplayPolicy.NEVER,
                executionKey,
                ToolIntentState.PREPARED,
                0,
                1L,
                null,
                null,
                null,
                T0);
    }

    /** Creates an OPEN single-item approval suspension batch. */
    static SuspensionBatch openApprovalBatch(
            RunKey runKey, String batchId, String itemId, String toolCallId, String toolName, Instant expiresAt) {
        return new SuspensionBatch(
                batchId,
                runKey,
                0L,
                SuspensionState.OPEN,
                List.of(new SuspensionItem(
                        itemId,
                        0,
                        batchId + ":0",
                        new ApprovalRequest(toolCallId, toolName, JsonObject.builder().build(), "approval needed"),
                        expiresAt,
                        ItemState.PENDING,
                        null,
                        null,
                        null,
                        null)),
                T0,
                null);
    }

    /** Creates a copy of a stored run marked with the requested terminal state. */
    static StoredRun terminalCopy(StoredRun base, RunState state, Instant completedAt) {
        return new StoredRun(
                base.key(),
                state,
                ExecutionPhase.FINALIZE_RUN,
                Math.addExact(base.revision(), 1L),
                null,
                base.firstEntryId(),
                base.finalEntryId(),
                base.profile(),
                base.accounting(),
                base.outputContractId(),
                base.outputContractFingerprint(),
                base.parentSessionId(),
                base.parentRunId(),
                base.subrunDepth(),
                base.errorCode(),
                base.errorMessage(),
                base.terminalResultJson(),
                base.createdAt(),
                completedAt,
                completedAt);
    }

    /** Creates a user message entry using the canonical message codec. */
    static SessionEntry userEntry(
            String id, SessionKey key, String parentId, long revision, String text, Instant at) {
        return SessionEntry.message(id, key.sessionId(), parentId, revision, new UserMessage(List.of(TextContent.of(text)), at), at);
    }

    /** Creates an assistant message entry using the canonical message codec. */
    static SessionEntry assistantEntry(
            String id, SessionKey key, String parentId, long revision, String text, Instant at) {
        AssistantMessage msg = new AssistantMessage(
                List.of(TextContent.of(text)),
                "mock",
                "mock",
                "mock-model",
                "resp-" + id,
                Usage.ZERO,
                StopReason.STOP,
                null,
                at,
                Duration.ZERO);
        return SessionEntry.message(id, key.sessionId(), parentId, revision, msg, at);
    }

    /** Creates a tool-result message entry matching BatchClosureValidator JSON format. */
    static SessionEntry toolResultEntry(
            String id,
            SessionKey key,
            String parentId,
            long revision,
            String toolCallId,
            String toolName,
            String text,
            boolean isError,
            Instant at) {
        ToolResultMessage msg = new ToolResultMessage(
                toolCallId, toolName, List.of(TextContent.of(text)), isError, at, Duration.ZERO);
        return new SessionEntry(id, key.sessionId(), parentId, revision, EntryType.MESSAGE, MessageCodec.toJson(msg), at);
    }

    /** Creates a validated StoredAttachment with computed SHA-256 digest. */
    static StoredAttachment attachment(
            String id, MediaModality modality, String mimeType, String fileName, byte[] payload) {
        AttachmentRef ref = new AttachmentRef(id, modality, mimeType, fileName, payload.length, sha256Hex(payload));
        return new StoredAttachment(ref, payload);
    }

    /** Verifies expired leases are rejected on both commit and renew. */
    @Test
    void expiredFenceRejectedOnCommitAndRenew() {
        SessionKey key = new SessionKey("tenant-a", "user-1", "exp-fence");
        RunKey runKey = RunKey.of(key, "run-exp");
        store.create(key, "exp", Map.of());
        ExecutionFence expired = fence("owner-1", 1L, Instant.now().minusSeconds(10));
        CommitResult started = startRun(runKey, 0L, null, List.of(), expired, "op-exp", "fp-exp");

        assertEquals(
                LeaseStatus.FENCE_LOST,
                store.renew(runKey, expired, Instant.now().plusSeconds(60)).status());
        assertThrows(
                SessionConflictException.class,
                () -> store.commit(new RunCommit.AdvancePhase(
                        runKey, started.run().revision(), null, expired,
                        ExecutionPhase.CALL_MODEL, RunState.RUNNING,
                        checkpoint(runKey, 1L, ExecutionPhase.CALL_MODEL, null, null),
                        List.of())));
    }

    /** Verifies resolution operation lookup via prefix and rejection of non-OUTCOME_UNKNOWN resolution. */
    @Test
    void findOperationResolutionPrefixAndRejectNonUnknownResolution() {
        SessionKey key = new SessionKey("tenant-a", "user-1", "res-prefix");
        RunKey runKey = RunKey.of(key, "run-rp");
        store.create(key, "rp", Map.of());
        ExecutionFence f = liveFence("owner-1", 1L, 300);
        CommitResult s = startRun(runKey, 0L, null, List.of(), f, "op-rp", "fp-rp");
        CommitResult m0 = store.commit(new RunCommit.AdvancePhase(
                runKey, s.run().revision(), null, f,
                ExecutionPhase.CALL_MODEL, RunState.RUNNING,
                checkpoint(runKey, 1L, ExecutionPhase.CALL_MODEL, null, null), List.of()));
        CommitResult m = store.commit(new RunCommit.AdvancePhase(
                runKey, m0.run().revision(), null, f,
                ExecutionPhase.PREPARE_TOOLS, RunState.RUNNING,
                checkpoint(runKey, 2L, ExecutionPhase.PREPARE_TOOLS, null, null), List.of()));
        ToolIntent i0 = preparedIntent(runKey, "b-rp", 0, "tc-rp", "refund", "ek-rp-0");
        CommitResult prep = store.commit(new RunCommit.PrepareToolBatch(
                runKey, m.run().revision(), null, f, EntryBatch.of(List.of()),
                List.of(i0), null, RunState.RUNNING, ExecutionPhase.EXECUTE_TOOLS,
                checkpoint(runKey, 3L, ExecutionPhase.EXECUTE_TOOLS, null, "b-rp"), List.of()));

        ToolResult confirmed = ToolResult.text("done");
        OutcomeResolutionRequest req = new OutcomeResolutionRequest(
                runKey, "b-rp", 0, prep.run().revision(),
                OutcomeDisposition.CONFIRM_SUCCEEDED, "auditor", "checked", "op-rp-res", confirmed);
        ToolIntent resolvedCopy = new ToolIntent(
                runKey, "b-rp", 0, "tc-rp", "refund", JsonObject.empty(), "fp-refund",
                ReplayPolicy.NEVER, "ek-rp-0", ToolIntentState.SUCCEEDED, 1, f.generation(),
                confirmed, "auditor", "checked", T0);

        // Non-OUTCOME_UNKNOWN must fail without writing operation or mutating intent.
        assertThrows(
                JaException.class,
                () -> store.commit(new RunCommit.ResolveUnknownOutcome(
                        runKey, prep.run().revision(), null, f, req, resolvedCopy,
                        RunState.RUNNING, ExecutionPhase.EXECUTE_TOOLS,
                        checkpoint(runKey, 3L, ExecutionPhase.EXECUTE_TOOLS, null, "b-rp"), List.of())));
        assertTrue(store.findOperation(
                key, RunTransitionRules.RESOLUTION_OPERATION_PREFIX + "op-rp-res").isEmpty());
        assertEquals(ToolIntentState.PREPARED, store.findIntents(runKey, "b-rp").getFirst().state());

        CommitResult running = store.commit(new RunCommit.RecordToolIntentRunning(
                runKey, prep.run().revision(), null, f, "b-rp", 0, 1, List.of()));
        CommitResult unkIntent = store.commit(new RunCommit.CommitToolIntentResult(
                runKey, running.run().revision(), null, f, "b-rp", 0,
                ToolIntentState.OUTCOME_UNKNOWN, null, List.of()));
        CommitResult unkRun = store.commit(new RunCommit.AdvancePhase(
                runKey, unkIntent.run().revision(), null, f,
                ExecutionPhase.EXECUTE_TOOLS, RunState.OUTCOME_UNKNOWN,
                checkpoint(runKey, 5L, ExecutionPhase.EXECUTE_TOOLS, null, "b-rp"), List.of()));
        OutcomeResolutionRequest okReq = new OutcomeResolutionRequest(
                runKey, "b-rp", 0, unkRun.run().revision(),
                OutcomeDisposition.CONFIRM_SUCCEEDED, "auditor", "checked", "op-rp-res", confirmed);
        store.commit(new RunCommit.ResolveUnknownOutcome(
                runKey, unkRun.run().revision(), null, f, okReq, resolvedCopy,
                RunState.RUNNING, ExecutionPhase.EXECUTE_TOOLS,
                checkpoint(runKey, 6L, ExecutionPhase.EXECUTE_TOOLS, null, "b-rp"), List.of()));

        Optional<StoredOperation> found = store.findOperation(
                key, RunTransitionRules.RESOLUTION_OPERATION_PREFIX + "op-rp-res");
        assertTrue(found.isPresent());
        assertEquals(RunTransitionRules.resolutionFingerprint(okReq), found.get().requestFingerprint());
        assertEquals("run-rp", found.get().runId());
    }

    /** Verifies composite cursor pagination does not skip colliding local runId/itemId across tenants. */
    @Test
    void compositeCursorPaginationHandlesCollidingLocalIdsAcrossTenants() {
        List<SessionKey> keys = List.of(
                new SessionKey("tenant-a", "user-1", "s1"),
                new SessionKey("tenant-a", "user-1", "s2"),
                new SessionKey("tenant-a", "user-2", "s1"),
                new SessionKey("tenant-b", "user-1", "s1"));
        Instant now = T0.plusSeconds(60);
        for (int index = 0; index < keys.size(); index++) {
            SessionKey key = keys.get(index);
            RunKey rk = RunKey.of(key, "shared-run-id");
            store.create(key, "c-" + index, Map.of());
            ExecutionFence expired = fence("dead", 1L, T0.plusSeconds(10));
            startRun(rk, 0L, null, List.of(), expired, "op-col-" + index, "fp-col-" + index);
        }

        List<RunKey> collectedRuns = new ArrayList<>();
        RecoveryCursor recCursor = null;
        while (true) {
            List<StoredRun> page = store.findRecoverable(now, 1, recCursor);
            if (page.isEmpty()) {
                break;
            }
            collectedRuns.add(page.getFirst().key());
            recCursor = RecoveryCursor.of(page.getFirst());
        }
        assertEquals(keys.stream().map(k -> RunKey.of(k, "shared-run-id")).toList(), collectedRuns);

        // Colliding local itemId across tenants/users/sessions
        for (int index = 0; index < keys.size(); index++) {
            SessionKey key = keys.get(index);
            SessionKey dueSession = new SessionKey(key.tenantId(), key.userId(), key.sessionId() + "-due");
            RunKey dueRun = RunKey.of(dueSession, "due-shared");
            store.create(dueSession, "d-" + index, Map.of());
            ExecutionFence f = liveFence("owner", 1L, 300);
            CommitResult s0 = startRun(dueRun, 0L, null, List.of(), f, "op-d-" + index, "fp-d-" + index);
            CommitResult s1 = store.commit(new RunCommit.AdvancePhase(
                    dueRun, s0.run().revision(), null, f,
                    ExecutionPhase.CALL_MODEL, RunState.RUNNING,
                    checkpoint(dueRun, 1L, ExecutionPhase.CALL_MODEL, null, null), List.of()));
            CommitResult s2 = store.commit(new RunCommit.AdvancePhase(
                    dueRun, s1.run().revision(), null, f,
                    ExecutionPhase.PREPARE_TOOLS, RunState.RUNNING,
                    checkpoint(dueRun, 2L, ExecutionPhase.PREPARE_TOOLS, null, null), List.of()));
            store.commit(new RunCommit.PrepareToolBatch(
                    dueRun, s2.run().revision(), null, f, EntryBatch.of(List.of()),
                    List.of(preparedIntent(dueRun, "b-due", 0, "tc-due", "approve", "ek-d-" + index)),
                    openApprovalBatch(dueRun, "b-due", "shared-item-id", "tc-due", "approve", T0.plusSeconds(10)),
                    RunState.SUSPENDED, ExecutionPhase.PREPARE_TOOLS,
                    checkpoint(dueRun, 3L, ExecutionPhase.PREPARE_TOOLS, null, "b-due"),
                    List.of()));
        }

        List<RunKey> collectedDueRuns = new ArrayList<>();
        DueSuspensionCursor dueCursor = null;
        while (true) {
            List<DueSuspension> page = store.findDue(now, 1, dueCursor);
            if (page.isEmpty()) {
                break;
            }
            collectedDueRuns.add(page.getFirst().runKey());
            dueCursor = DueSuspensionCursor.of(page.getFirst());
        }
        assertEquals(keys.size(), collectedDueRuns.size());
        assertEquals(
                keys.stream()
                        .map(k -> RunKey.of(new SessionKey(k.tenantId(), k.userId(), k.sessionId() + "-due"), "due-shared"))
                        .toList(),
                collectedDueRuns);
    }

    /** Verifies requestCancel monotonicity, lease renewal under cancel, tool start blocking, and running commit allowance. */
    @Test
    void requestCancelMonotonicRenewAndToolIntentGuards() {
        SessionKey key = new SessionKey("tenant-a", "user-1", "cancel-flow");
        RunKey runKey = RunKey.of(key, "run-cf");
        store.create(key, "cf", Map.of());
        ExecutionFence f = liveFence("worker-a", 1L, 300);
        CommitResult s0 = startRun(runKey, 0L, null, List.of(), f, "op-cf", "fp-cf");
        CommitResult s1 = store.commit(new RunCommit.AdvancePhase(
                runKey, s0.run().revision(), null, f,
                ExecutionPhase.CALL_MODEL, RunState.RUNNING,
                checkpoint(runKey, 1L, ExecutionPhase.CALL_MODEL, null, null), List.of()));
        CommitResult s2 = store.commit(new RunCommit.AdvancePhase(
                runKey, s1.run().revision(), null, f,
                ExecutionPhase.PREPARE_TOOLS, RunState.RUNNING,
                checkpoint(runKey, 2L, ExecutionPhase.PREPARE_TOOLS, null, null), List.of()));

        ToolOrigin mcpOrigin = ToolOrigin.mcp("billing-srv", "refund_payment");
        ToolIntent runningNonSafe = new ToolIntent(
                runKey, "b-cf", 0, "tc-0", "billing_refund", JsonObject.empty(), "fp-0",
                ReplayPolicy.NEVER, "ek-cf-0", ToolIntentState.PREPARED, 0, 1L,
                null, null, null, T0, mcpOrigin);
        ToolIntent preparedSecond = new ToolIntent(
                runKey, "b-cf", 1, "tc-1", "billing_notify", JsonObject.empty(), "fp-1",
                ReplayPolicy.NEVER, "ek-cf-1", ToolIntentState.PREPARED, 0, 1L,
                null, null, null, T0, ToolOrigin.extension("notify-ext"));
        CommitResult prep = store.commit(new RunCommit.PrepareToolBatch(
                runKey, s2.run().revision(), null, f, EntryBatch.of(List.of()),
                List.of(runningNonSafe, preparedSecond), null, RunState.RUNNING, ExecutionPhase.EXECUTE_TOOLS,
                checkpoint(runKey, 3L, ExecutionPhase.EXECUTE_TOOLS, null, "b-cf"), List.of()));
        // Start intent 0 before cancellation arrives.
        CommitResult started0 = store.commit(new RunCommit.RecordToolIntentRunning(
                runKey, prep.run().revision(), null, f, "b-cf", 0, 1, List.of()));
        assertEquals(mcpOrigin, store.findIntents(runKey, "b-cf").get(0).origin());

        // First requestCancel records monotonic intent without mutating owner, generation, or revision.
        long revBeforeCancel = started0.run().revision();
        CancelResult firstCancel = store.requestCancel(
                new CancelRequest(runKey, "cancel-op-1", "alice", "user stop"));
        assertTrue(firstCancel.newlyRequested());
        assertFalse(firstCancel.terminal());
        assertEquals(RunState.RUNNING, firstCancel.state());
        StoredRun afterCancel = store.findRun(runKey).orElseThrow();
        assertEquals(revBeforeCancel, afterCancel.revision());
        assertEquals(f.ownerId(), afterCancel.fence().ownerId());
        assertEquals(f.generation(), afterCancel.fence().generation());
        CancellationIntent originalIntent = afterCancel.cancellation();
        assertNotNull(originalIntent);
        assertEquals("cancel-op-1", originalIntent.operationKey());

        // Duplicate requestCancel is monotonic and never overwrites original intent.
        CancelResult secondCancel = store.requestCancel(
                new CancelRequest(runKey, "cancel-op-2", "bob", "second stop"));
        assertFalse(secondCancel.newlyRequested());
        assertFalse(secondCancel.terminal());
        assertEquals(originalIntent, store.findRun(runKey).orElseThrow().cancellation());

        // Renew still extends lease and reports CANCEL_REQUESTED.
        Instant extendedUntil = Instant.now().plusSeconds(600).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        RenewResult renewCancel = store.renew(runKey, f, extendedUntil);
        assertEquals(LeaseStatus.CANCEL_REQUESTED, renewCancel.status());
        assertTrue(renewCancel.isOwned());
        assertTrue(renewCancel.isCancelRequested());
        assertEquals(originalIntent, renewCancel.cancellation());
        assertEquals(extendedUntil, renewCancel.fence().leaseUntil());

        // PREPARED -> RUNNING is blocked once cancellation intent is recorded.
        assertThrows(
                JaException.class,
                () -> store.commit(new RunCommit.RecordToolIntentRunning(
                        runKey, revBeforeCancel, null, renewCancel.fence(), "b-cf", 1, 1, List.of())));
        assertEquals(ToolIntentState.PREPARED, store.findIntents(runKey, "b-cf").get(1).state());

        // Already-RUNNING non-SAFE tool MUST still be allowed to commit its confirmed outcome.
        CommitResult committed0 = store.commit(new RunCommit.CommitToolIntentResult(
                runKey, revBeforeCancel, null, renewCancel.fence(), "b-cf", 0,
                ToolIntentState.SUCCEEDED, ToolResult.text("refunded"), List.of()));
        assertEquals(ToolIntentState.SUCCEEDED, store.findIntents(runKey, "b-cf").get(0).state());
        assertEquals(mcpOrigin, store.findIntents(runKey, "b-cf").get(0).origin());
        assertEquals(originalIntent, committed0.run().cancellation());

        // Finishing preserves cancellation intent monotonically; cancelling terminal run is idempotent.
        CommitResult finished = store.commit(new RunCommit.FinishRun(
                runKey, committed0.run().revision(), null, renewCancel.fence(), EntryBatch.of(List.of()),
                terminalCopy(committed0.run(), RunState.FAILED, T0.plusSeconds(20)),
                null, "cancelled after refund", null, List.of()));
        assertEquals(originalIntent, finished.run().cancellation());
        CancelResult termCancel = store.requestCancel(
                new CancelRequest(runKey, "cancel-op-3", "carol", "late cancel"));
        assertFalse(termCancel.newlyRequested());
        assertTrue(termCancel.terminal());
        assertEquals(RunState.FAILED, termCancel.state());
    }

    /** Verifies requestCancel closes open suspension when unowned and keeps OUTCOME_UNKNOWN blocked. */
    @Test
    void requestCancelOnSuspendedAndOutcomeUnknown() {
        // SUSPENDED without live lease -> closes suspension and converges to CANCELLED.
        SessionKey suspKey = new SessionKey("tenant-a", "user-1", "cancel-susp");
        RunKey suspRun = RunKey.of(suspKey, "run-cs");
        store.create(suspKey, "cs", Map.of());
        ExecutionFence sf = liveFence("o1", 1L, 300);
        CommitResult s0 = startRun(suspRun, 0L, null, List.of(), sf, "op-cs", "fp-cs");
        CommitResult s1 = store.commit(new RunCommit.AdvancePhase(
                suspRun, s0.run().revision(), null, sf, ExecutionPhase.CALL_MODEL, RunState.RUNNING,
                checkpoint(suspRun, 1L, ExecutionPhase.CALL_MODEL, null, null), List.of()));
        CommitResult s2 = store.commit(new RunCommit.AdvancePhase(
                suspRun, s1.run().revision(), null, sf, ExecutionPhase.PREPARE_TOOLS, RunState.RUNNING,
                checkpoint(suspRun, 2L, ExecutionPhase.PREPARE_TOOLS, null, null), List.of()));
        store.commit(new RunCommit.PrepareToolBatch(
                suspRun, s2.run().revision(), null, sf, EntryBatch.of(List.of()),
                List.of(preparedIntent(suspRun, "b-cs", 0, "tc-cs", "refund", "ek-cs-0")),
                openApprovalBatch(suspRun, "b-cs", "item-cs", "tc-cs", "refund", T0.plusSeconds(600)),
                RunState.SUSPENDED, ExecutionPhase.PREPARE_TOOLS,
                checkpoint(suspRun, 3L, ExecutionPhase.PREPARE_TOOLS, null, "b-cs"), List.of()));

        CancelResult cancelSusp = store.requestCancel(new CancelRequest(suspRun, "op-c-susp", "alice", "stop wait"));
        assertTrue(cancelSusp.newlyRequested());
        assertEquals(RunState.CANCELLED, cancelSusp.state());
        assertEquals(SuspensionState.CANCELLED, store.findBatch(suspRun, "b-cs").orElseThrow().state());
        assertTrue(store.findOpen(suspRun).isEmpty());
        assertNull(store.find(suspKey).orElseThrow().activeRunId());

        // Parallel batch with two OUTCOME_UNKNOWN intents + cancellation blocks AUTHORIZE_RETRY & premature resume.
        SessionKey unkKey = new SessionKey("tenant-a", "user-1", "cancel-unk-par");
        RunKey unkRun = RunKey.of(unkKey, "run-cup");
        store.create(unkKey, "cup", Map.of());
        ExecutionFence uf = liveFence("o2", 1L, 300);
        CommitResult u0 = startRun(unkRun, 0L, null, List.of(), uf, "op-cup", "fp-cup");
        CommitResult u1 = store.commit(new RunCommit.AdvancePhase(
                unkRun, u0.run().revision(), null, uf, ExecutionPhase.CALL_MODEL, RunState.RUNNING,
                checkpoint(unkRun, 1L, ExecutionPhase.CALL_MODEL, null, null), List.of()));
        CommitResult u2 = store.commit(new RunCommit.AdvancePhase(
                unkRun, u1.run().revision(), null, uf, ExecutionPhase.PREPARE_TOOLS, RunState.RUNNING,
                checkpoint(unkRun, 2L, ExecutionPhase.PREPARE_TOOLS, null, null), List.of()));
        ToolIntent ui0 = preparedIntent(unkRun, "b-cup", 0, "tc-0", "pay0", "ek-cup-0");
        ToolIntent ui1 = preparedIntent(unkRun, "b-cup", 1, "tc-1", "pay1", "ek-cup-1");
        CommitResult uprep = store.commit(new RunCommit.PrepareToolBatch(
                unkRun, u2.run().revision(), null, uf, EntryBatch.of(List.of()),
                List.of(ui0, ui1), null, RunState.RUNNING, ExecutionPhase.EXECUTE_TOOLS,
                checkpoint(unkRun, 3L, ExecutionPhase.EXECUTE_TOOLS, null, "b-cup"), List.of()));
        CommitResult ur0 = store.commit(new RunCommit.RecordToolIntentRunning(
                unkRun, uprep.run().revision(), null, uf, "b-cup", 0, 1, List.of()));
        CommitResult ur1 = store.commit(new RunCommit.RecordToolIntentRunning(
                unkRun, ur0.run().revision(), null, uf, "b-cup", 1, 1, List.of()));
        CommitResult uu0 = store.commit(new RunCommit.CommitToolIntentResult(
                unkRun, ur1.run().revision(), null, uf, "b-cup", 0, ToolIntentState.OUTCOME_UNKNOWN, null, List.of()));
        CommitResult uu1 = store.commit(new RunCommit.CommitToolIntentResult(
                unkRun, uu0.run().revision(), null, uf, "b-cup", 1, ToolIntentState.OUTCOME_UNKNOWN, null, List.of()));
        CommitResult uRunUnk = store.commit(new RunCommit.AdvancePhase(
                unkRun, uu1.run().revision(), null, uf, ExecutionPhase.EXECUTE_TOOLS, RunState.OUTCOME_UNKNOWN,
                checkpoint(unkRun, 8L, ExecutionPhase.EXECUTE_TOOLS, null, "b-cup"), List.of()));

        CancelResult cancelUnk = store.requestCancel(new CancelRequest(unkRun, "op-c-unk", "alice", "stop unk"));
        assertTrue(cancelUnk.newlyRequested());
        assertEquals(RunState.OUTCOME_UNKNOWN, cancelUnk.state());

        ToolIntent resolved0 = new ToolIntent(
                unkRun, "b-cup", 0, "tc-0", "pay0", JsonObject.empty(), "fp-pay0",
                ReplayPolicy.NEVER, "ek-cup-0", ToolIntentState.SUCCEEDED, 1, uf.generation(),
                ToolResult.text("ok0"), "ops", "confirmed", T0.plusSeconds(10), ToolOrigin.local());
        // Trying to leave OUTCOME_UNKNOWN while intent 1 is still OUTCOME_UNKNOWN must fail.
        assertThrows(
                JaException.class,
                () -> store.commit(new RunCommit.ResolveUnknownOutcome(
                        unkRun, uRunUnk.run().revision(), null, fence("ops", 0L, T0.plusSeconds(120)),
                        new OutcomeResolutionRequest(
                                unkRun, "b-cup", 0, uRunUnk.run().revision(),
                                OutcomeDisposition.CONFIRM_SUCCEEDED, "ops", "confirmed", "res-cup-0",
                                ToolResult.text("ok0")),
                        resolved0, RunState.RUNNING, ExecutionPhase.EXECUTE_TOOLS,
                        checkpoint(unkRun, 9L, ExecutionPhase.EXECUTE_TOOLS, null, "b-cup"), List.of())));
        // AUTHORIZE_RETRY under cancellation intent must also fail.
        ToolIntent retry0 = new ToolIntent(
                unkRun, "b-cup", 0, "tc-0", "pay0", JsonObject.empty(), "fp-pay0",
                ReplayPolicy.NEVER, "ek-cup-0", ToolIntentState.PREPARED, 1, uf.generation(),
                null, "ops", "retry", T0.plusSeconds(10), ToolOrigin.local());
        assertThrows(
                JaException.class,
                () -> store.commit(new RunCommit.ResolveUnknownOutcome(
                        unkRun, uRunUnk.run().revision(), null, fence("ops", 0L, T0.plusSeconds(120)),
                        new OutcomeResolutionRequest(
                                unkRun, "b-cup", 0, uRunUnk.run().revision(),
                                OutcomeDisposition.AUTHORIZE_RETRY, "ops", "retry", "res-cup-retry", null),
                        retry0, RunState.OUTCOME_UNKNOWN, ExecutionPhase.EXECUTE_TOOLS,
                        checkpoint(unkRun, 9L, ExecutionPhase.EXECUTE_TOOLS, null, "b-cup"), List.of())));

        // Resolving intent 0 while staying in OUTCOME_UNKNOWN succeeds, then resolving intent 1 allows exit.
        CommitResult resFirst = store.commit(new RunCommit.ResolveUnknownOutcome(
                unkRun, uRunUnk.run().revision(), null, fence("ops", 0L, T0.plusSeconds(120)),
                new OutcomeResolutionRequest(
                        unkRun, "b-cup", 0, uRunUnk.run().revision(),
                        OutcomeDisposition.CONFIRM_SUCCEEDED, "ops", "confirmed", "res-cup-0",
                        ToolResult.text("ok0")),
                resolved0, RunState.OUTCOME_UNKNOWN, ExecutionPhase.EXECUTE_TOOLS,
                checkpoint(unkRun, 9L, ExecutionPhase.EXECUTE_TOOLS, null, "b-cup"), List.of()));
        assertEquals(RunState.OUTCOME_UNKNOWN, resFirst.run().state());

        ToolIntent resolved1 = new ToolIntent(
                unkRun, "b-cup", 1, "tc-1", "pay1", JsonObject.empty(), "fp-pay1",
                ReplayPolicy.NEVER, "ek-cup-1", ToolIntentState.FAILED, 1, uf.generation(),
                ToolResult.error("failed1"), "ops", "confirmed fail", T0.plusSeconds(11), ToolOrigin.local());
        CommitResult resSecond = store.commit(new RunCommit.ResolveUnknownOutcome(
                unkRun, resFirst.run().revision(), null, fence("ops", 0L, T0.plusSeconds(120)),
                new OutcomeResolutionRequest(
                        unkRun, "b-cup", 1, resFirst.run().revision(),
                        OutcomeDisposition.TERMINATE_RUN, "ops", "confirmed fail", "res-cup-1", null),
                resolved1, RunState.FAILED, ExecutionPhase.FINALIZE_RUN,
                checkpoint(unkRun, 10L, ExecutionPhase.FINALIZE_RUN, null, "b-cup"), List.of()));
        assertEquals(RunState.FAILED, resSecond.run().state());
    }

    /** Verifies batch findRunStatuses omits missing keys and projects live/cancelled/terminal runs. */
    @Test
    void findRunStatusesBatchesAndOmitsUnknownKeys() {
        assertTrue(store.findRunStatuses(List.of()).isEmpty());

        SessionKey k1 = new SessionKey("tenant-a", "user-1", "st-1");
        SessionKey k2 = new SessionKey("tenant-b", "user-1", "st-2");
        RunKey r1 = RunKey.of(k1, "run-1");
        RunKey r2 = RunKey.of(k2, "run-2");
        RunKey missing = RunKey.of(k1, "run-missing");
        store.create(k1, "s1", Map.of());
        store.create(k2, "s2", Map.of());
        startRun(r1, 0L, null, List.of(), liveFence("o1", 1L, 300), "op-st-1", "fp-st-1");
        CommitResult s2 = startRun(r2, 0L, null, List.of(), liveFence("o2", 1L, 300), "op-st-2", "fp-st-2");
        store.requestCancel(new CancelRequest(r1, "c-st-1", "alice", "stop"));
        store.commit(new RunCommit.FinishRun(
                r2, s2.run().revision(), null, s2.run().fence(), EntryBatch.of(List.of()),
                terminalCopy(s2.run(), RunState.COMPLETED, T0.plusSeconds(30)),
                null, null, null, List.of()));

        Map<RunKey, RunStatus> statuses = store.findRunStatuses(List.of(r1, r2, missing));
        assertEquals(2, statuses.size());
        assertTrue(statuses.get(r1).isCancelRequested());
        assertFalse(statuses.get(r1).isTerminal());
        assertTrue(statuses.get(r2).isTerminal());
        assertEquals(RunState.COMPLETED, statuses.get(r2).state());
        assertNull(statuses.get(missing));
    }

    /** Verifies purgeArchivedSessionsBefore enforces cutoff, batchSize, active/unknown, and parent guards. */
    @Test
    void purgeArchivedSessionsBeforeEnforcesSafetyGuards() {
        Instant cutoff = T0.plusSeconds(100);

        // 1. Eligible archived session (before cutoff, idle)
        SessionKey oldIdle = new SessionKey("tenant-a", "user-1", "old-idle");
        store.create(oldIdle, "old-idle", Map.of());
        store.archive(oldIdle, T0.plusSeconds(10));

        // 2. Second eligible archived session (before cutoff, completed run)
        SessionKey oldCompleted = new SessionKey("tenant-a", "user-1", "old-completed");
        RunKey oldRun = RunKey.of(oldCompleted, "r-done");
        store.create(oldCompleted, "old-completed", Map.of());
        CommitResult sDone = startRun(oldRun, 0L, null, List.of(), liveFence("o", 1L, 300), "op-oc", "fp-oc");
        store.commit(new RunCommit.FinishRun(
                oldRun, sDone.run().revision(), null, sDone.run().fence(), EntryBatch.of(List.of()),
                terminalCopy(sDone.run(), RunState.COMPLETED, T0.plusSeconds(15)),
                null, null, null, List.of()));
        store.archive(oldCompleted, T0.plusSeconds(20));

        // 3. Archived exactly at cutoff (must NOT be purged; strictly before)
        SessionKey atCutoff = new SessionKey("tenant-a", "user-1", "at-cutoff");
        store.create(atCutoff, "at-cutoff", Map.of());
        store.archive(atCutoff, cutoff);

        // 4. Unarchived session (must NOT be purged)
        SessionKey unarchived = new SessionKey("tenant-a", "user-1", "unarchived");
        store.create(unarchived, "unarchived", Map.of());

        // 5. Archived parent whose child run is still unarchived/running (must be skipped!)
        SessionKey oldParent = new SessionKey("tenant-a", "user-1", "old-parent");
        RunKey parentRun = RunKey.of(oldParent, "r-parent");
        store.create(oldParent, "old-parent", Map.of());
        CommitResult sParent = startRun(parentRun, 0L, null, List.of(), liveFence("op", 1L, 300), "op-p", "fp-p");
        store.admitChildRun(prepareChild(parentRun, 2, "live-child", "r-child", "op-ch", "fp-ch"));
        store.commit(new RunCommit.FinishRun(
                parentRun, sParent.run().revision(), null, sParent.run().fence(), EntryBatch.of(List.of()),
                terminalCopy(sParent.run(), RunState.COMPLETED, T0.plusSeconds(5)),
                null, null, null, List.of()));
        store.archive(oldParent, T0.plusSeconds(5));

        assertEquals(RetentionBatchResult.EMPTY, store.purgeArchivedSessionsBefore(cutoff, 0));
        assertThrows(JaException.class, () -> store.purgeArchivedSessionsBefore(cutoff, -1));

        // First batch (cap=1 purged) skips protected oldParent and purges oldIdle without starving.
        RetentionBatchResult batch1 = store.purgeArchivedSessionsBefore(cutoff, 1);
        assertEquals(2, batch1.inspected());
        assertEquals(1, batch1.purged());
        assertEquals(1, batch1.skipped());
        assertTrue(store.find(oldParent).isPresent());
        assertTrue(store.find(oldIdle).isEmpty());
        assertTrue(store.find(oldCompleted).isPresent());

        // Second batch inspects oldParent (still skipped) and oldCompleted (purged).
        RetentionBatchResult batch2 = store.purgeArchivedSessionsBefore(cutoff, 10);
        assertEquals(2, batch2.inspected());
        assertEquals(1, batch2.purged());
        assertEquals(1, batch2.skipped());
        assertTrue(store.find(oldParent).isPresent());
        assertTrue(store.find(oldCompleted).isEmpty());
        assertTrue(store.find(atCutoff).isPresent());
        assertTrue(store.find(unarchived).isPresent());
    }

    /** Creates a live execution fence anchored to the current UTC wall clock. */
    static ExecutionFence liveFence(String ownerId, long generation, long plusSeconds) {
        return new ExecutionFence(ownerId, generation, Instant.now().plusSeconds(plusSeconds));
    }

    /** Creates a concise ExecutionFence token. */
    static ExecutionFence fence(String ownerId, long generation, Instant leaseUntil) {
        return new ExecutionFence(ownerId, generation, leaseUntil);
    }

    /** Creates a milestone journal draft with minimal JSON metadata. */
    static JournalEventDraft milestone(String eventType, String entryId) {
        return new JournalEventDraft(eventType, entryId, JsonObject.builder().put("event", eventType).build());
    }

    /** Computes a lowercase hexadecimal SHA-256 digest. */
    static String sha256Hex(byte[] payload) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is required", error);
        }
    }

    /** Awaits a latch and restores the interrupt flag if interrupted. */
    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted", error);
        }
    }
}
