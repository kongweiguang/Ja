/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.phase10;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.context.CompactionOutcome;
import io.github.kongweiguang.ja.agent.context.ContextManager;
import io.github.kongweiguang.ja.agent.context.ContextPolicy;
import io.github.kongweiguang.ja.agent.context.DefaultTokenEstimator;
import io.github.kongweiguang.ja.agent.event.AgentEvent;
import io.github.kongweiguang.ja.agent.execution.ExecutionPhase;
import io.github.kongweiguang.ja.agent.execution.OutputProgress;
import io.github.kongweiguang.ja.agent.execution.PendingQueues;
import io.github.kongweiguang.ja.agent.execution.RunCheckpoint;
import io.github.kongweiguang.ja.agent.execution.TurnSnapshot;
import io.github.kongweiguang.ja.agent.execution.intent.OutcomeDisposition;
import io.github.kongweiguang.ja.agent.execution.intent.OutcomeResolutionRequest;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntent;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntentState;
import io.github.kongweiguang.ja.agent.execution.internal.PreparedToolBatch;
import io.github.kongweiguang.ja.agent.execution.internal.RecoveryValidator;
import io.github.kongweiguang.ja.agent.execution.internal.RunEngine;
import io.github.kongweiguang.ja.agent.execution.internal.RunRecoveryScanner;
import io.github.kongweiguang.ja.agent.execution.internal.ToolBatchExecutor;
import io.github.kongweiguang.ja.agent.execution.internal.ToolBatchPreflight;
import io.github.kongweiguang.ja.agent.governance.CostEstimator;
import io.github.kongweiguang.ja.agent.governance.ExecutionAdmissionController;
import io.github.kongweiguang.ja.agent.governance.ExecutionAdmissionPolicy;
import io.github.kongweiguang.ja.agent.governance.LoopGuardPolicy;
import io.github.kongweiguang.ja.agent.governance.RunAccounting;
import io.github.kongweiguang.ja.agent.governance.RunBudget;
import io.github.kongweiguang.ja.agent.run.QueueDrainMode;
import io.github.kongweiguang.ja.agent.middleware.GuardrailDecision;
import io.github.kongweiguang.ja.agent.middleware.ToolGuardrail;
import io.github.kongweiguang.ja.agent.output.OutputContract;
import io.github.kongweiguang.ja.agent.output.StructuredOutputCoordinator;
import io.github.kongweiguang.ja.agent.phase9.Phase9TestFixtures;
import io.github.kongweiguang.ja.agent.profile.RequestPlanner;
import io.github.kongweiguang.ja.agent.profile.RunProfile;
import io.github.kongweiguang.ja.agent.profile.RunProfileSnapshot;
import io.github.kongweiguang.ja.agent.run.AgentResult;
import io.github.kongweiguang.ja.agent.run.ExecutionFence;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.session.EntryBatch;
import io.github.kongweiguang.ja.agent.session.EntryType;
import io.github.kongweiguang.ja.agent.session.SessionConflictException;
import io.github.kongweiguang.ja.agent.session.SessionEntry;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.store.CancelRequest;
import io.github.kongweiguang.ja.agent.store.CancelResult;
import io.github.kongweiguang.ja.agent.store.RecoveryCursor;
import io.github.kongweiguang.ja.agent.store.RenewResult;
import io.github.kongweiguang.ja.agent.store.RunExecutionStore;
import io.github.kongweiguang.ja.agent.store.RunStatus;
import io.github.kongweiguang.ja.agent.store.StoredOperation;
import io.github.kongweiguang.ja.agent.store.StoredRun;
import io.github.kongweiguang.ja.agent.store.codec.MessageCodec;
import io.github.kongweiguang.ja.agent.store.command.ChildRunAdmission;
import io.github.kongweiguang.ja.agent.store.command.CommitResult;
import io.github.kongweiguang.ja.agent.store.command.RunCommit;
import io.github.kongweiguang.ja.agent.store.command.StartRunCommand;
import io.github.kongweiguang.ja.agent.store.local.InMemoryAgentStore;
import io.github.kongweiguang.ja.agent.subrun.SubRunPolicy;
import io.github.kongweiguang.ja.agent.subrun.SubRunToolSupport;
import io.github.kongweiguang.ja.agent.suspension.ApprovalPolicy;
import io.github.kongweiguang.ja.agent.suspension.AskUserTool;
import io.github.kongweiguang.ja.agent.suspension.ChildOutcomeSummary;
import io.github.kongweiguang.ja.agent.suspension.ChildWaitRequest;
import io.github.kongweiguang.ja.agent.suspension.ChildWaitResult;
import io.github.kongweiguang.ja.agent.suspension.DefaultApprovalArgumentProjector;
import io.github.kongweiguang.ja.agent.suspension.InputRequest;
import io.github.kongweiguang.ja.agent.suspension.InputSubmission;
import io.github.kongweiguang.ja.agent.suspension.ItemState;
import io.github.kongweiguang.ja.agent.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.agent.suspension.SuspensionItem;
import io.github.kongweiguang.ja.agent.suspension.SuspensionService;
import io.github.kongweiguang.ja.agent.suspension.SuspensionState;
import io.github.kongweiguang.ja.agent.tool.AgentTool;
import io.github.kongweiguang.ja.agent.tool.ReplayPolicy;
import io.github.kongweiguang.ja.agent.tool.ToolCatalog;
import io.github.kongweiguang.ja.agent.tool.ToolExecutionMode;
import io.github.kongweiguang.ja.agent.tool.ToolExecutionPolicy;
import io.github.kongweiguang.ja.agent.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.tool.ToolOutcomeUnknownException;
import io.github.kongweiguang.ja.agent.tool.ToolResult;
import io.github.kongweiguang.ja.agent.tool.internal.NetworkntJsonSchemaValidator;
import io.github.kongweiguang.ja.agent.trace.ExecutionTraceBridge;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JsonArray;
import io.github.kongweiguang.ja.ai.json.JsonBoolean;
import io.github.kongweiguang.ja.ai.json.JsonNull;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.json.JsonString;
import io.github.kongweiguang.ja.ai.media.AttachmentPolicy;
import io.github.kongweiguang.ja.ai.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.PromptCachePolicy;
import io.github.kongweiguang.ja.ai.model.StopReason;
import io.github.kongweiguang.ja.ai.model.TextContent;
import io.github.kongweiguang.ja.ai.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.model.ToolCall;
import io.github.kongweiguang.ja.ai.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.model.Usage;
import io.github.kongweiguang.ja.ai.model.UserMessage;
import io.github.kongweiguang.ja.ai.spi.FallbackModelRouter;
import io.github.kongweiguang.ja.ai.spi.ProviderRegistry;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.stream.CancellationTokenSource;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/**
 * Fault-injection tests for Phase 10 final hardening invariants:
 * P0-A intent-persistence failure isolation, P1-E cancelled suspension recovery scanning,
 * P1-F atomic {@code CommitToolBatch(FINALIZE_RUN)} terminal metadata, P1-G unified tool budget
 * reservation/settlement, P1-H forced approval on built-in suspension tools, P1-C expired
 * {@code CHILD_WAIT} partial outcome delivery, and P2-C unified {@code ChildWaitResult} encoding.
 *
 * @author kongweiguang
 */
class Phase10FinalHardeningTest {
    private static final Instant BASE_TIME = Instant.parse("2026-04-15T10:00:00Z");

    /** P0-A: persistence failure in onOutcome escapes both sequential and parallel modes without retry. */
    @Test
    void intentPersistenceFailurePropagatesWithoutConvertingToToolError() {
        for (ToolExecutionMode mode : List.of(ToolExecutionMode.SEQUENTIAL, ToolExecutionMode.PARALLEL)) {
            AgentTool tool = Phase9TestFixtures.tool(
                    "charge_card",
                    ToolFlags.builder()
                            .readOnly(false)
                            .concurrencySafe(mode == ToolExecutionMode.PARALLEL)
                            .replayPolicy(ReplayPolicy.NEVER)
                            .build(),
                    (ctx, args) -> CompletableFuture.completedFuture(ToolResult.text("charged")));
            ToolCatalog catalog = new ToolCatalog().register(tool).freeze();
            RunKey runKey = RunKey.of(new SessionKey("t", "u", "p0a-" + mode.name()), "r-p0a");
            ToolIntent intent = preparedIntent(
                    runKey,
                    "batch-p0a",
                    0,
                    "call-1",
                    "charge_card",
                    ToolBatchPreflight.computeToolFingerprint(tool, ApprovalPolicy.defaults()),
                    ReplayPolicy.NEVER,
                    1L,
                    BASE_TIME);
            AtomicInteger onOutcomeCalls = new AtomicInteger();
            ToolBatchExecutor.IntentLifecycleListener failingListener =
                    new ToolBatchExecutor.IntentLifecycleListener() {
                        @Override
                        public void onRunning(ToolIntent runningIntent, int attempt) {
                            // Persisted cleanly before tool invocation.
                        }

                        @Override
                        public void onOutcome(ToolIntent updatedIntent) {
                            onOutcomeCalls.incrementAndGet();
                            throw new ToolBatchExecutor.IntentPersistenceException("db write failed");
                        }
                    };

            ToolBatchExecutor executor = new ToolBatchExecutor();
            ToolExecutionPolicy policy =
                    new ToolExecutionPolicy(Duration.ofSeconds(5L), mode, 2, 1);

            assertThrows(
                    ToolBatchExecutor.IntentPersistenceException.class,
                    () -> executor.execute(
                            runKey,
                            List.of(intent),
                            catalog,
                            policy,
                            CancellationToken.none(),
                            true,
                            event -> {
                            },
                            failingListener));
            assertEquals(1, onOutcomeCalls.get(), "onOutcome must not be retried as FAILED in " + mode);
        }
    }

