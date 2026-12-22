/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.phase9;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.application.AgentRuntime;
import io.github.kongweiguang.ja.agent.application.AgentSession;
import io.github.kongweiguang.ja.agent.application.ToolBatchExecutor;
import io.github.kongweiguang.ja.agent.application.ToolBatchPreflight;
import io.github.kongweiguang.ja.agent.application.recovery.RecoveryValidator;
import io.github.kongweiguang.ja.agent.application.recovery.RunRecoveryScanner;
import io.github.kongweiguang.ja.agent.application.suspension.SuspensionService;
import io.github.kongweiguang.ja.agent.domain.execution.ExecutionPhase;
import io.github.kongweiguang.ja.agent.domain.execution.OutputProgress;
import io.github.kongweiguang.ja.agent.domain.execution.PendingQueues;
import io.github.kongweiguang.ja.agent.domain.execution.RecoveryValidationResult;
import io.github.kongweiguang.ja.agent.domain.execution.RunCheckpoint;
import io.github.kongweiguang.ja.agent.domain.execution.TurnSnapshot;
import io.github.kongweiguang.ja.agent.domain.governance.RunAccounting;
import io.github.kongweiguang.ja.agent.domain.intent.OutcomeDisposition;
import io.github.kongweiguang.ja.agent.domain.intent.OutcomeResolutionRequest;
import io.github.kongweiguang.ja.agent.domain.intent.ToolIntent;
import io.github.kongweiguang.ja.agent.domain.intent.ToolIntentState;
import io.github.kongweiguang.ja.agent.domain.profile.RunProfile;
import io.github.kongweiguang.ja.agent.domain.profile.RunProfileSnapshot;
import io.github.kongweiguang.ja.agent.domain.run.ExecutionFence;
import io.github.kongweiguang.ja.agent.domain.run.RunKey;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.CommitResult;
import io.github.kongweiguang.ja.agent.domain.session.EntryBatch;
import io.github.kongweiguang.ja.agent.domain.session.RunCommit;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.domain.session.StartRunCommand;
import io.github.kongweiguang.ja.agent.domain.session.StoredRun;
import io.github.kongweiguang.ja.agent.domain.suspension.ApprovalAnswer;
import io.github.kongweiguang.ja.agent.domain.suspension.ApprovalPolicy;
import io.github.kongweiguang.ja.agent.domain.suspension.ApprovalRequest;
import io.github.kongweiguang.ja.agent.domain.suspension.ItemState;
import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionItem;
import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionState;
import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionSubmission;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ReplayPolicy;
import io.github.kongweiguang.ja.agent.domain.tool.ToolCatalog;
import io.github.kongweiguang.ja.agent.domain.tool.ToolExecutionMode;
import io.github.kongweiguang.ja.agent.domain.tool.ToolExecutionPolicy;
import io.github.kongweiguang.ja.agent.domain.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.infrastructure.schema.NetworkntJsonSchemaValidator;
import io.github.kongweiguang.ja.agent.infrastructure.store.InMemorySessionStore;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Covers Ja 1.0 recovery and intent gates {@code RT04-RT08}: crash/resume across all 6 checkpoint
 * phases, stale checkpoint rejection, {@code ReplayPolicy.SAFE} four-condition matrix,
 * {@code OUTCOME_UNKNOWN} blocking plus all four {@link OutcomeDisposition} actions and restart
 * reconciliation without active lease, tool timeout with late-result isolation, and
 * {@link RunRecoveryScanner} + {@link SuspensionService#expireDue}.
 *
 * @author kongweiguang
 */
class RunEngineRecoveryAndIntentTest {
    private static final Instant BASE_TIME = Instant.parse("2026-12-22T08:00:00Z");

    /** RT04: validates every one of the 6 orthogonal {@link ExecutionPhase} checkpoints for recovery. */
    @ParameterizedTest
    @EnumSource(ExecutionPhase.class)
    void recoveryValidatorAcceptsAllSixExecutionPhases(ExecutionPhase phase) {
        Phase9TestFixtures.MutableClock clock = new Phase9TestFixtures.MutableClock(BASE_TIME);
        InMemorySessionStore store = new InMemorySessionStore();
        SessionKey sessionKey = new SessionKey("tenant-a", "user-1", "phase-" + phase.name());
        store.create(sessionKey, "Phase test", Map.of());
        ModelRef model = ModelRef.mock("test-model");
        RunProfile profile = RunProfile.defaults("default", model);
        RunProfileSnapshot snapshot = RunProfileSnapshot.fromProfile(
                profile, "1.0", AgentRuntime.profileFingerprint(profile), sessionKey);

        CommitResult started = startSeededRun(store, sessionKey, "run-" + phase.name(), snapshot, phase, clock);
        RecoveryValidator validator = new RecoveryValidator(
                id -> Optional.of(profile),
                AgentRuntime::profileFingerprint,
                id -> Optional.empty(),
                model::equals,
                name -> true);

        RecoveryValidationResult result = validator.validate(
                started.run(), started.checkpoint(), started.session(), null);
        assertInstanceOf(RecoveryValidationResult.Valid.class, result);
    }

    /** RT05: stale checkpoint (mismatched tip, revision, or profile fingerprint) is rejected pre-claim. */
    @Test
    void staleCheckpointIsRejected() {
        Phase9TestFixtures.MutableClock clock = new Phase9TestFixtures.MutableClock(BASE_TIME);
        InMemorySessionStore store = new InMemorySessionStore();
        SessionKey sessionKey = new SessionKey("tenant-a", "user-1", "stale-check");
        store.create(sessionKey, "Stale", Map.of());
        ModelRef model = ModelRef.mock("test-model");
        RunProfile profile = RunProfile.defaults("default", model);
        RunProfileSnapshot snapshot = RunProfileSnapshot.fromProfile(
                profile, "1.0", AgentRuntime.profileFingerprint(profile), sessionKey);
        CommitResult started = startSeededRun(
                store, sessionKey, "run-stale", snapshot, ExecutionPhase.EXECUTE_TOOLS, clock);

        RecoveryValidator validator = new RecoveryValidator(
                id -> Optional.of(profile),
                AgentRuntime::profileFingerprint,
                id -> Optional.empty(),
                model::equals,
                name -> true);

        RunCheckpoint staleRevision = withRevisionAndTip(
                started.checkpoint(), 99L, started.session().tipEntryId());
        RecoveryValidationResult revResult = validator.validate(
                started.run(), staleRevision, started.session(), null);
        assertEquals("REVISION_MISMATCH", ((RecoveryValidationResult.Rejected) revResult).code());

        RunCheckpoint staleTip = withRevisionAndTip(
                started.checkpoint(), started.run().revision(), "different-tip-entry");
        RecoveryValidationResult tipResult = validator.validate(
                started.run(), staleTip, started.session(), null);
        assertEquals("TIP_MISMATCH", ((RecoveryValidationResult.Rejected) tipResult).code());

        RunProfile driftedProfile = RunProfile.builder("default", model)
                .systemPrompt("changed")
                .allowedTools(java.util.Set.of("only_one"))
                .build();
        RecoveryValidator driftedValidator = new RecoveryValidator(
                id -> Optional.of(driftedProfile),
                AgentRuntime::profileFingerprint,
                id -> Optional.empty(),
                model::equals,
                name -> true);
        RecoveryValidationResult driftResult = driftedValidator.validate(
                started.run(), started.checkpoint(), started.session(), null);
        assertEquals(
                "PROFILE_FINGERPRINT_MISMATCH",
                ((RecoveryValidationResult.Rejected) driftResult).code());
    }

    /** RT06: exhaustively checks the 4-condition {@link ToolIntent#canSafeReplay} matrix. */
    @Test
    void replayPolicySafeFourConditionMatrix() {
        RunKey runKey = RunKey.of(new SessionKey("t", "u", "s"), "r1");
        ToolIntent safeRunning = new ToolIntent(
                runKey,
                "b1",
                0,
                "c1",
                "read_order",
                JsonObject.empty(),
                "fp-v1",
                ReplayPolicy.SAFE,
                "exec-key-1",
                ToolIntentState.RUNNING,
                1,
                1L,
                null,
                null,
                null,
                BASE_TIME);

        // All four guards true -> allowed.
        assertTrue(safeRunning.canSafeReplay(ReplayPolicy.SAFE, "fp-v1", true));
        // Current policy downgraded -> blocked.
        assertFalse(safeRunning.canSafeReplay(ReplayPolicy.NEVER, "fp-v1", true));
        // Tool fingerprint drifted -> blocked.
        assertFalse(safeRunning.canSafeReplay(ReplayPolicy.SAFE, "fp-v2", true));
        // Authorization revoked -> blocked.
        assertFalse(safeRunning.canSafeReplay(ReplayPolicy.SAFE, "fp-v1", false));

        // Historical policy NEVER -> blocked even when current is SAFE.
        ToolIntent unsafeRunning = new ToolIntent(
                runKey,
                "b1",
                0,
                "c1",
                "charge_card",
                JsonObject.empty(),
                "fp-v1",
                ReplayPolicy.NEVER,
                "exec-key-2",
                ToolIntentState.RUNNING,
                1,
                1L,
                null,
                null,
                null,
                BASE_TIME);
        assertFalse(unsafeRunning.canSafeReplay(ReplayPolicy.SAFE, "fp-v1", true));

        // Already SUCCEEDED -> never replayed.
        ToolIntent alreadySucceeded = new ToolIntent(
                runKey,
                "b1",
                0,
                "c1",
                "read_order",
                JsonObject.empty(),
                "fp-v1",
                ReplayPolicy.SAFE,
                "exec-key-3",
                ToolIntentState.SUCCEEDED,
                1,
                1L,
                ToolResult.text("cached"),
                null,
                null,
                BASE_TIME);
        assertFalse(alreadySucceeded.canSafeReplay(ReplayPolicy.SAFE, "fp-v1", true));
    }

    /** RT07: exercises {@code OUTCOME_UNKNOWN} blocking and all 4 {@link OutcomeDisposition} actions. */
    @ParameterizedTest
    @EnumSource(OutcomeDisposition.class)
    void outcomeUnknownBlocksAndResolvesAllFourDispositions(OutcomeDisposition disposition) {
        Phase9TestFixtures.MutableClock clock = new Phase9TestFixtures.MutableClock(BASE_TIME);
        InMemorySessionStore store = new InMemorySessionStore();
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueText("resumed-done");

        try (AgentRuntime runtime = Phase9TestFixtures.runtime(provider)
                .store(store)
                .clock(clock)
                .build()) {
            SessionKey sessionKey = new SessionKey("tenant-a", "user-1", "unk-" + disposition.name());
            AgentSession session = runtime.openSession(sessionKey);
            ModelRef model = ModelRef.mock("test-model");
            RunProfile profile = runtime.defaultProfile();
            RunProfileSnapshot snapshot = RunProfileSnapshot.fromProfile(
                    profile, "1.0", AgentRuntime.profileFingerprint(profile), sessionKey);

            // Seed a suspended/blocked run whose lease is already expired (simulating restart).
            String runId = "run-unk-" + disposition.name();
            CommitResult started = startSeededRun(
                    store, sessionKey, runId, snapshot, ExecutionPhase.EXECUTE_TOOLS, clock);
            RunKey runKey = started.run().key();
            ExecutionFence oldFence = started.run().fence();
            ToolIntent unknownIntent = new ToolIntent(
                    runKey,
                    "batch-1",
                    0,
                    "call-1",
                    "refund",
                    JsonObject.empty(),
                    "fp-1",
                    ReplayPolicy.NEVER,
                    "exec-unk-" + disposition.name(),
                    ToolIntentState.OUTCOME_UNKNOWN,
                    1,
                    oldFence.generation(),
                    null,
                    null,
                    null,
                    clock.instant());
            RunCheckpoint checkpoint = new RunCheckpoint(
                    runKey,
                    started.checkpoint().revision() + 1L,
                    ExecutionPhase.EXECUTE_TOOLS,
                    0,
                    started.session().tipEntryId(),
                    null,
                    "batch-1",
                    snapshot,
                    TurnSnapshot.initial(0),
                    RunAccounting.ZERO,
                    OutputProgress.none(),
                    PendingQueues.empty());
            SuspensionBatch batch = new SuspensionBatch(
                    "batch-1",
                    runKey,
                    0L,
                    SuspensionState.OPEN,
                    List.of(new SuspensionItem(
                            "item-1",
                            0,
                            unknownIntent.intentId(),
                            new ApprovalRequest("call-1", "refund", JsonObject.empty(), "confirm"),
                            clock.instant().plusSeconds(60L),
                            ItemState.PENDING,
                            null,
                            null,
                            null,
                            null)),
                    clock.instant(),
                    null);
            store.commit(new RunCommit.OpenSuspension(
                    runKey,
                    started.run().revision(),
                    started.session().tipEntryId(),
                    oldFence,
                    EntryBatch.of(List.of()),
                    List.of(unknownIntent),
                    batch,
                    checkpoint,
                    List.of()));
            store.submit(
                    runKey,
                    "batch-1",
                    new SuspensionSubmission(
                            "item-1",
                            0L,
                            "op-approve-" + disposition.name(),
                            "operator",
                            new ApprovalAnswer(true, "approved")),
                    clock.instant());
            StoredRun afterOpen = store.findRun(runKey).orElseThrow();
            ExecutionFence unknownFence = store.claim(
                    runKey,
                    "recovery-owner",
                    clock.instant(),
                    clock.instant().plusSeconds(60L)).orElseThrow();
            store.commit(new RunCommit.AdvancePhase(
                    runKey,
                    afterOpen.revision(),
                    started.session().tipEntryId(),
                    unknownFence,
                    ExecutionPhase.EXECUTE_TOOLS,
                    RunState.OUTCOME_UNKNOWN,
                    new RunCheckpoint(
                            runKey,
                            afterOpen.revision() + 1L,
                            ExecutionPhase.EXECUTE_TOOLS,
                            0,
                            started.session().tipEntryId(),
                            null,
                            "batch-1",
                            snapshot,
                            TurnSnapshot.initial(0),
                            RunAccounting.ZERO,
                            OutputProgress.none(),
                            PendingQueues.empty()),
                    List.of()));

            // Advance past lease expiry so resolution must reconcile without an active lease.
            clock.advance(Duration.ofMinutes(10L));
            StoredRun unknownRun = store.findRun(runKey).orElseThrow();
            assertEquals(RunState.OUTCOME_UNKNOWN, unknownRun.state());

            // Automatic recovery validator must block OUTCOME_UNKNOWN.
            RecoveryValidationResult autoCheck = runtime.recoveryValidator().validate(
                    unknownRun, store.findCheckpoint(runKey).orElse(null), store.find(sessionKey).orElseThrow(), null);
            assertEquals("RUN_OUTCOME_UNKNOWN", ((RecoveryValidationResult.Rejected) autoCheck).code());

            ToolResult confirmed = switch (disposition) {
                case CONFIRM_SUCCEEDED -> ToolResult.text("confirmed-ok");
                case CONFIRM_FAILED -> ToolResult.error("confirmed-fail");
                case AUTHORIZE_RETRY, TERMINATE_RUN -> null;
            };
            OutcomeResolutionRequest req = new OutcomeResolutionRequest(
                    runKey,
                    "batch-1",
                    0,
                    unknownRun.revision(),
                    disposition,
                    "ops-admin",
                    "verified against ledger",
                    "resolve-op-" + disposition.name(),
                    confirmed);
            CommitResult resolved = session.resolveUnknownOutcome(req);
            if (disposition == OutcomeDisposition.TERMINATE_RUN) {
                assertEquals(RunState.FAILED, resolved.run().state());
            } else {
                assertNotEquals(RunState.OUTCOME_UNKNOWN, resolved.run().state());
            }
            ToolIntent updatedIntent = store.findIntents(runKey, "batch-1").getFirst();
            ToolIntentState expectedIntentState = switch (disposition) {
                case CONFIRM_SUCCEEDED -> ToolIntentState.SUCCEEDED;
                case CONFIRM_FAILED, TERMINATE_RUN -> ToolIntentState.FAILED;
                case AUTHORIZE_RETRY -> ToolIntentState.PREPARED;
            };
            assertEquals(expectedIntentState, updatedIntent.state());
            assertEquals("ops-admin", updatedIntent.resolutionActor());
        }
    }

    /** RT08: times out slow tools, drops late results, and distinguishes read-only vs side-effecting timeout. */
    @Test
    void toolTimeoutIsolatesLateResultsAndDistinguishesSideEffects() {
        AtomicInteger lateCompleted = new AtomicInteger();
        AgentTool slowReadOnly = Phase9TestFixtures.tool(
                "slow_read",
                ToolFlags.builder()
                        .readOnly(true)
                        .concurrencySafe(false)
                        .replayPolicy(ReplayPolicy.SAFE)
                        .build(),
                (ctx, args) -> CompletableFuture.supplyAsync(() -> {
                    sleepMillis(250L);
                    lateCompleted.incrementAndGet();
                    return ToolResult.text("late-read-ignored");
                }));
        AgentTool slowSideEffect = Phase9TestFixtures.tool(
                "slow_write",
                ToolFlags.builder()
                        .readOnly(false)
                        .concurrencySafe(false)
                        .replayPolicy(ReplayPolicy.NEVER)
                        .build(),
                (ctx, args) -> CompletableFuture.supplyAsync(() -> {
                    sleepMillis(250L);
                    lateCompleted.incrementAndGet();
                    return ToolResult.text("late-write-ignored");
                }));

        ToolCatalog catalog = new ToolCatalog();
        catalog.register(slowReadOnly);
        catalog.register(slowSideEffect);
        catalog.freeze();
        ApprovalPolicy approvalPolicy = ApprovalPolicy.defaults();
        ToolBatchExecutor executor = new ToolBatchExecutor();
        RunKey runKey = RunKey.of(new SessionKey("t", "u", "timeout"), "r1");
        ToolIntent readIntent = new ToolIntent(
                runKey,
                "b1",
                0,
                "c1",
                "slow_read",
                JsonObject.empty(),
                ToolBatchPreflight.computeToolFingerprint(slowReadOnly, approvalPolicy),
                ReplayPolicy.SAFE,
                "exec-read",
                ToolIntentState.PREPARED,
                0,
                0L,
                null,
                null,
                null,
                BASE_TIME);
        ToolIntent writeIntent = new ToolIntent(
                runKey,
                "b1",
                1,
                "c2",
                "slow_write",
                JsonObject.empty(),
                ToolBatchPreflight.computeToolFingerprint(slowSideEffect, approvalPolicy),
                ReplayPolicy.NEVER,
                "exec-write",
                ToolIntentState.PREPARED,
                0,
                0L,
                null,
                null,
                null,
                BASE_TIME);
        ToolExecutionPolicy shortTimeout = new ToolExecutionPolicy(
                Duration.ofMillis(60L), ToolExecutionMode.SEQUENTIAL, 1, 0);

        ToolBatchExecutor.BatchOutcome outcome = executor.execute(
                runKey,
                List.of(readIntent, writeIntent),
                catalog,
                shortTimeout,
                CancellationToken.none(),
                true,
                event -> {
                    // Ignore events.
                },
                ToolBatchExecutor.IntentLifecycleListener.noop());

        assertEquals(ToolIntentState.FAILED, outcome.intents().get(0).state());
        assertEquals(ToolIntentState.OUTCOME_UNKNOWN, outcome.intents().get(1).state());
        assertTrue(outcome.messages().get(0).isError());
        assertTrue(outcome.messages().get(1).isError());
        sleepMillis(260L);
        assertEquals(ToolIntentState.FAILED, outcome.intents().get(0).state());
        assertEquals(ToolIntentState.OUTCOME_UNKNOWN, outcome.intents().get(1).state());
    }

    /** RT04/RT08: {@link RunRecoveryScanner} expires overdue suspensions and claims expired-lease runs. */
    @Test
    void recoveryScannerExpiresDueSuspensionsAndClaimsRecoverableRuns() {
        Phase9TestFixtures.MutableClock clock = new Phase9TestFixtures.MutableClock(BASE_TIME);
        InMemorySessionStore store = new InMemorySessionStore();
        ModelRef model = ModelRef.mock("test-model");
        RunProfile profile = RunProfile.defaults("default", model);

        // Create one run with an overdue approval suspension.
        SessionKey suspKey = new SessionKey("t", "u", "susp-expire");
        store.create(suspKey, "Suspend", Map.of());
        RunProfileSnapshot suspSnap = RunProfileSnapshot.fromProfile(
                profile, "1.0", AgentRuntime.profileFingerprint(profile), suspKey);
        CommitResult suspStart = startSeededRun(
                store, suspKey, "run-susp", suspSnap, ExecutionPhase.PREPARE_TOOLS, clock);
        SuspensionBatch overdueBatch = new SuspensionBatch(
                "batch-exp",
                suspStart.run().key(),
                0L,
                SuspensionState.OPEN,
                List.of(new SuspensionItem(
                        "item-exp",
                        0,
                        null,
                        new ApprovalRequest("c1", "refund", JsonObject.empty(), "approve"),
                        BASE_TIME.plusSeconds(30L),
                        ItemState.PENDING,
                        null,
                        null,
                        null,
                        null)),
                BASE_TIME,
                null);
        store.commit(new RunCommit.OpenSuspension(
                suspStart.run().key(),
                suspStart.run().revision(),
                suspStart.session().tipEntryId(),
                suspStart.run().fence(),
                EntryBatch.of(List.of()),
                List.of(),
                overdueBatch,
                suspStart.checkpoint(),
                List.of()));

        // Create one orphaned RUNNING run whose lease expired.
        SessionKey orphanKey = new SessionKey("t", "u", "orphan");
        store.create(orphanKey, "Orphan", Map.of());
        RunProfileSnapshot orphanSnap = RunProfileSnapshot.fromProfile(
                profile, "1.0", AgentRuntime.profileFingerprint(profile), orphanKey);
        CommitResult orphanStart = startSeededRun(
                store, orphanKey, "run-orphan", orphanSnap, ExecutionPhase.CALL_MODEL, clock);

        List<RunKey> resumedKeys = new CopyOnWriteArrayList<>();
        List<RunKey> claimedKeys = new CopyOnWriteArrayList<>();
        SuspensionService suspensionService = new SuspensionService(
                store, new NetworkntJsonSchemaValidator(), clock, resumedKeys::add);
        RecoveryValidator validator = new RecoveryValidator(
                id -> Optional.of(profile),
                AgentRuntime::profileFingerprint,
                id -> Optional.empty(),
                model::equals,
                name -> true);

        try (RunRecoveryScanner scanner = new RunRecoveryScanner(
                store,
                store,
                store,
                suspensionService,
                validator,
                "scanner-node-2",
                Duration.ofSeconds(60L),
                Duration.ofSeconds(30L),
                Duration.ofSeconds(2L),
                32,
                clock,
                (runKey, fence) -> claimedKeys.add(runKey),
                (runKey, rejected) -> {
                    // Observe rejections if any.
                })) {
            // Advance past both lease expiry (5m) and suspension deadline (30s).
            clock.advance(Duration.ofMinutes(10L));
            RunRecoveryScanner.ScanResult scan = scanner.scanOnce();
            assertEquals(1, scan.expiredItems());
            assertTrue(resumedKeys.contains(suspStart.run().key()));
            assertTrue(claimedKeys.contains(orphanStart.run().key()));

            SuspensionBatch afterExpiry = store.findBatch(suspStart.run().key(), "batch-exp").orElseThrow();
            assertEquals(SuspensionState.READY, afterExpiry.state());
            ApprovalAnswer answer = (ApprovalAnswer) afterExpiry.items().getFirst().answer();
            assertFalse(answer.approved());
        }
    }

    /** Seeds a durable session entry, run, and matching checkpoint at the requested phase. */
    private static CommitResult startSeededRun(
            InMemorySessionStore store,
            SessionKey sessionKey,
            String runId,
            RunProfileSnapshot snapshot,
            ExecutionPhase phase,
            Phase9TestFixtures.MutableClock clock) {
        SessionSnapshot header = store.find(sessionKey).orElseThrow();
        Instant now = clock.instant();
        String entryId = "entry-" + runId;
        SessionEntry userEntry = SessionEntry.message(
                entryId,
                sessionKey.sessionId(),
                header.tipEntryId(),
                header.version() + 1L,
                UserMessage.text("seed"),
                now);
        RunKey runKey = RunKey.of(sessionKey, runId);
        ExecutionFence fence = new ExecutionFence("owner-1", 1L, now.plus(Duration.ofMinutes(5L)));
        StoredRun run = new StoredRun(
                runKey,
                RunState.RUNNING,
                phase,
                0L,
                fence,
                entryId,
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
                now,
                now,
                null);
        RunCheckpoint checkpoint = new RunCheckpoint(
                runKey,
                0L,
                phase,
                0,
                entryId,
                null,
                null,
                snapshot,
                TurnSnapshot.initial(0),
                RunAccounting.ZERO,
                OutputProgress.none(),
                PendingQueues.empty());
        return store.start(new StartRunCommand(
                sessionKey,
                header.version(),
                header.tipEntryId(),
                EntryBatch.single(userEntry),
                run,
                checkpoint,
                "seed-op-" + runId,
                "fp-" + runId,
                fence,
                List.of()));
    }

    /** Returns a copy of {@code checkpoint} with overridden revision and expected tip. */
    private static RunCheckpoint withRevisionAndTip(
            RunCheckpoint base, long revision, String expectedTip) {
        return new RunCheckpoint(
                base.key(),
                revision,
                base.phase(),
                base.turnIndex(),
                expectedTip,
                base.assistantEntryId(),
                base.batchId(),
                base.profile(),
                base.turn(),
                base.accounting(),
                base.output(),
                base.queues());
    }

    /** Sleeps briefly without leaking interrupted status across tests. */
    private static void sleepMillis(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
    }
}