    /** P0-A(a): single-commit onOutcome fault parks BOTH intent and run in OUTCOME_UNKNOWN so reconciliation succeeds. */
    @Test
    void runEngineParksOutcomeUnknownWhenOutcomePersistenceFails() {
        Phase9TestFixtures.MutableClock clock = new Phase9TestFixtures.MutableClock(BASE_TIME);
        InMemoryAgentStore backing = new InMemoryAgentStore(clock);
        AtomicBoolean failOutcome = new AtomicBoolean(true);
        AtomicBoolean finishCalled = new AtomicBoolean(false);
        RunExecutionStore store = new FaultingRunStore(backing, commit -> {
            if (commit instanceof RunCommit.CommitToolIntentResult && failOutcome.compareAndSet(true, false)) {
                return new IllegalStateException("transient store outage");
            }
            if (commit instanceof RunCommit.FinishRun) {
                finishCalled.set(true);
            }
            return null;
        });

        ModelRef model = ModelRef.mock("test-model");
        SessionKey sessionKey = new SessionKey("t", "u", "s-p0a-park");
        RunProfileSnapshot snapshot = defaultSnapshot(model, sessionKey, RunBudget.unlimited());
        AgentTool tool = Phase9TestFixtures.tool(
                "send_email",
                ToolFlags.builder().readOnly(false).replayPolicy(ReplayPolicy.NEVER).build(),
                (ctx, args) -> CompletableFuture.completedFuture(ToolResult.text("sent")));
        ToolCatalog catalog = new ToolCatalog().register(tool).freeze();
        CommitResult started = seedRunWithToolCalls(
                backing,
                sessionKey,
                "run-p0a-park",
                snapshot,
                List.of(ToolCall.of("c1", "send_email", JsonObject.empty())),
                clock);
        ToolIntent intent = preparedIntent(
                started.run().key(),
                "batch-p0a-park",
                0,
                "c1",
                "send_email",
                ToolBatchPreflight.computeToolFingerprint(tool, ApprovalPolicy.defaults()),
                ReplayPolicy.NEVER,
                started.run().fence().generation(),
                clock.instant());
        CommitResult ready = commitExecuteToolsBatch(
                backing, started, "batch-p0a-park", List.of(intent), null, clock);

        RunEngine engine = newEngine(backing, store, new Phase9TestFixtures.ScriptedProvider(), clock);
        AtomicReference<AgentResult<?>> terminal = new AtomicReference<>();
        AtomicReference<RunState> lastState = new AtomicReference<>();
        engine.advance(minimalHandle(started.run().key(), catalog, terminal, lastState, CancellationToken.none()), ready.run().fence());

        assertFalse(finishCalled.get(), "FinishRun must not be called when onOutcome failed");
        StoredRun parkedRun = backing.findRun(started.run().key()).orElseThrow();
        assertEquals(RunState.OUTCOME_UNKNOWN, parkedRun.state());
        assertEquals(RunState.OUTCOME_UNKNOWN, lastState.get());
        RunCheckpoint parkedCp = backing.findCheckpoint(started.run().key()).orElseThrow();
        ToolIntent parkedIntent = backing.findIntents(started.run().key(), "batch-p0a-park").getFirst();
        assertEquals(ToolIntentState.OUTCOME_UNKNOWN, parkedIntent.state());

        CommitResult resolved = commitResolveUnknownOutcome(
                backing,
                parkedRun,
                parkedCp,
                parkedIntent,
                OutcomeDisposition.CONFIRM_SUCCEEDED,
                ToolResult.text("sent"),
                "op-p0a-res-1",
                clock);
        assertEquals(RunState.RUNNING, resolved.run().state());
        assertEquals(
                ToolIntentState.SUCCEEDED,
                backing.findIntents(started.run().key(), "batch-p0a-park").getFirst().state());
    }

    /** P0-A(b): persistent CommitToolIntentResult outage never strands (run=OUTCOME_UNKNOWN, intent=RUNNING). */
    @Test
    void persistentIntentOutcomeOutageNeverAdvancesRunToOutcomeUnknown() {
        Phase9TestFixtures.MutableClock clock = new Phase9TestFixtures.MutableClock(BASE_TIME);
        InMemoryAgentStore backing = new InMemoryAgentStore(clock);
        AtomicBoolean advanceUnknownAttempted = new AtomicBoolean(false);
        AtomicBoolean finishCalled = new AtomicBoolean(false);
        RunExecutionStore store = new FaultingRunStore(backing, commit -> {
            if (commit instanceof RunCommit.CommitToolIntentResult) {
                return new IllegalStateException("persistent intent table outage");
            }
            if (commit instanceof RunCommit.AdvancePhase adv && adv.targetState() == RunState.OUTCOME_UNKNOWN) {
                advanceUnknownAttempted.set(true);
            }
            if (commit instanceof RunCommit.FinishRun) {
                finishCalled.set(true);
            }
            return null;
        });

        ModelRef model = ModelRef.mock("test-model");
        SessionKey sessionKey = new SessionKey("t", "u", "s-p0a-intent-outage");
        RunProfileSnapshot snapshot = defaultSnapshot(model, sessionKey, RunBudget.unlimited());
        AgentTool tool = Phase9TestFixtures.tool(
                "send_email",
                ToolFlags.builder().readOnly(false).replayPolicy(ReplayPolicy.NEVER).build(),
                (ctx, args) -> CompletableFuture.completedFuture(ToolResult.text("sent")));
        ToolCatalog catalog = new ToolCatalog().register(tool).freeze();
        CommitResult started = seedRunWithToolCalls(
                backing,
                sessionKey,
                "run-p0a-intent-outage",
                snapshot,
                List.of(ToolCall.of("c1", "send_email", JsonObject.empty())),
                clock);
        ToolIntent intent = preparedIntent(
                started.run().key(),
                "batch-p0a-intent-outage",
                0,
                "c1",
                "send_email",
                ToolBatchPreflight.computeToolFingerprint(tool, ApprovalPolicy.defaults()),
                ReplayPolicy.NEVER,
                started.run().fence().generation(),
                clock.instant());
        CommitResult ready = commitExecuteToolsBatch(
                backing, started, "batch-p0a-intent-outage", List.of(intent), null, clock);

        RunEngine engine = newEngine(backing, store, new Phase9TestFixtures.ScriptedProvider(), clock);
        engine.advance(
                minimalHandle(started.run().key(), catalog, new AtomicReference<>(), new AtomicReference<>(), CancellationToken.none()),
                ready.run().fence());

        assertFalse(finishCalled.get());
        assertFalse(advanceUnknownAttempted.get(), "Must not advance run to OUTCOME_UNKNOWN while intent is still RUNNING");
        assertEquals(RunState.RUNNING, backing.findRun(started.run().key()).orElseThrow().state());
        assertTrue(backing.findCheckpoint(started.run().key()).isPresent());
        assertEquals(
                ToolIntentState.RUNNING,
                backing.findIntents(started.run().key(), "batch-p0a-intent-outage").getFirst().state());
    }

    /** Round 4 P0: pre-dispatch RecordToolIntentRunning failure leaves run RUNNING with PREPARED intent instead of stranding in OUTCOME_UNKNOWN. */
    @Test
    void preDispatchIntentRunningFailureDoesNotAdvanceRunToOutcomeUnknown() {
        Phase9TestFixtures.MutableClock clock = new Phase9TestFixtures.MutableClock(BASE_TIME);
        InMemoryAgentStore backing = new InMemoryAgentStore(clock);
        AtomicBoolean advanceUnknownAttempted = new AtomicBoolean(false);
        AtomicBoolean finishCalled = new AtomicBoolean(false);
        AtomicInteger executions = new AtomicInteger();
        RunExecutionStore store = new FaultingRunStore(backing, commit -> {
            if (commit instanceof RunCommit.RecordToolIntentRunning) {
                return new IllegalStateException("pre-dispatch running write failed");
            }
            if (commit instanceof RunCommit.AdvancePhase adv && adv.targetState() == RunState.OUTCOME_UNKNOWN) {
                advanceUnknownAttempted.set(true);
            }
            if (commit instanceof RunCommit.FinishRun) {
                finishCalled.set(true);
            }
            return null;
        });

        ModelRef model = ModelRef.mock("test-model");
        SessionKey sessionKey = new SessionKey("t", "u", "s-r4-p0-predispatch");
        RunProfileSnapshot snapshot = defaultSnapshot(model, sessionKey, RunBudget.builder().maxToolCalls(1).build());
        AgentTool tool = Phase9TestFixtures.tool(
                "send_email",
                ToolFlags.builder().readOnly(false).replayPolicy(ReplayPolicy.NEVER).build(),
                (ctx, args) -> {
                    executions.incrementAndGet();
                    return CompletableFuture.completedFuture(ToolResult.text("sent"));
                });
        ToolCatalog catalog = new ToolCatalog().register(tool).freeze();
        CommitResult started = seedRunWithToolCalls(
                backing,
                sessionKey,
                "run-r4-p0-predispatch",
                snapshot,
                List.of(ToolCall.of("c1", "send_email", JsonObject.empty())),
                clock);
        ToolIntent intent = preparedIntent(
                started.run().key(),
                "batch-r4-p0",
                0,
                "c1",
                "send_email",
                ToolBatchPreflight.computeToolFingerprint(tool, ApprovalPolicy.defaults()),
                ReplayPolicy.NEVER,
                started.run().fence().generation(),
                clock.instant());
        CommitResult ready = commitExecuteToolsBatch(
                backing, started, "batch-r4-p0", List.of(intent), null, clock);

        RunEngine engine = newEngine(backing, store, new Phase9TestFixtures.ScriptedProvider(), clock);
        AtomicReference<RunState> lastState = new AtomicReference<>();
        engine.advance(
                minimalHandle(started.run().key(), catalog, new AtomicReference<>(), lastState, CancellationToken.none()),
                ready.run().fence());

        assertEquals(0, executions.get(), "Tool must not dispatch when RecordToolIntentRunning fails");
        assertFalse(finishCalled.get(), "FinishRun must not run on intent persistence failure");
        assertFalse(advanceUnknownAttempted.get(), "Must not advance run to OUTCOME_UNKNOWN with no OUTCOME_UNKNOWN intent");
        assertEquals(RunState.RUNNING, backing.findRun(started.run().key()).orElseThrow().state());
        assertEquals(RunState.RUNNING, lastState.get());
        assertTrue(backing.findCheckpoint(started.run().key()).isPresent());
        ToolIntent storedIntent = backing.findIntents(started.run().key(), "batch-r4-p0").getFirst();
        assertEquals(ToolIntentState.PREPARED, storedIntent.state());
        assertEquals(0, storedIntent.attempt());
    }

    /** Round 4 P1: post-dispatch CommitToolIntentResult failure settles toolCalls before parking so reconciliation blocks a 2nd call. */
    @Test
    void postDispatchOutcomePersistenceFailureSettlesToolBudgetBeforeParking() {
        Phase9TestFixtures.MutableClock clock = new Phase9TestFixtures.MutableClock(BASE_TIME);
        InMemoryAgentStore backing = new InMemoryAgentStore(clock);
        AtomicBoolean failOutcome = new AtomicBoolean(true);
        AtomicInteger executions = new AtomicInteger();
        RunExecutionStore store = new FaultingRunStore(backing, commit -> {
            if (commit instanceof RunCommit.CommitToolIntentResult && failOutcome.compareAndSet(true, false)) {
                return new IllegalStateException("transient outcome write failure");
            }
            return null;
        });

        AgentTool chargeTool = Phase9TestFixtures.tool(
                "charge_card",
                ToolFlags.builder().readOnly(false).replayPolicy(ReplayPolicy.NEVER).build(),
                (ctx, args) -> {
                    executions.incrementAndGet();
                    return CompletableFuture.completedFuture(ToolResult.text("charged"));
                });
        ToolCatalog catalog = new ToolCatalog().register(chargeTool).freeze();
        ModelRef model = ModelRef.mock("test-model");
        SessionKey sessionKey = new SessionKey("t", "u", "s-r4-p1-budget");
        RunBudget oneToolBudget = RunBudget.builder().maxToolCalls(1).build();
        RunProfileSnapshot snapshot = defaultSnapshot(model, sessionKey, oneToolBudget);
        CommitResult started = seedRunWithToolCalls(
                backing,
                sessionKey,
                "run-r4-p1-budget",
                snapshot,
                List.of(ToolCall.of("c1", "charge_card", JsonObject.empty())),
                clock);
        ToolIntent intent = preparedIntent(
                started.run().key(),
                "batch-r4-p1",
                0,
                "c1",
                "charge_card",
                ToolBatchPreflight.computeToolFingerprint(chargeTool, ApprovalPolicy.defaults()),
                ReplayPolicy.NEVER,
                started.run().fence().generation(),
                clock.instant());
        CommitResult ready = commitExecuteToolsBatch(
                backing, started, "batch-r4-p1", List.of(intent), null, clock);

        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueToolCall("c2", "charge_card", JsonObject.empty());
        RunEngine engine = newEngine(backing, store, provider, clock);
        AtomicReference<AgentResult<?>> terminal = new AtomicReference<>();
        AtomicReference<RunState> lastState = new AtomicReference<>();
        engine.advance(
                minimalHandle(started.run().key(), catalog, terminal, lastState, CancellationToken.none()),
                ready.run().fence());

        StoredRun parkedRun = backing.findRun(started.run().key()).orElseThrow();
        RunCheckpoint parkedCp = backing.findCheckpoint(started.run().key()).orElseThrow();
        ToolIntent parkedIntent = backing.findIntents(started.run().key(), "batch-r4-p1").getFirst();
        assertEquals(RunState.OUTCOME_UNKNOWN, parkedRun.state());
        assertEquals(ToolIntentState.OUTCOME_UNKNOWN, parkedIntent.state());
        assertEquals(1, parkedCp.accounting().toolCalls(), "Dispatched call must be settled before parking");

        CommitResult resolved = commitResolveUnknownOutcome(
                backing,
                parkedRun,
                parkedCp,
                parkedIntent,
                OutcomeDisposition.CONFIRM_SUCCEEDED,
                ToolResult.text("charged"),
                "op-r4-p1-res",
                clock);
        ExecutionFence resumedFence = resolved.run().fence() != null
                ? resolved.run().fence()
                : backing.claim(
                        started.run().key(),
                        "owner-resume",
                        clock.instant(),
                        clock.instant().plus(Duration.ofMinutes(5L))).orElseThrow();
        engine.advance(
                minimalHandle(started.run().key(), catalog, terminal, lastState, CancellationToken.none()),
                resumedFence);

        assertNotNull(terminal.get());
        assertEquals(RunState.FAILED, terminal.get().state());
        assertEquals(JaErrorCode.BUDGET_EXCEEDED, terminal.get().failure().errorCode());
        assertEquals(1, terminal.get().accounting().toolCalls());
        assertEquals(1, executions.get(), "Second tool call must be blocked by maxToolCalls=1");
    }

    /** Round 5 P1: transient findIntents failure after post-dispatch outcome write error still settles budget. */
    @Test
    void postDispatchOutcomeFailureWithTransientFindIntentsErrorStillSettlesBudget() {
        Phase9TestFixtures.MutableClock clock = new Phase9TestFixtures.MutableClock(BASE_TIME);
        InMemoryAgentStore backing = new InMemoryAgentStore(clock);
        AtomicBoolean failOutcome = new AtomicBoolean(true);
        AtomicBoolean failReloadOnce = new AtomicBoolean(false);
        AtomicInteger executions = new AtomicInteger();
        RunExecutionStore store = new FaultingRunStore(backing, commit -> {
            if (commit instanceof RunCommit.CommitToolIntentResult && failOutcome.compareAndSet(true, false)) {
                failReloadOnce.set(true);
                return new IllegalStateException("transient outcome write failure");
            }
            return null;
        }) {
            @Override
            public List<ToolIntent> findIntents(RunKey runKey, String batchId) {
                if (failReloadOnce.compareAndSet(true, false)) {
                    throw new IllegalStateException("transient findIntents outage");
                }
                return super.findIntents(runKey, batchId);
            }
        };

        AgentTool chargeTool = Phase9TestFixtures.tool(
                "charge_card",
                ToolFlags.builder().readOnly(false).replayPolicy(ReplayPolicy.NEVER).build(),
                (ctx, args) -> {
                    executions.incrementAndGet();
                    return CompletableFuture.completedFuture(ToolResult.text("charged"));
                });
        ToolCatalog catalog = new ToolCatalog().register(chargeTool).freeze();
        ModelRef model = ModelRef.mock("test-model");
        SessionKey sessionKey = new SessionKey("t", "u", "s-r5-p1-reload");
        RunProfileSnapshot snapshot = defaultSnapshot(model, sessionKey, RunBudget.builder().maxToolCalls(1).build());
        CommitResult started = seedRunWithToolCalls(
                backing,
                sessionKey,
                "run-r5-p1-reload",
                snapshot,
                List.of(ToolCall.of("c1", "charge_card", JsonObject.empty())),
                clock);
        ToolIntent intent = preparedIntent(
                started.run().key(),
                "batch-r5-p1-reload",
                0,
                "c1",
                "charge_card",
                ToolBatchPreflight.computeToolFingerprint(chargeTool, ApprovalPolicy.defaults()),
                ReplayPolicy.NEVER,
                started.run().fence().generation(),
                clock.instant());
        CommitResult ready = commitExecuteToolsBatch(
                backing, started, "batch-r5-p1-reload", List.of(intent), null, clock);

        RunEngine engine = newEngine(backing, store, new Phase9TestFixtures.ScriptedProvider(), clock);
        engine.advance(
                minimalHandle(started.run().key(), catalog, new AtomicReference<>(), new AtomicReference<>(), CancellationToken.none()),
                ready.run().fence());

        assertEquals(1, executions.get());
        StoredRun parkedRun = backing.findRun(started.run().key()).orElseThrow();
        RunCheckpoint parkedCp = backing.findCheckpoint(started.run().key()).orElseThrow();
        assertEquals(RunState.OUTCOME_UNKNOWN, parkedRun.state());
        assertEquals(1, parkedCp.accounting().toolCalls(),
                "Confirmed dispatch tracking must settle toolCalls even when findIntents fails transiently");
    }

    /** Round 5 P1: replay-safe post-dispatch outcome failure persists consumed toolCalls before recovery-only exit. */
    @Test
    void safeToolOutcomePersistenceFailurePersistsToolCallsBeforeRecoveryExit() {
        Phase9TestFixtures.MutableClock clock = new Phase9TestFixtures.MutableClock(BASE_TIME);
        InMemoryAgentStore backing = new InMemoryAgentStore(clock);
        AtomicBoolean failOutcome = new AtomicBoolean(true);
        AtomicInteger executions = new AtomicInteger();
        RunExecutionStore store = new FaultingRunStore(backing, commit -> {
            if (commit instanceof RunCommit.CommitToolIntentResult && failOutcome.compareAndSet(true, false)) {
                return new IllegalStateException("transient safe outcome write failure");
            }
            return null;
        });

        AgentTool readTool = Phase9TestFixtures.tool(
                "read_item",
                ToolFlags.builder().readOnly(true).replayPolicy(ReplayPolicy.SAFE).build(),
                (ctx, args) -> {
                    executions.incrementAndGet();
                    return CompletableFuture.completedFuture(ToolResult.text("data"));
                });
        ToolCatalog catalog = new ToolCatalog().register(readTool).freeze();
        ModelRef model = ModelRef.mock("test-model");
        SessionKey sessionKey = new SessionKey("t", "u", "s-r5-p1-safe");
        RunProfileSnapshot snapshot = defaultSnapshot(model, sessionKey, RunBudget.builder().maxToolCalls(1).build());
        CommitResult started = seedRunWithToolCalls(
                backing,
                sessionKey,
                "run-r5-p1-safe",
                snapshot,
                List.of(ToolCall.of("c1", "read_item", JsonObject.empty())),
                clock);
        ToolIntent intent = preparedIntent(
                started.run().key(),
                "batch-r5-p1-safe",
                0,
                "c1",
                "read_item",
                ToolBatchPreflight.computeToolFingerprint(readTool, ApprovalPolicy.defaults()),
                ReplayPolicy.SAFE,
                started.run().fence().generation(),
                clock.instant());
        CommitResult ready = commitExecuteToolsBatch(
                backing, started, "batch-r5-p1-safe", List.of(intent), null, clock);

        RunEngine engine = newEngine(backing, store, new Phase9TestFixtures.ScriptedProvider(), clock);
        engine.advance(
                minimalHandle(started.run().key(), catalog, new AtomicReference<>(), new AtomicReference<>(), CancellationToken.none()),
                ready.run().fence());

        assertEquals(1, executions.get());
        StoredRun after = backing.findRun(started.run().key()).orElseThrow();
        RunCheckpoint cp = backing.findCheckpoint(started.run().key()).orElseThrow();
        assertEquals(RunState.RUNNING, after.state(), "SAFE tool failure must stay recoverable");
        assertEquals(1, cp.accounting().toolCalls(),
                "Recovery-only exit must durably persist consumed toolCalls budget");
    }

    /** P1-1: OUTCOME_UNKNOWN settles dispatched toolCalls before parking so CONFIRM_SUCCEEDED cannot exceed maxToolCalls. */
    @Test
    void outcomeUnknownReconciliationAccountsToolBudgetAndBlocksSecondCall() {
        Phase9TestFixtures.MutableClock clock = new Phase9TestFixtures.MutableClock(BASE_TIME);
        InMemoryAgentStore store = new InMemoryAgentStore(clock);
        AtomicInteger executions = new AtomicInteger();
        AgentTool chargeTool = Phase9TestFixtures.tool(
                "charge_card",
                ToolFlags.builder().readOnly(false).replayPolicy(ReplayPolicy.NEVER).build(),
                (ctx, args) -> {
                    executions.incrementAndGet();
                    return CompletableFuture.failedFuture(new ToolOutcomeUnknownException("gateway timeout"));
                });
        ToolCatalog catalog = new ToolCatalog().register(chargeTool).freeze();
        ModelRef model = ModelRef.mock("test-model");
        SessionKey sessionKey = new SessionKey("t", "u", "s-p1-1-budget");
        RunBudget oneToolBudget = RunBudget.builder().maxToolCalls(1).build();
        RunProfileSnapshot snapshot = defaultSnapshot(model, sessionKey, oneToolBudget);
        CommitResult started = seedRunWithToolCalls(
                store,
                sessionKey,
                "run-p1-1-budget",
                snapshot,
                List.of(ToolCall.of("c1", "charge_card", JsonObject.empty())),
                clock);
        ToolIntent intent = preparedIntent(
                started.run().key(),
                "batch-p1-1",
                0,
                "c1",
                "charge_card",
                ToolBatchPreflight.computeToolFingerprint(chargeTool, ApprovalPolicy.defaults()),
                ReplayPolicy.NEVER,
                started.run().fence().generation(),
                clock.instant());
        CommitResult ready = commitExecuteToolsBatch(
                store, started, "batch-p1-1", List.of(intent), null, clock);

        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueToolCall("c2", "charge_card", JsonObject.empty());
        RunEngine engine = newEngine(store, store, provider, clock);
        AtomicReference<AgentResult<?>> terminal = new AtomicReference<>();
        AtomicReference<RunState> lastState = new AtomicReference<>();
        engine.advance(
                minimalHandle(started.run().key(), catalog, terminal, lastState, CancellationToken.none()),
                ready.run().fence());

        StoredRun parkedRun = store.findRun(started.run().key()).orElseThrow();
        RunCheckpoint parkedCp = store.findCheckpoint(started.run().key()).orElseThrow();
        ToolIntent parkedIntent = store.findIntents(started.run().key(), "batch-p1-1").getFirst();
        assertEquals(RunState.OUTCOME_UNKNOWN, parkedRun.state());
        assertEquals(ToolIntentState.OUTCOME_UNKNOWN, parkedIntent.state());
        assertEquals(1, parkedCp.accounting().toolCalls(), "Dispatched call must be accounted before parking");

        CommitResult resolved = commitResolveUnknownOutcome(
                store,
                parkedRun,
                parkedCp,
                parkedIntent,
                OutcomeDisposition.CONFIRM_SUCCEEDED,
                ToolResult.text("charged"),
                "op-p1-1-res",
                clock);
        ExecutionFence resumedFence = resolved.run().fence() != null
                ? resolved.run().fence()
                : store.claim(
                        started.run().key(),
                        "owner-resume",
                        clock.instant(),
                        clock.instant().plus(Duration.ofMinutes(5L))).orElseThrow();
        engine.advance(
                minimalHandle(started.run().key(), catalog, terminal, lastState, CancellationToken.none()),
                resumedFence);

        assertNotNull(terminal.get());
        assertEquals(RunState.FAILED, terminal.get().state());
        assertEquals(JaErrorCode.BUDGET_EXCEEDED, terminal.get().failure().errorCode());
        assertEquals(1, terminal.get().accounting().toolCalls());
        assertEquals(1, executions.get(), "Second tool call must be blocked by maxToolCalls=1");
    }

    /** P1-1 recovery boundary: a confirmed tool result stays charged when batch closure is lost. */
    @Test
    void crashAfterToolIntentResultKeepsBudgetChargeAndBlocksNextTool() {
        Phase9TestFixtures.MutableClock clock = new Phase9TestFixtures.MutableClock(BASE_TIME);
        InMemoryAgentStore backing = new InMemoryAgentStore(clock);
        AtomicBoolean failBatchClose = new AtomicBoolean(true);
        RunExecutionStore faulting = new FaultingRunStore(backing, commit -> {
            if (commit instanceof RunCommit.CommitToolBatch && failBatchClose.compareAndSet(true, false)) {
                return new SessionConflictException("s-p1-1-crash-budget", "simulated worker loss after result commit");
            }
            return null;
        });
        AtomicInteger firstCalls = new AtomicInteger();
        AtomicInteger secondCalls = new AtomicInteger();
        AgentTool firstTool = Phase9TestFixtures.tool(
                "charge_first",
                ToolFlags.builder().readOnly(false).replayPolicy(ReplayPolicy.NEVER).build(),
                (context, arguments) -> {
                    firstCalls.incrementAndGet();
                    return CompletableFuture.completedFuture(ToolResult.text("first charged"));
                });
        AgentTool secondTool = Phase9TestFixtures.tool(
                "charge_second",
                ToolFlags.builder().readOnly(false).replayPolicy(ReplayPolicy.NEVER).build(),
                (context, arguments) -> {
                    secondCalls.incrementAndGet();
                    return CompletableFuture.completedFuture(ToolResult.text("second charged"));
                });
        ToolCatalog catalog = new ToolCatalog().register(firstTool).register(secondTool).freeze();
        ModelRef model = ModelRef.mock("test-model");
        SessionKey sessionKey = new SessionKey("t", "u", "s-p1-1-crash-budget");
        RunProfileSnapshot snapshot = defaultSnapshot(
                model, sessionKey, RunBudget.builder().maxToolCalls(1).build());
        CommitResult started = seedRunWithToolCalls(
                backing,
                sessionKey,
                "run-p1-1-crash-budget",
                snapshot,
                List.of(ToolCall.of("c1", "charge_first", JsonObject.empty())),
                clock);
        ToolIntent firstIntent = preparedIntent(
                started.run().key(),
                "batch-p1-1-crash",
                0,
                "c1",
                "charge_first",
                ToolBatchPreflight.computeToolFingerprint(firstTool, ApprovalPolicy.defaults()),
                ReplayPolicy.NEVER,
                started.run().fence().generation(),
                clock.instant());
        CommitResult ready = commitExecuteToolsBatch(
                backing, started, "batch-p1-1-crash", List.of(firstIntent), null, clock);
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueToolCall("c2", "charge_second", JsonObject.empty());
        RunEngine interruptedEngine = newEngine(backing, faulting, provider, clock);
        AtomicReference<AgentResult<?>> firstTerminal = new AtomicReference<>();
        AtomicReference<RunState> firstState = new AtomicReference<>();
        interruptedEngine.advance(
                minimalHandle(started.run().key(), catalog, firstTerminal, firstState, CancellationToken.none()),
                ready.run().fence());

        StoredRun afterCrash = backing.findRun(started.run().key()).orElseThrow();
        RunCheckpoint checkpointAfterCrash = backing.findCheckpoint(started.run().key()).orElseThrow();
        assertEquals(1, afterCrash.accounting().toolCalls());
        assertEquals(1, checkpointAfterCrash.accounting().toolCalls());
        assertEquals(ToolIntentState.SUCCEEDED,
                backing.findIntents(started.run().key(), "batch-p1-1-crash").getFirst().state());
        assertNull(firstTerminal.get());

        clock.advance(Duration.ofMinutes(6L));
        ExecutionFence recoveredFence = backing.claim(
                started.run().key(),
                "owner-recovery",
                clock.instant(),
                clock.instant().plus(Duration.ofMinutes(5L))).orElseThrow();
        RunEngine recoveryEngine = newEngine(backing, backing, provider, clock);
        AtomicReference<AgentResult<?>> terminal = new AtomicReference<>();
        AtomicReference<RunState> lastState = new AtomicReference<>();
        recoveryEngine.advance(
                minimalHandle(started.run().key(), catalog, terminal, lastState, CancellationToken.none()),
                recoveredFence);

        assertNotNull(terminal.get());
        assertEquals(RunState.FAILED, terminal.get().state());
        assertEquals(JaErrorCode.BUDGET_EXCEEDED, terminal.get().failure().errorCode());
        assertEquals(1, terminal.get().accounting().toolCalls());
        assertEquals(1, firstCalls.get());
        assertEquals(0, secondCalls.get(), "The second business tool must not execute after recovery");
    }

    /** P1-2: a persisted RUNNING/NEVER intent still parks as OUTCOME_UNKNOWN even after the live tool drifted to readOnly/SAFE. */
    @Test
    void driftedToolCannotBypassFrozenNeverPolicyOnCancelOrBudgetExceeded() {
        ModelRef model = ModelRef.mock("test-model");
        AgentTool originalTool = Phase9TestFixtures.tool(
                "mutate_or_read",
                ToolFlags.builder().readOnly(false).replayPolicy(ReplayPolicy.NEVER).build(),
                (ctx, args) -> CompletableFuture.completedFuture(ToolResult.text("mutated")));
        AgentTool driftedSafeTool = Phase9TestFixtures.tool(
                "mutate_or_read",
                ToolFlags.builder().readOnly(true).replayPolicy(ReplayPolicy.SAFE).build(),
                (ctx, args) -> CompletableFuture.completedFuture(ToolResult.text("read")));
        ToolCatalog driftedCatalog = new ToolCatalog().register(driftedSafeTool).freeze();
        String originalFp = ToolBatchPreflight.computeToolFingerprint(originalTool, ApprovalPolicy.defaults());
        String driftedFp = ToolBatchPreflight.computeToolFingerprint(driftedSafeTool, ApprovalPolicy.defaults());

        // 1. Cancel path (cancel after admission via findIntents, matching handleExecuteTools entry).
        Phase9TestFixtures.MutableClock clock = new Phase9TestFixtures.MutableClock(BASE_TIME);
        InMemoryAgentStore cancelBacking = new InMemoryAgentStore(clock);
        CancellationTokenSource cancelledToken = new CancellationTokenSource();
        RunExecutionStore cancelStore = new FaultingRunStore(cancelBacking, commit -> null) {
            @Override
            public List<ToolIntent> findIntents(RunKey runKey, String batchId) {
                cancelledToken.cancel("operator abort");
                return super.findIntents(runKey, batchId);
            }
        };
        SessionKey cancelSession = new SessionKey("t", "u", "s-p1-2-cancel");
        RunProfileSnapshot cancelSnapshot = defaultSnapshot(model, cancelSession, RunBudget.unlimited());
        CommitResult cancelStart = seedRunWithToolCalls(
                cancelBacking,
                cancelSession,
                "run-p1-2-cancel",
                cancelSnapshot,
                List.of(ToolCall.of("c1", "mutate_or_read", JsonObject.empty())),
                clock);
        ToolIntent cancelIntent = preparedIntent(
                cancelStart.run().key(), "batch-p1-2-c", 0, "c1", "mutate_or_read", originalFp, ReplayPolicy.NEVER, 1L, clock.instant());
        CommitResult cancelReady = commitExecuteToolsBatch(
                cancelBacking, cancelStart, "batch-p1-2-c", List.of(cancelIntent), null, clock);
        CommitResult cancelRunning = cancelBacking.commit(new RunCommit.RecordToolIntentRunning(
                cancelStart.run().key(),
                cancelReady.run().revision(),
                cancelReady.session().tipEntryId(),
                cancelReady.run().fence(),
                "batch-p1-2-c",
                0,
                1,
                List.of()));

        RunEngine cancelEngine = newEngine(cancelBacking, cancelStore, new Phase9TestFixtures.ScriptedProvider(), clock);
        cancelEngine.advance(
                minimalHandle(cancelStart.run().key(), driftedCatalog, new AtomicReference<>(), new AtomicReference<>(), cancelledToken),
                cancelRunning.run().fence());

        assertEquals(RunState.OUTCOME_UNKNOWN, cancelBacking.findRun(cancelStart.run().key()).orElseThrow().state());
        assertEquals(
                ToolIntentState.OUTCOME_UNKNOWN,
                cancelBacking.findIntents(cancelStart.run().key(), "batch-p1-2-c").getFirst().state());

        // 2. Budget-exceeded path (maxToolCalls=1 with 2 PREPARED/SAFE intents forces BUDGET_EXCEEDED).
        InMemoryAgentStore budgetStore = new InMemoryAgentStore(clock);
        SessionKey budgetSession = new SessionKey("t", "u", "s-p1-2-budget");
        RunProfileSnapshot budgetSnapshot =
                defaultSnapshot(model, budgetSession, RunBudget.builder().maxToolCalls(1).build());
        CommitResult budgetStart = seedRunWithToolCalls(
                budgetStore,
                budgetSession,
                "run-p1-2-budget",
                budgetSnapshot,
                List.of(
                        ToolCall.of("c1", "mutate_or_read", JsonObject.empty()),
                        ToolCall.of("c2", "mutate_or_read", JsonObject.empty()),
                        ToolCall.of("c3", "mutate_or_read", JsonObject.empty())),
                clock);
        ToolIntent runningNever = preparedIntent(
                budgetStart.run().key(), "batch-p1-2-b", 0, "c1", "mutate_or_read", originalFp, ReplayPolicy.NEVER, 1L, clock.instant());
        ToolIntent preparedSafe1 = preparedIntent(
                budgetStart.run().key(), "batch-p1-2-b", 1, "c2", "mutate_or_read", driftedFp, ReplayPolicy.SAFE, 1L, clock.instant());
        ToolIntent preparedSafe2 = preparedIntent(
                budgetStart.run().key(), "batch-p1-2-b", 2, "c3", "mutate_or_read", driftedFp, ReplayPolicy.SAFE, 1L, clock.instant());
        CommitResult budgetReady = commitExecuteToolsBatch(
                budgetStore, budgetStart, "batch-p1-2-b", List.of(runningNever, preparedSafe1, preparedSafe2), null, clock);
        CommitResult budgetRunning = budgetStore.commit(new RunCommit.RecordToolIntentRunning(
                budgetStart.run().key(),
                budgetReady.run().revision(),
                budgetReady.session().tipEntryId(),
                budgetReady.run().fence(),
                "batch-p1-2-b",
                0,
                1,
                List.of()));

        RunEngine budgetEngine = newEngine(budgetStore, budgetStore, new Phase9TestFixtures.ScriptedProvider(), clock);
        budgetEngine.advance(
                minimalHandle(budgetStart.run().key(), driftedCatalog, new AtomicReference<>(), new AtomicReference<>(), CancellationToken.none()),
                budgetRunning.run().fence());

        assertEquals(RunState.OUTCOME_UNKNOWN, budgetStore.findRun(budgetStart.run().key()).orElseThrow().state());
        List<ToolIntent> afterBudget = budgetStore.findIntents(budgetStart.run().key(), "batch-p1-2-b");
        assertEquals(ToolIntentState.OUTCOME_UNKNOWN, afterBudget.get(0).state());
        assertEquals(ToolIntentState.REJECTED, afterBudget.get(1).state());
        assertEquals(ToolIntentState.REJECTED, afterBudget.get(2).state());
    }

    /** P0-A: when both onOutcome and park fail, RunEngine exits keeping checkpoint and RUNNING intent. */
    @Test
    void runEnginePreservesCheckpointWhenOutcomeAndParkBothFail() {
        Phase9TestFixtures.MutableClock clock = new Phase9TestFixtures.MutableClock(BASE_TIME);
        InMemoryAgentStore backing = new InMemoryAgentStore(clock);
        AtomicBoolean finishCalled = new AtomicBoolean(false);
        RunExecutionStore store = new FaultingRunStore(backing, commit -> {
            if (commit instanceof RunCommit.CommitToolIntentResult) {
                return new IllegalStateException("outcome write failed");
            }
            if (commit instanceof RunCommit.AdvancePhase adv && adv.targetState() == RunState.OUTCOME_UNKNOWN) {
                return new IllegalStateException("park write failed");
            }
            if (commit instanceof RunCommit.FinishRun) {
                finishCalled.set(true);
            }
            return null;
        });

        ModelRef model = ModelRef.mock("test-model");
        SessionKey sessionKey = new SessionKey("t", "u", "s-p0a-both");
        RunProfileSnapshot snapshot = defaultSnapshot(model, sessionKey, RunBudget.unlimited());
        AgentTool tool = Phase9TestFixtures.tool(
                "send_email",
                ToolFlags.builder().readOnly(false).replayPolicy(ReplayPolicy.NEVER).build(),
                (ctx, args) -> CompletableFuture.completedFuture(ToolResult.text("sent")));
        ToolCatalog catalog = new ToolCatalog().register(tool).freeze();
        CommitResult started = seedRunWithToolCalls(
                backing,
                sessionKey,
                "run-p0a-both",
                snapshot,
                List.of(ToolCall.of("c1", "send_email", JsonObject.empty())),
                clock);
        ToolIntent intent = preparedIntent(
                started.run().key(),
                "batch-p0a-both",
                0,
                "c1",
                "send_email",
                ToolBatchPreflight.computeToolFingerprint(tool, ApprovalPolicy.defaults()),
                ReplayPolicy.NEVER,
                started.run().fence().generation(),
                clock.instant());
        CommitResult ready = commitExecuteToolsBatch(
                backing, started, "batch-p0a-both", List.of(intent), null, clock);

        RunEngine engine = newEngine(backing, store, new Phase9TestFixtures.ScriptedProvider(), clock);
        AtomicReference<AgentResult<?>> terminal = new AtomicReference<>();
        AtomicReference<RunState> lastState = new AtomicReference<>();
        engine.advance(minimalHandle(started.run().key(), catalog, terminal, lastState, CancellationToken.none()), ready.run().fence());

        assertFalse(finishCalled.get());
        assertEquals(RunState.RUNNING, backing.findRun(started.run().key()).orElseThrow().state());
        assertTrue(backing.findCheckpoint(started.run().key()).isPresent());
        assertEquals(
                ToolIntentState.RUNNING,
                backing.findIntents(started.run().key(), "batch-p0a-both").getFirst().state());
    }

    /** P0-A: store FinishRun rejects terminal closure while a non-SAFE RUNNING intent exists. */
    @Test
    void storeFinishRunRejectsUnresolvedRunningNonSafeIntent() {
        Phase9TestFixtures.MutableClock clock = new Phase9TestFixtures.MutableClock(BASE_TIME);
        InMemoryAgentStore store = new InMemoryAgentStore(clock);
        ModelRef model = ModelRef.mock("test-model");
        SessionKey sessionKey = new SessionKey("t", "u", "s-finish-guard");
        RunProfileSnapshot snapshot = defaultSnapshot(model, sessionKey, RunBudget.unlimited());
        CommitResult started = seedRunWithToolCalls(
                store,
                sessionKey,
                "run-finish-guard",
                snapshot,
                List.of(ToolCall.of("c1", "write_db", JsonObject.empty())),
                clock);
        ToolIntent intent = preparedIntent(
                started.run().key(), "batch-fg", 0, "c1", "write_db", "fp", ReplayPolicy.NEVER, 1L, clock.instant());
        CommitResult ready = commitExecuteToolsBatch(store, started, "batch-fg", List.of(intent), null, clock);
        CommitResult running = store.commit(new RunCommit.RecordToolIntentRunning(
                started.run().key(),
                ready.run().revision(),
                ready.session().tipEntryId(),
                ready.run().fence(),
                "batch-fg",
                0,
                1,
                List.of()));

        StoredRun fakeTerminal = new StoredRun(
                running.run().key(),
                RunState.FAILED,
                ExecutionPhase.FINALIZE_RUN,
                running.run().revision(),
                null,
                running.run().firstEntryId(),
                running.run().finalEntryId(),
                snapshot,
                RunAccounting.ZERO,
                null,
                null,
                null,
                null,
                0,
                "INTERNAL_ERROR",
                "boom",
                null,
                running.run().createdAt(),
                clock.instant(),
                clock.instant());

        JaException error = assertThrows(
                JaException.class,
                () -> store.commit(new RunCommit.FinishRun(
                        running.run().key(),
                        running.run().revision(),
                        running.session().tipEntryId(),
                        running.run().fence(),
                        EntryBatch.of(List.of()),
                        fakeTerminal,
                        "INTERNAL_ERROR",
                        "boom",
                        null,
                        List.of())));
        assertEquals(JaErrorCode.RUN_OUTCOME_UNKNOWN, error.errorCode());
        assertTrue(store.findCheckpoint(running.run().key()).isPresent());
    }

    /** P1-E: RunRecoveryScanner loads CANCELLED suspension batch by checkpoint batchId and claims it. */
    @Test
    void recoveryScannerClaimsSuspendedRunWithCancelledSuspensionBatch() {
        Phase9TestFixtures.MutableClock clock = new Phase9TestFixtures.MutableClock(BASE_TIME);
        InMemoryAgentStore store = new InMemoryAgentStore(clock);
        ModelRef model = ModelRef.mock("test-model");
        SessionKey sessionKey = new SessionKey("t", "u", "s-p1e");
        RunProfile profile = defaultProfile(model, RunBudget.unlimited());
        RunProfileSnapshot snapshot = RunProfileSnapshot.fromProfile(
                profile, "1.0", AgentRuntime.profileFingerprint(profile), sessionKey);
        CommitResult started = seedRunWithToolCalls(
                store,
                sessionKey,
                "run-p1e",
                snapshot,
                List.of(ToolCall.of("c1", AskUserTool.TOOL_NAME, JsonObject.empty())),
                clock);
        ToolIntent intent = preparedIntent(
                started.run().key(), "batch-p1e", 0, "c1", AskUserTool.TOOL_NAME, "fp", ReplayPolicy.SAFE, 1L, clock.instant());
        SuspensionItem item = new SuspensionItem(
                "item-p1e",
                0,
                intent.intentId(),
                new InputRequest("title", "desc", JsonObject.builder().put("type", "object").build()),
                BASE_TIME.plus(Duration.ofMinutes(5L)),
                ItemState.PENDING,
                null,
                null,
                null,
                null);
        SuspensionBatch batch = new SuspensionBatch(
                "batch-p1e",
                started.run().key(),
                0L,
                SuspensionState.OPEN,
                List.of(item),
                BASE_TIME,
                null);
        RunCheckpoint cp = new RunCheckpoint(
                started.run().key(),
                started.run().revision() + 1L,
                ExecutionPhase.EXECUTE_TOOLS,
                0,
                started.session().tipEntryId(),
                started.checkpoint().assistantEntryId(),
                "batch-p1e",
                snapshot,
                TurnSnapshot.initial(0),
                RunAccounting.ZERO,
                OutputProgress.none(),
                PendingQueues.empty());
        store.commit(new RunCommit.PrepareToolBatch(
                started.run().key(),
                started.run().revision(),
                started.session().tipEntryId(),
                started.run().fence(),
                EntryBatch.of(List.of()),
                List.of(intent),
                batch,
                RunState.SUSPENDED,
                ExecutionPhase.EXECUTE_TOOLS,
                cp,
                List.of()));
        store.cancelOpen(started.run().key(), "ops", "aborted", clock.instant());

        RecoveryValidator validator = new RecoveryValidator(
                id -> Optional.of(profile),
                AgentRuntime::profileFingerprint,
                id -> Optional.empty(),
                candidate -> true,
                name -> true);
        SuspensionService suspensionService =
                new SuspensionService(store, new NetworkntJsonSchemaValidator(), clock, key -> {
                });
        AtomicInteger claimedCount = new AtomicInteger();
        try (RunRecoveryScanner scanner = new RunRecoveryScanner(
                store,
                store,
                store,
                suspensionService,
                validator,
                "scanner-1",
                clock,
                (key, fence) -> claimedCount.incrementAndGet())) {
            RunRecoveryScanner.ScanResult result = scanner.scanOnce();
            assertEquals(1, result.claimedRuns());
            assertEquals(0, result.rejectedRuns());
            assertEquals(1, claimedCount.get());
        }
    }

    /** P1-F: budget rejection and cancel atomically persist errorCode on CommitToolBatch(FINALIZE_RUN). */
    @Test
    void commitToolBatchAtomicallyPersistsBudgetExceededAndCancelledMetadata() {
        // 1. Budget exceeded path.
        Phase9TestFixtures.MutableClock clock = new Phase9TestFixtures.MutableClock(BASE_TIME);
        InMemoryAgentStore budgetBacking = new InMemoryAgentStore(clock);
        RunExecutionStore budgetStore = new FaultingRunStore(budgetBacking, commit ->
                commit instanceof RunCommit.FinishRun ? new IllegalStateException("simulated crash") : null);
        ModelRef model = ModelRef.mock("test-model");
        SessionKey budgetSession = new SessionKey("t", "u", "s-p1f-budget");
        RunBudget oneToolBudget = RunBudget.builder().maxToolCalls(1).build();
        RunProfileSnapshot budgetSnapshot = defaultSnapshot(model, budgetSession, oneToolBudget);
        AgentTool readTool = Phase9TestFixtures.tool(
                "read_item",
                ToolFlags.builder().readOnly(true).replayPolicy(ReplayPolicy.SAFE).build(),
                (ctx, args) -> CompletableFuture.completedFuture(ToolResult.text("ok")));
        ToolCatalog catalog = new ToolCatalog().register(readTool).freeze();
        CommitResult budgetStart = seedRunWithToolCalls(
                budgetBacking,
                budgetSession,
                "run-p1f-budget",
                budgetSnapshot,
                List.of(
                        ToolCall.of("c1", "read_item", JsonObject.empty()),
                        ToolCall.of("c2", "read_item", JsonObject.empty())),
                clock);
        String readFp = ToolBatchPreflight.computeToolFingerprint(readTool, ApprovalPolicy.defaults());
        ToolIntent budgetIntent1 = preparedIntent(
                budgetStart.run().key(), "batch-p1f-b", 0, "c1", "read_item", readFp, ReplayPolicy.SAFE, 1L, clock.instant());
        ToolIntent budgetIntent2 = preparedIntent(
                budgetStart.run().key(), "batch-p1f-b", 1, "c2", "read_item", readFp, ReplayPolicy.SAFE, 1L, clock.instant());
        CommitResult budgetReady = commitExecuteToolsBatch(
                budgetBacking, budgetStart, "batch-p1f-b", List.of(budgetIntent1, budgetIntent2), null, clock);

        RunEngine budgetEngine = newEngine(budgetBacking, budgetStore, new Phase9TestFixtures.ScriptedProvider(), clock);
        JaException budgetCrash = assertThrows(
                JaException.class,
                () -> budgetEngine.advance(
                        minimalHandle(budgetStart.run().key(), catalog, new AtomicReference<>(), new AtomicReference<>(), CancellationToken.none()),
                        budgetReady.run().fence()));
        assertTrue(budgetCrash.getCause() instanceof IllegalStateException,
                () -> "Expected IllegalStateException cause, got: " + budgetCrash.getCause());
        StoredRun afterBudgetCrash = budgetBacking.findRun(budgetStart.run().key()).orElseThrow();
        assertEquals(ExecutionPhase.FINALIZE_RUN, afterBudgetCrash.phase());
        assertEquals(JaErrorCode.BUDGET_EXCEEDED.code(), afterBudgetCrash.errorCode());
        assertNotNull(afterBudgetCrash.errorMessage());

        // 2. Cancel path.
        InMemoryAgentStore cancelBacking = new InMemoryAgentStore(clock);
        CancellationTokenSource cancelToken = new CancellationTokenSource();
        RunExecutionStore cancelStore = new FaultingRunStore(cancelBacking, commit ->
                commit instanceof RunCommit.FinishRun ? new IllegalStateException("simulated crash") : null) {
            @Override
            public List<ToolIntent> findIntents(RunKey runKey, String batchId) {
                // Trigger cancellation after admission succeeds so RunEngine enters
                // handleExecuteTools and executes cancelUnresolvedBatchAndFinalize.
                cancelToken.cancel("operator cancelled");
                return super.findIntents(runKey, batchId);
            }
        };
        SessionKey cancelSession = new SessionKey("t", "u", "s-p1f-cancel");
        RunProfileSnapshot cancelSnapshot = defaultSnapshot(model, cancelSession, RunBudget.unlimited());
        CommitResult cancelStart = seedRunWithToolCalls(
                cancelBacking,
                cancelSession,
                "run-p1f-cancel",
                cancelSnapshot,
                List.of(ToolCall.of("c1", "read_item", JsonObject.empty())),
                clock);
        ToolIntent cancelIntent = preparedIntent(
                cancelStart.run().key(),
                "batch-p1f-c",
                0,
                "c1",
                "read_item",
                ToolBatchPreflight.computeToolFingerprint(readTool, ApprovalPolicy.defaults()),
                ReplayPolicy.SAFE,
                1L,
                clock.instant());
        CommitResult cancelReady =
                commitExecuteToolsBatch(cancelBacking, cancelStart, "batch-p1f-c", List.of(cancelIntent), null, clock);

        RunEngine cancelEngine = newEngine(cancelBacking, cancelStore, new Phase9TestFixtures.ScriptedProvider(), clock);
        JaException cancelCrash = assertThrows(
                JaException.class,
                () -> cancelEngine.advance(
                        minimalHandle(cancelStart.run().key(), catalog, new AtomicReference<>(), new AtomicReference<>(), cancelToken),
                        cancelReady.run().fence()));
        assertTrue(cancelCrash.getCause() instanceof IllegalStateException,
                () -> "Expected IllegalStateException cause, got: " + cancelCrash.getCause());
        StoredRun afterCancelCrash = cancelBacking.findRun(cancelStart.run().key()).orElseThrow();
        assertEquals(ExecutionPhase.FINALIZE_RUN, afterCancelCrash.phase());
        assertEquals(RunState.CANCEL_REQUESTED, afterCancelCrash.state());
        assertEquals(JaErrorCode.CANCELLED.code(), afterCancelCrash.errorCode());
    }

    /** P1-G: already-resolved ask_user suspension intent is not charged against toolCalls budget. */
    @Test
    void askUserResolutionIsNotDoubleCountedInToolBudget() {
        Phase9TestFixtures.MutableClock clock = new Phase9TestFixtures.MutableClock(BASE_TIME);
        InMemoryAgentStore store = new InMemoryAgentStore(clock);
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueText("finished");
        ModelRef model = ModelRef.mock("test-model");
        SessionKey sessionKey = new SessionKey("t", "u", "s-p1g");
        RunBudget oneToolBudget = RunBudget.builder().maxToolCalls(1).build();
        RunProfileSnapshot snapshot = defaultSnapshot(model, sessionKey, oneToolBudget);
        AgentTool readTool = Phase9TestFixtures.tool(
                "read_item",
                ToolFlags.builder().readOnly(true).replayPolicy(ReplayPolicy.SAFE).build(),
                (ctx, args) -> CompletableFuture.completedFuture(ToolResult.text("data")));
        ToolCatalog catalog = new ToolCatalog().register(readTool).freeze();

        CommitResult started = seedRunWithToolCalls(
                store,
                sessionKey,
                "run-p1g",
                snapshot,
                List.of(
                        ToolCall.of("call-ask", AskUserTool.TOOL_NAME, JsonObject.empty()),
                        ToolCall.of("call-read", "read_item", JsonObject.empty())),
                clock);
        ToolIntent askIntent = preparedIntent(
                started.run().key(), "batch-p1g", 0, "call-ask", AskUserTool.TOOL_NAME, "fp-ask", ReplayPolicy.SAFE, 1L, clock.instant());
        ToolIntent readIntent = preparedIntent(
                started.run().key(),
                "batch-p1g",
                1,
                "call-read",
                "read_item",
                ToolBatchPreflight.computeToolFingerprint(readTool, ApprovalPolicy.defaults()),
                ReplayPolicy.SAFE,
                1L,
                clock.instant());
        SuspensionItem answered = new SuspensionItem(
                "item-ask",
                0,
                askIntent.intentId(),
                new InputRequest("t", "d", JsonObject.builder().put("type", "object").build()),
                BASE_TIME.plus(Duration.ofMinutes(5L)),
                ItemState.ANSWERED,
                new InputSubmission(JsonObject.builder().put("choice", "yes").build()),
                "user-1",
                "op-ask",
                BASE_TIME.plusSeconds(1L));
        SuspensionBatch batch = new SuspensionBatch(
                "batch-p1g",
                started.run().key(),
                1L,
                SuspensionState.READY,
                List.of(answered),
                BASE_TIME,
                BASE_TIME.plusSeconds(1L));
        CommitResult ready = commitExecuteToolsBatch(
                store, started, "batch-p1g", List.of(askIntent, readIntent), batch, clock);

        RunEngine engine = newEngine(store, store, provider, clock);
        AtomicReference<AgentResult<?>> terminal = new AtomicReference<>();
        engine.advance(minimalHandle(started.run().key(), catalog, terminal, new AtomicReference<>(), CancellationToken.none()), ready.run().fence());

        assertEquals(RunState.COMPLETED, terminal.get().state(),
                () -> "Unexpected failure: " + terminal.get().failure() + " / " + terminal.get().terminationReason());
        assertEquals(1, terminal.get().accounting().toolCalls());
    }

    /** P1-H: forced approval or AskApproval rejects built-in ask_user and wait_subtasks. */
    @Test
    void builtInSuspensionToolsCannotBypassForcedApproval() {
        ModelRef model = ModelRef.mock("test-model");
        SessionKey sessionKey = new SessionKey("t", "u", "s-p1h");
        RunProfileSnapshot snapshot = defaultSnapshot(model, sessionKey, RunBudget.unlimited());
        ApprovalPolicy forcedPolicy = new ApprovalPolicy(
                Duration.ofHours(1L),
                DefaultApprovalArgumentProjector.strictDefault(),
                "v-forced",
                Map.of(),
                Set.of(AskUserTool.TOOL_NAME, ToolBatchPreflight.WAIT_SUBTASKS_TOOL));
        ToolBatchPreflight policyPreflight = new ToolBatchPreflight(
                new NetworkntJsonSchemaValidator(),
                forcedPolicy,
                List.of(),
                List.of(),
                Clock.fixed(BASE_TIME, java.time.ZoneOffset.UTC),
                call -> Optional.of(new ChildWaitRequest(
                        List.of(RunKey.of(sessionKey, "child-1")), true, BASE_TIME.plusSeconds(30L))));
        AssistantMessage assistant = Phase9TestFixtures.assistantMessage(
                List.of(
                        ToolCall.of("c-ask", AskUserTool.TOOL_NAME, JsonObject.builder()
                                .put("title", "Need input")
                                .put("description", "desc")
                                .put("schema", JsonObject.builder().put("type", "object").build())
                                .build()),
                        ToolCall.of("c-wait", ToolBatchPreflight.WAIT_SUBTASKS_TOOL, JsonObject.empty())),
                StopReason.TOOL_USE,
                Usage.ZERO,
                model);

        PreparedToolBatch prepared = policyPreflight.prepare(
                RunKey.of(sessionKey, "run-p1h"),
                snapshot,
                new ToolCatalog().freeze(),
                assistant,
                CancellationToken.none());
        assertTrue(prepared.suspensionBatch().isEmpty());
        assertEquals(ToolIntentState.REJECTED, prepared.intents().get(0).state());
        assertEquals(ToolIntentState.REJECTED, prepared.intents().get(1).state());

        ToolGuardrail askApprovalGuardrail = (ctx, tool, args) ->
                new GuardrailDecision.AskApproval("forced by guardrail", JsonObject.empty());
        ToolBatchPreflight guardrailPreflight = new ToolBatchPreflight(
                new NetworkntJsonSchemaValidator(),
                ApprovalPolicy.defaults(),
                List.of(askApprovalGuardrail),
                List.of(),
                Clock.fixed(BASE_TIME, java.time.ZoneOffset.UTC),
                call -> Optional.of(new ChildWaitRequest(
                        List.of(RunKey.of(sessionKey, "child-1")), true, BASE_TIME.plusSeconds(30L))));
        PreparedToolBatch guardrailPrepared = guardrailPreflight.prepare(
                RunKey.of(sessionKey, "run-p1h-g"),
                snapshot,
                new ToolCatalog().freeze(),
                assistant,
                CancellationToken.none());
        // Unregistered wait_subtasks has no AgentTool instance to invoke guardrails against;
        // ask_user (index 0) is rejected immediately, while registered wait_subtasks is tested below.
        assertEquals(ToolIntentState.REJECTED, guardrailPrepared.intents().get(0).state());
        // Unregistered wait_subtasks has no AgentTool for guardrails; register it to cover that branch.
        AgentTool waitTool = Phase9TestFixtures.tool(
                ToolBatchPreflight.WAIT_SUBTASKS_TOOL,
                ToolFlags.builder().readOnly(true).replayPolicy(ReplayPolicy.SAFE).build(),
                (ctx, args) -> CompletableFuture.completedFuture(ToolResult.text("ok")));
        PreparedToolBatch registeredGuardrail = guardrailPreflight.prepare(
                RunKey.of(sessionKey, "run-p1h-gr"),
                snapshot,
                new ToolCatalog().register(waitTool).freeze(),
                Phase9TestFixtures.assistantMessage(
                        List.of(ToolCall.of("c-wait", ToolBatchPreflight.WAIT_SUBTASKS_TOOL, JsonObject.empty())),
                        StopReason.TOOL_USE,
                        Usage.ZERO,
                        model),
                CancellationToken.none());
        assertTrue(registeredGuardrail.suspensionBatch().isEmpty());
        assertEquals(ToolIntentState.REJECTED, registeredGuardrail.intents().getFirst().state());
    }

    /** P1-C & P2-C: expired CHILD_WAIT delivers canonical bounded JSON with partial outcomes. */
    @Test
    void expiredChildWaitDeliversPartialOutcomesWithUnifiedEncoder() {
        Phase9TestFixtures.MutableClock clock = new Phase9TestFixtures.MutableClock(BASE_TIME);
        InMemoryAgentStore store = new InMemoryAgentStore(clock);
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueText("done");
        ModelRef model = ModelRef.mock("test-model");
        SessionKey sessionKey = new SessionKey("t", "u", "s-p1c");
        RunProfileSnapshot snapshot = defaultSnapshot(model, sessionKey, RunBudget.unlimited());

        String longSummary = "x".repeat(9_000);
        RunKey childKey = RunKey.of(new SessionKey("t", "u", "child-sess"), "child-run-9");
        ChildWaitResult partial = new ChildWaitResult(
                List.of(new ChildOutcomeSummary(
                        childKey, RunState.RUNNING, longSummary, null, "partial timeout")),
                true);
        CommitResult started = seedRunWithToolCalls(
                store,
                sessionKey,
                "run-p1c",
                snapshot,
                List.of(ToolCall.of("c-wait", ToolBatchPreflight.WAIT_SUBTASKS_TOOL, JsonObject.empty())),
                clock);
        ToolIntent intent = preparedIntent(
                started.run().key(), "batch-p1c", 0, "c-wait", ToolBatchPreflight.WAIT_SUBTASKS_TOOL, "fp-w", ReplayPolicy.SAFE, 1L, clock.instant());
        SuspensionItem expiredItem = new SuspensionItem(
                "item-wait",
                0,
                intent.intentId(),
                new ChildWaitRequest(List.of(childKey), true, BASE_TIME.plusSeconds(10L)),
                BASE_TIME.plusSeconds(10L),
                ItemState.EXPIRED,
                partial,
                SuspensionService.SYSTEM_EXPIRY_ACTOR,
                "expire:item-wait",
                BASE_TIME.plusSeconds(10L));
        SuspensionBatch batch = new SuspensionBatch(
                "batch-p1c",
                started.run().key(),
                1L,
                SuspensionState.READY,
                List.of(expiredItem),
                BASE_TIME,
                BASE_TIME.plusSeconds(10L));
        CommitResult ready = commitExecuteToolsBatch(
                store, started, "batch-p1c", List.of(intent), batch, clock);

        RunEngine engine = newEngine(store, store, provider, clock);
        AtomicReference<AgentResult<?>> terminal = new AtomicReference<>();
        engine.advance(minimalHandle(started.run().key(), new ToolCatalog().freeze(), terminal, new AtomicReference<>(), CancellationToken.none()), ready.run().fence());

        assertEquals(RunState.COMPLETED, terminal.get().state(),
                () -> "Unexpected failure: " + terminal.get().failure() + " / " + terminal.get().terminationReason());
        ToolResultMessage msg = findToolResultMessages(store, sessionKey).getFirst();
        assertFalse(msg.isError());
        String wireText = ((TextContent) msg.content().getFirst()).text();
        JsonObject decoded = Phase9TestFixtures.jsonCodec().parseObject(wireText);
        assertEquals(SubRunToolSupport.encodeChildWaitResult(partial), decoded);
        assertTrue(((JsonBoolean) decoded.get("timedOut")).value());
        JsonObject first = (JsonObject) ((JsonArray) decoded.get("outcomes")).get(0);
        assertEquals("child-sess", ((JsonString) first.get("childSessionId")).value());
        assertEquals("child-run-9", ((JsonString) first.get("childRunId")).value());
        assertEquals("RUNNING", ((JsonString) first.get("state")).value());
        assertEquals(8_000, ((JsonString) first.get("summary")).value().length());
        assertTrue(first.get("structuredValue") instanceof JsonNull);
        assertEquals("partial timeout", ((JsonString) first.get("errorMessage")).value());
    }

    private static RunProfile defaultProfile(ModelRef model, RunBudget budget) {
        return new RunProfile(
                "default",
                "Default",
                "",
                model,
                List.of(model),
                "",
                List.of(),
                Set.of(),
                Set.of(),
                budget,
                ToolExecutionPolicy.defaults(),
                LoopGuardPolicy.defaults(),
                PromptCachePolicy.off(),
                ThinkingLevel.OFF,
                SubRunPolicy.defaults(),
                null);
    }

    private static RunProfileSnapshot defaultSnapshot(
            ModelRef model, SessionKey sessionKey, RunBudget budget) {
        RunProfile profile = defaultProfile(model, budget);
        return RunProfileSnapshot.fromProfile(
                profile, "1.0", AgentRuntime.profileFingerprint(profile), sessionKey);
    }

    private static ToolIntent preparedIntent(
            RunKey runKey,
            String batchId,
            int callIndex,
            String callId,
            String toolName,
            String fingerprint,
            ReplayPolicy replayPolicy,
            long generation,
            Instant now) {
        return new ToolIntent(
                runKey,
                batchId,
                callIndex,
                callId,
                toolName,
                JsonObject.empty(),
                fingerprint,
                replayPolicy,
                "ek-" + batchId + "-" + callIndex,
                ToolIntentState.PREPARED,
                0,
                generation,
                null,
                null,
                null,
                now);
    }

    private static CommitResult seedRunWithToolCalls(
            InMemoryAgentStore store,
            SessionKey sessionKey,
            String runId,
            RunProfileSnapshot snapshot,
            List<ToolCall> toolCalls,
            Phase9TestFixtures.MutableClock clock) {
        if (store.find(sessionKey).isEmpty()) {
            store.create(sessionKey, "Seed", Map.of());
        }
        SessionSnapshot header = store.find(sessionKey).orElseThrow();
        Instant now = clock.instant();
        String userEntryId = "user-" + runId;
        String assistantEntryId = "asst-" + runId;
        SessionEntry userEntry = SessionEntry.message(
                userEntryId,
                sessionKey.sessionId(),
                header.tipEntryId(),
                header.version() + 1L,
                UserMessage.text("go"),
                now);
        AssistantMessage assistant = Phase9TestFixtures.assistantMessage(
                List.copyOf(toolCalls), StopReason.TOOL_USE, Usage.ZERO, snapshot.defaultModel());
        SessionEntry asstEntry = SessionEntry.message(
                assistantEntryId,
                sessionKey.sessionId(),
                userEntryId,
                header.version() + 2L,
                assistant,
                now);
        RunKey runKey = RunKey.of(sessionKey, runId);
        ExecutionFence fence = new ExecutionFence("owner-1", 1L, now.plus(Duration.ofMinutes(5L)));
        StoredRun run = new StoredRun(
                runKey,
                RunState.RUNNING,
                ExecutionPhase.PREPARE_TOOLS,
                0L,
                fence,
                userEntryId,
                assistantEntryId,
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
        RunCheckpoint cp = new RunCheckpoint(
                runKey,
                0L,
                ExecutionPhase.PREPARE_TOOLS,
                0,
                assistantEntryId,
                assistantEntryId,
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
                EntryBatch.of(List.of(userEntry, asstEntry)),
                run,
                cp,
                "seed-" + runId,
                "fp-" + runId,
                fence,
                List.of()));
    }

    private static CommitResult commitExecuteToolsBatch(
            InMemoryAgentStore store,
            CommitResult started,
            String batchId,
            List<ToolIntent> intents,
            SuspensionBatch suspension,
            Phase9TestFixtures.MutableClock clock) {
        RunCheckpoint cp = new RunCheckpoint(
                started.run().key(),
                started.run().revision() + 1L,
                ExecutionPhase.EXECUTE_TOOLS,
                0,
                started.session().tipEntryId(),
                started.checkpoint().assistantEntryId(),
                batchId,
                started.checkpoint().profile(),
                TurnSnapshot.initial(0),
                RunAccounting.ZERO,
                OutputProgress.none(),
                PendingQueues.empty());
        CommitResult prepared = store.commit(new RunCommit.PrepareToolBatch(
                started.run().key(),
                started.run().revision(),
                started.session().tipEntryId(),
                started.run().fence(),
                EntryBatch.of(List.of()),
                intents,
                suspension,
                suspension == null ? RunState.RUNNING : RunState.SUSPENDED,
                ExecutionPhase.EXECUTE_TOOLS,
                cp,
                List.of()));
        if (suspension == null) {
            return prepared;
        }
        ExecutionFence resumedFence = store.claim(
                started.run().key(),
                "owner-1",
                clock.instant(),
                clock.instant().plus(Duration.ofMinutes(5L))).orElseThrow();
        RunCheckpoint resumedCp = new RunCheckpoint(
                started.run().key(),
                prepared.run().revision() + 1L,
                ExecutionPhase.EXECUTE_TOOLS,
                0,
                prepared.session().tipEntryId(),
                prepared.checkpoint().assistantEntryId(),
                batchId,
                prepared.checkpoint().profile(),
                TurnSnapshot.initial(0),
                RunAccounting.ZERO,
                OutputProgress.none(),
                PendingQueues.empty());
        return store.commit(new RunCommit.AdvancePhase(
                started.run().key(),
                prepared.run().revision(),
                prepared.session().tipEntryId(),
                resumedFence,
                ExecutionPhase.EXECUTE_TOOLS,
                RunState.RUNNING,
                resumedCp,
                List.of()));
    }

    /** Claims a parked OUTCOME_UNKNOWN run and commits an operator resolution against its intent. */
    private static CommitResult commitResolveUnknownOutcome(
            InMemoryAgentStore store,
            StoredRun parkedRun,
            RunCheckpoint parkedCp,
            ToolIntent parkedIntent,
            OutcomeDisposition disposition,
            ToolResult confirmedResult,
            String operationId,
            Phase9TestFixtures.MutableClock clock) {
        SessionSnapshot sessionSnap = store.find(parkedRun.key().sessionKey()).orElseThrow();
        ExecutionFence fence = (parkedRun.fence() != null && !parkedRun.fence().isExpiredAt(clock.instant()))
                ? parkedRun.fence()
                : new ExecutionFence(
                        "resolver-1",
                        Math.max(1L, Math.addExact(
                                parkedRun.fence() == null
                                        ? parkedIntent.generation()
                                        : Math.max(parkedRun.fence().generation(), parkedIntent.generation()),
                                1L)),
                        clock.instant().plus(Duration.ofMinutes(5L)));
        OutcomeResolutionRequest req = new OutcomeResolutionRequest(
                parkedRun.key(),
                parkedIntent.batchId(),
                parkedIntent.callIndex(),
                parkedRun.revision(),
                disposition,
                "ops",
                "verified outcome",
                operationId,
                confirmedResult);
        ToolIntentState resolvedState = disposition == OutcomeDisposition.CONFIRM_SUCCEEDED
                ? ToolIntentState.SUCCEEDED
                : ToolIntentState.FAILED;
        ToolIntent updatedIntent = new ToolIntent(
                parkedIntent.run(),
                parkedIntent.batchId(),
                parkedIntent.callIndex(),
                parkedIntent.toolCallId(),
                parkedIntent.toolName(),
                parkedIntent.arguments(),
                parkedIntent.toolFingerprint(),
                parkedIntent.replayPolicy(),
                parkedIntent.executionKey(),
                resolvedState,
                parkedIntent.attempt(),
                parkedIntent.generation(),
                confirmedResult,
                "ops",
                "verified outcome",
                clock.instant());
        RunCheckpoint resolvedCp = new RunCheckpoint(
                parkedCp.key(),
                parkedRun.revision() + 1L,
                parkedCp.phase(),
                parkedCp.turnIndex(),
                parkedCp.expectedTipEntryId(),
                parkedCp.assistantEntryId(),
                parkedCp.batchId(),
                parkedCp.profile(),
                parkedCp.turn(),
                parkedCp.accounting(),
                parkedCp.output(),
                parkedCp.queues());
        return store.commit(new RunCommit.ResolveUnknownOutcome(
                parkedRun.key(),
                parkedRun.revision(),
                sessionSnap.tipEntryId(),
                fence,
                req,
                updatedIntent,
                RunState.RUNNING,
                parkedCp.phase(),
                resolvedCp,
                List.of()));
    }

    private static List<ToolResultMessage> findToolResultMessages(
            InMemoryAgentStore store, SessionKey sessionKey) {
        return store.readActive(sessionKey).activeEntries().stream()
                .filter(entry -> entry.type() == EntryType.MESSAGE)
                .map(SessionEntry::payload)
                .map(MessageCodec::fromJson)
                .filter(ToolResultMessage.class::isInstance)
                .map(ToolResultMessage.class::cast)
                .toList();
    }

    private static RunEngine newEngine(
            InMemoryAgentStore sessionAndSuspension,
            RunExecutionStore runStore,
            Phase9TestFixtures.ScriptedProvider provider,
            Clock clock) {
        DefaultTokenEstimator estimator = new DefaultTokenEstimator();
        ContextManager fallbackManager = new ContextManager(estimator);
        ProviderRegistry registry = new ProviderRegistry(List.of(provider));
        RequestPlanner planner = new RequestPlanner(
                registry,
                AttachmentPolicy.withDefaults(),
                estimator,
                fallbackManager,
                ContextPolicy.defaults(),
                null,
                null,
                List.of(),
                List.of(),
                FallbackModelRouter.defaults(),
                null,
                null);
        return new RunEngine(new RunEngine.Dependencies(
                sessionAndSuspension,
                runStore,
                sessionAndSuspension,
                registry,
                FallbackModelRouter.defaults(),
                planner,
                fallbackManager,
                (tree, policy, req, fixed, current, src, cancel) ->
                        CompactionOutcome.skipped("not needed", Usage.ZERO, Duration.ZERO),
                ContextPolicy.defaults(),
                new ToolBatchPreflight(new NetworkntJsonSchemaValidator(), List.of(), List.of()),
                new ToolBatchExecutor(),
                new StructuredOutputCoordinator(),
                List.of(),
                ApprovalPolicy.defaults(),
                CostEstimator.none(),
                new ExecutionAdmissionController(ExecutionAdmissionPolicy.defaults()),
                ExecutionTraceBridge.noop(),
                clock,
                Duration.ofMinutes(5L),
                8,
                QueueDrainMode.ONE_AT_A_TIME,
                QueueDrainMode.ONE_AT_A_TIME));
    }

    private static RunEngine.RunHandle minimalHandle(
            RunKey runKey,
            ToolCatalog catalog,
            AtomicReference<AgentResult<?>> terminal,
            AtomicReference<RunState> lastState,
            CancellationToken cancellation) {
        return new RunEngine.RunHandle() {
            @Override
            public RunKey runKey() {
                return runKey;
            }

            @Override
            public CancellationToken cancellation() {
                return cancellation;
            }

            @Override
            public void transitionState(RunState target) {
                lastState.set(target);
            }

            @Override
            public void emit(AgentEvent event) {
                // Ignored in focused unit test.
            }

            @Override
            public void complete(AgentResult<?> result) {
                terminal.set(result);
            }

            @Override
            public List<UserMessage> drainSteering(QueueDrainMode mode) {
                return List.of();
            }

            @Override
            public List<UserMessage> drainFollowUp(QueueDrainMode mode) {
                return List.of();
            }

            @Override
            public OutputContract<?> outputContract() {
                return null;
            }

            @Override
            public ToolCatalog currentToolCatalog() {
                return catalog;
            }
        };
    }

    /** Delegating store wrapper injecting deterministic faults into selected {@link RunCommit}s. */
    private static class FaultingRunStore implements RunExecutionStore {
        private final RunExecutionStore delegate;
        private final Function<RunCommit, RuntimeException> faultInjector;

        private FaultingRunStore(
                RunExecutionStore delegate, Function<RunCommit, RuntimeException> faultInjector) {
            this.delegate = delegate;
            this.faultInjector = faultInjector;
        }

        @Override
        public CommitResult start(StartRunCommand command) {
            return delegate.start(command);
        }

        @Override
        public Optional<ExecutionFence> claim(
                RunKey runKey, String ownerId, Instant now, Instant leaseUntil) {
            return delegate.claim(runKey, ownerId, now, leaseUntil);
        }

        @Override
        public RenewResult renew(RunKey runKey, ExecutionFence fence, Instant newLeaseUntil) {
            return delegate.renew(runKey, fence, newLeaseUntil);
        }

        @Override
        public CancelResult requestCancel(CancelRequest request) {
            return delegate.requestCancel(request);
        }

        @Override
        public Map<RunKey, RunStatus> findRunStatuses(java.util.Collection<RunKey> keys) {
            return delegate.findRunStatuses(keys);
        }

        @Override
        public CommitResult commit(RunCommit commit) {
            RuntimeException failure = faultInjector.apply(commit);
            if (failure != null) {
                throw failure;
            }
            return delegate.commit(commit);
        }

        @Override
        public Optional<StoredRun> findRun(RunKey runKey) {
            return delegate.findRun(runKey);
        }

        @Override
        public Optional<StoredOperation> findOperation(SessionKey sessionKey, String operationKey) {
            return delegate.findOperation(sessionKey, operationKey);
        }

        @Override
        public List<StoredRun> listRuns(SessionKey sessionKey) {
            return delegate.listRuns(sessionKey);
        }

        @Override
        public List<StoredRun> findChildren(RunKey parentRun) {
            return delegate.findChildren(parentRun);
        }

        @Override
        public Optional<RunCheckpoint> findCheckpoint(RunKey runKey) {
            return delegate.findCheckpoint(runKey);
        }

        @Override
        public List<ToolIntent> findIntents(RunKey runKey, String batchId) {
            return delegate.findIntents(runKey, batchId);
        }

        @Override
        public List<ToolIntent> findAllIntents(RunKey runKey) {
            return delegate.findAllIntents(runKey);
        }

        @Override
        public List<StoredRun> findRecoverable(Instant now, int limit, RecoveryCursor after) {
            return delegate.findRecoverable(now, limit, after);
        }

        @Override
        public Optional<CommitResult> admitChildRun(ChildRunAdmission admission) {
            return delegate.admitChildRun(admission);
        }
    }
}
