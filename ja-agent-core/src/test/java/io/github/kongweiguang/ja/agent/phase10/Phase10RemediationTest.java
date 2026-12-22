/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.phase10;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.AgentSession;
import io.github.kongweiguang.ja.agent.context.CompactionOutcome;
import io.github.kongweiguang.ja.agent.context.ContextManager;
import io.github.kongweiguang.ja.agent.context.ContextPolicy;
import io.github.kongweiguang.ja.agent.context.DefaultTokenEstimator;
import io.github.kongweiguang.ja.agent.context.EstimateSource;
import io.github.kongweiguang.ja.agent.event.AgentEvent;
import io.github.kongweiguang.ja.agent.execution.ExecutionPhase;
import io.github.kongweiguang.ja.agent.execution.OutputProgress;
import io.github.kongweiguang.ja.agent.execution.PendingQueues;
import io.github.kongweiguang.ja.agent.execution.RecoveryValidationResult;
import io.github.kongweiguang.ja.agent.execution.RunCheckpoint;
import io.github.kongweiguang.ja.agent.execution.TurnSnapshot;
import io.github.kongweiguang.ja.agent.execution.intent.OutcomeDisposition;
import io.github.kongweiguang.ja.agent.execution.intent.OutcomeResolutionRequest;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntent;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntentState;
import io.github.kongweiguang.ja.agent.execution.internal.PreparedToolBatch;
import io.github.kongweiguang.ja.agent.execution.internal.RecoveryValidator;
import io.github.kongweiguang.ja.agent.execution.internal.RunEngine;
import io.github.kongweiguang.ja.agent.execution.internal.ToolBatchExecutor;
import io.github.kongweiguang.ja.agent.execution.internal.ToolBatchPreflight;
import io.github.kongweiguang.ja.agent.governance.CostEstimator;
import io.github.kongweiguang.ja.agent.governance.ExecutionAdmissionController;
import io.github.kongweiguang.ja.agent.governance.ExecutionAdmissionPolicy;
import io.github.kongweiguang.ja.agent.governance.RunAccounting;
import io.github.kongweiguang.ja.agent.internal.QueueDrainMode;
import io.github.kongweiguang.ja.agent.middleware.ContextContributor;
import io.github.kongweiguang.ja.agent.middleware.GuardrailDecision;
import io.github.kongweiguang.ja.agent.middleware.ToolGuardrail;
import io.github.kongweiguang.ja.agent.output.OutputContract;
import io.github.kongweiguang.ja.agent.output.OutputContracts;
import io.github.kongweiguang.ja.agent.output.StructuredOutputCoordinator;
import io.github.kongweiguang.ja.agent.output.ToolFallbackStrategy;
import io.github.kongweiguang.ja.agent.phase9.Phase9TestFixtures;
import io.github.kongweiguang.ja.agent.profile.RequestPlanner;
import io.github.kongweiguang.ja.agent.profile.RunProfile;
import io.github.kongweiguang.ja.agent.profile.RunProfileSnapshot;
import io.github.kongweiguang.ja.agent.run.AgentResult;
import io.github.kongweiguang.ja.agent.run.AgentRun;
import io.github.kongweiguang.ja.agent.run.ExecutionFence;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.run.TurnContext;
import io.github.kongweiguang.ja.agent.session.EntryBatch;
import io.github.kongweiguang.ja.agent.session.SessionEntry;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.store.JournalEvent;
import io.github.kongweiguang.ja.agent.store.StoredRun;
import io.github.kongweiguang.ja.agent.store.command.CommitResult;
import io.github.kongweiguang.ja.agent.store.command.RunCommit;
import io.github.kongweiguang.ja.agent.store.command.StartRunCommand;
import io.github.kongweiguang.ja.agent.store.local.InMemoryAgentStore;
import io.github.kongweiguang.ja.agent.suspension.ApprovalAnswer;
import io.github.kongweiguang.ja.agent.suspension.ApprovalPolicy;
import io.github.kongweiguang.ja.agent.suspension.ApprovalRequest;
import io.github.kongweiguang.ja.agent.suspension.DefaultApprovalArgumentProjector;
import io.github.kongweiguang.ja.agent.suspension.ItemState;
import io.github.kongweiguang.ja.agent.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.agent.suspension.SuspensionItem;
import io.github.kongweiguang.ja.agent.suspension.SuspensionState;
import io.github.kongweiguang.ja.agent.suspension.SuspensionSubmission;
import io.github.kongweiguang.ja.agent.tool.AgentTool;
import io.github.kongweiguang.ja.agent.tool.DefaultToolOutputProjector;
import io.github.kongweiguang.ja.agent.tool.ReplayPolicy;
import io.github.kongweiguang.ja.agent.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.tool.ToolCatalog;
import io.github.kongweiguang.ja.agent.tool.ToolExecutionMode;
import io.github.kongweiguang.ja.agent.tool.ToolExecutionPolicy;
import io.github.kongweiguang.ja.agent.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.tool.ToolResult;
import io.github.kongweiguang.ja.agent.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.agent.tool.internal.NetworkntJsonSchemaValidator;
import io.github.kongweiguang.ja.agent.trace.ExecutionTraceBridge;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.media.AttachmentPolicy;
import io.github.kongweiguang.ja.ai.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.StopReason;
import io.github.kongweiguang.ja.ai.model.TextContent;
import io.github.kongweiguang.ja.ai.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.model.ToolCall;
import io.github.kongweiguang.ja.ai.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.model.Usage;
import io.github.kongweiguang.ja.ai.model.UserMessage;
import io.github.kongweiguang.ja.ai.spi.FallbackModelRouter;
import io.github.kongweiguang.ja.ai.spi.ProviderRegistry;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Phase 10 adversarial audit regression tests verifying fail-closed approval enforcement, fence
 * loss cancellation, permit leak safety, read-only resolution replay, terminal recovery, turn
 * allowlist freezing, per-session context isolation, contributor timeouts, and identity validation.
 *
 * @author kongweiguang
 */
class Phase10RemediationTest {
    private static final Instant BASE_TIME = Instant.now();

    /** P0-01: AskInput combined with requiresApproval or AskApproval fails closed as REJECTED. */
    @Test
    void askInputCannotBypassPolicyOrGuardrailApproval() {
        ModelRefModelHolder holder = new ModelRefModelHolder();
        AgentTool policyApprovalTool = Phase9TestFixtures.tool(
                "delete_db",
                ToolFlags.builder().readOnly(false).requiresApproval(true).replayPolicy(ReplayPolicy.NEVER).build(),
                (ctx, args) -> CompletableFuture.completedFuture(ToolResult.text("deleted")));
        AgentTool normalTool = Phase9TestFixtures.tool(
                "transfer",
                ToolFlags.builder().readOnly(false).replayPolicy(ReplayPolicy.NEVER).build(),
                (ctx, args) -> CompletableFuture.completedFuture(ToolResult.text("sent")));
        ToolCatalog catalog = new ToolCatalog().register(policyApprovalTool).register(normalTool).freeze();
        ToolGuardrail askInputGuardrail = (ctx, tool, args) -> new GuardrailDecision.AskInput(
                "Confirm", "desc", Phase9TestFixtures.openObjectSchema());
        ToolGuardrail askApprovalGuardrail = (ctx, tool, args) ->
                tool.definition().name().equals("transfer")
                        ? new GuardrailDecision.AskApproval("needs ok", JsonObject.empty())
                        : new GuardrailDecision.Allow();
        ToolBatchPreflight preflight = new ToolBatchPreflight(
                new NetworkntJsonSchemaValidator(),
                ApprovalPolicy.defaults(),
                List.of(askInputGuardrail, askApprovalGuardrail),
                List.of(),
                Clock.fixed(BASE_TIME, ZoneOffset.UTC),
                call -> Optional.empty());
        AssistantMessage assistant = Phase9TestFixtures.assistantMessage(
                List.of(
                        ToolCall.of("c1", "delete_db", JsonObject.empty()),
                        ToolCall.of("c2", "transfer", JsonObject.empty())),
                StopReason.TOOL_USE,
                Usage.ZERO,
                holder.model);
        PreparedToolBatch prepared = preflight.prepare(
                RunKey.of(holder.sessionKey, "r1"),
                holder.snapshot,
                catalog,
                assistant,
                CancellationToken.none());
        assertEquals(ToolIntentState.REJECTED, prepared.intents().get(0).state());
        assertEquals(ToolIntentState.REJECTED, prepared.intents().get(1).state());
        assertFalse(prepared.requiresSuspension());
    }

    /** P0-01 defense-in-depth: RunEngine refuses to run an approval-required tool without ApprovalAnswer. */
    @Test
    void runEngineDefenseInDepthRejectsRequiredApprovalToolWithoutApprovalAnswer() {
        AtomicInteger executions = new AtomicInteger();
        AgentTool sensitive = Phase9TestFixtures.tool(
                "wipe_all",
                ToolFlags.builder().readOnly(false).requiresApproval(true).replayPolicy(ReplayPolicy.NEVER).build(),
                (ctx, args) -> {
                    executions.incrementAndGet();
                    return CompletableFuture.completedFuture(ToolResult.text("wiped"));
                });
        ToolCatalog catalog = new ToolCatalog().register(sensitive).freeze();
        InMemoryAgentStore store = new InMemoryAgentStore();
        Phase9TestFixtures.MutableClock clock = new Phase9TestFixtures.MutableClock(BASE_TIME);
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueText("done-safe");
        ModelRefModelHolder holder = new ModelRefModelHolder();
        CommitResult started = seedRunWithAssistantToolCall(
                store, holder.sessionKey, "run-did", holder.snapshot, "call-1", "wipe_all", clock);
        ToolIntent forgedPrepared = new ToolIntent(
                started.run().key(),
                "batch-did",
                0,
                "call-1",
                "wipe_all",
                JsonObject.empty(),
                ToolBatchPreflight.computeToolFingerprint(sensitive, ApprovalPolicy.defaults()),
                ReplayPolicy.NEVER,
                "ek-did",
                ToolIntentState.PREPARED,
                0,
                started.run().fence().generation(),
                null,
                null,
                null,
                clock.instant());
        RunCheckpoint cp = new RunCheckpoint(
                started.run().key(),
                started.run().revision() + 1L,
                ExecutionPhase.EXECUTE_TOOLS,
                0,
                started.session().tipEntryId(),
                started.checkpoint().assistantEntryId(),
                "batch-did",
                holder.snapshot,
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
                List.of(forgedPrepared),
                null,
                RunState.RUNNING,
                ExecutionPhase.EXECUTE_TOOLS,
                cp,
                List.of()));

        RunEngine engine = newEngine(store, provider, clock);
        AtomicReference<AgentResult<?>> terminal = new AtomicReference<>();
        engine.advance(minimalHandle(started.run().key(), catalog, terminal), started.run().fence());

        assertEquals(0, executions.get());
        ToolIntent settled = store.findIntents(started.run().key(), "batch-did").getFirst();
        assertEquals(ToolIntentState.REJECTED, settled.state());
        assertEquals(RunState.COMPLETED, terminal.get().state());
    }

    /** P1-02: Parallel fence loss unwinds immediately without waiting for the sleeping peer or starting the 3rd tool. */
    @Test
    void parallelFenceLossCancelsPeersWithoutWaitingSlowToolZero() {
        CountDownLatch firstSleeping = new CountDownLatch(1);
        AtomicInteger startedOrder = new AtomicInteger();
        AtomicInteger sleeperCallIndex = new AtomicInteger(-1);
        AtomicInteger thirdRuns = new AtomicInteger();
        AgentTool tool0 = slowParallelTool(0, sleeperCallIndex, firstSleeping, thirdRuns);
        AgentTool tool1 = slowParallelTool(1, sleeperCallIndex, firstSleeping, thirdRuns);
        AgentTool tool2 = slowParallelTool(2, sleeperCallIndex, firstSleeping, thirdRuns);
        ToolCatalog catalog = new ToolCatalog()
                .register(tool0)
                .register(tool1)
                .register(tool2)
                .freeze();
        RunKey runKey = RunKey.of(new SessionKey("t", "u", "par-fence"), "r1");
        ApprovalPolicy policy = ApprovalPolicy.defaults();
        ToolIntent i0 = preparedIntent(runKey, "b1", 0, "c0", tool0, policy);
        ToolIntent i1 = preparedIntent(runKey, "b1", 1, "c1", tool1, policy);
        ToolIntent i2 = preparedIntent(runKey, "b1", 2, "c2", tool2, policy);

        ToolBatchExecutor executor = new ToolBatchExecutor();
        ToolExecutionPolicy execPolicy = new ToolExecutionPolicy(
                Duration.ofSeconds(10L), ToolExecutionMode.PARALLEL, 2, 0);
        ToolBatchExecutor.IntentLifecycleListener listener = new ToolBatchExecutor.IntentLifecycleListener() {
            @Override
            public void onRunning(ToolIntent runningIntent, int attempt) {
                int order = startedOrder.incrementAndGet();
                if (order == 1) {
                    sleeperCallIndex.set(runningIntent.callIndex());
                    return;
                }
                if (order == 2) {
                    // Hold permit #2 until permit #1 is actively sleeping so the 3rd tool is
                    // mathematically guaranteed to remain blocked on concurrencyGate.acquire().
                    try {
                        assertTrue(
                                firstSleeping.await(2L, TimeUnit.SECONDS),
                                "first tool did not enter sleep");
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError("Interrupted waiting for first tool", interrupted);
                    }
                    throw new ToolBatchExecutor.IntentFenceLostException(
                            "fence lost on tool " + runningIntent.callIndex());
                }
                thirdRuns.incrementAndGet();
            }

            @Override
            public void onOutcome(ToolIntent updatedIntent) {
                // Ignored.
            }
        };

        long startNanos = System.nanoTime();
        assertThrows(
                ToolBatchExecutor.IntentFenceLostException.class,
                () -> executor.execute(
                        runKey,
                        List.of(i0, i1, i2),
                        catalog,
                        execPolicy,
                        CancellationToken.none(),
                        true,
                        event -> {
                        },
                        listener));
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        assertTrue(elapsedMillis < 3_000L, "Expected fast unwind on fence loss, took " + elapsedMillis + "ms");
        assertEquals(0, thirdRuns.get());
    }

    /** Creates an identical parallel tool whose body sleeps 5s unless cancelled, tracking leaked peers. */
    private static AgentTool slowParallelTool(
            int callIndex,
            AtomicInteger sleeperCallIndex,
            CountDownLatch firstSleeping,
            AtomicInteger thirdRuns) {
        return Phase9TestFixtures.tool(
                "parallel_" + callIndex,
                ToolFlags.builder().readOnly(true).concurrencySafe(true).replayPolicy(ReplayPolicy.SAFE).build(),
                (ctx, args) -> {
                    if (sleeperCallIndex.get() == callIndex) {
                        firstSleeping.countDown();
                    } else {
                        thirdRuns.incrementAndGet();
                    }
                    CompletableFuture<ToolResult> future = new CompletableFuture<>();
                    Thread sleeper = Thread.ofVirtual().start(() -> {
                        try {
                            Thread.sleep(5_000L);
                            future.complete(ToolResult.text("late-" + callIndex));
                        } catch (InterruptedException interrupted) {
                            future.cancel(true);
                        }
                    });
                    ctx.cancellation().onCancel(() -> {
                        sleeper.interrupt();
                        future.cancel(true);
                    });
                    return future;
                });
    }

    /** P1-02: Tool admission permits are strictly enforced and never leaked on timeout or cancellation. */
    @Test
    void admissionPermitIsNeverLeakedOnTimeout() {
        ExecutionAdmissionController controller = new ExecutionAdmissionController(
                new ExecutionAdmissionPolicy(4, 4, 1, 1, Duration.ofSeconds(2L)));
        ToolBatchExecutor executor = new ToolBatchExecutor(
                new DefaultToolOutputProjector(),
                ApprovalPolicy.defaults(),
                List.of(),
                ExecutionTraceBridge.noop(),
                controller::acquireTool,
                Clock.fixed(BASE_TIME, ZoneOffset.UTC));
        AgentTool slowRead = Phase9TestFixtures.tool(
                "slow_read",
                ToolFlags.builder().readOnly(true).concurrencySafe(false).replayPolicy(ReplayPolicy.SAFE).build(),
                (ctx, args) -> CompletableFuture.supplyAsync(() -> {
                    try {
                        Thread.sleep(300L);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                    return ToolResult.text("late");
                }));
        ToolCatalog catalog = new ToolCatalog().register(slowRead).freeze();
        RunKey runKey = RunKey.of(new SessionKey("t", "u", "permit-leak"), "r1");
        ToolIntent i0 = preparedIntent(runKey, "b1", 0, "c0", slowRead, ApprovalPolicy.defaults());
        ToolExecutionPolicy shortTimeout = new ToolExecutionPolicy(
                Duration.ofMillis(50L), ToolExecutionMode.SEQUENTIAL, 1, 0);

        ToolBatchExecutor.BatchOutcome outcome = executor.execute(
                runKey,
                List.of(i0),
                catalog,
                shortTimeout,
                CancellationToken.none(),
                true,
                event -> {
                },
                ToolBatchExecutor.IntentLifecycleListener.noop());
        assertEquals(ToolIntentState.FAILED, outcome.intents().getFirst().state());
        assertEquals(0, controller.activeGlobalTools());
        try (ExecutionAdmissionController.AdmissionPermit reacquired =
                controller.acquireTool(runKey, CancellationToken.none())) {
            assertEquals(1, controller.activeGlobalTools());
        }
        assertEquals(0, controller.activeGlobalTools());
    }

    /** P1-03: Store failure inside lifecycle.onOutcome propagates instead of returning lateDroppedPlaceholder. */
    @Test
    void outcomeStoreFailurePropagatesInsteadOfBeingSwallowed() {
        AgentTool okTool = Phase9TestFixtures.readOnlyTool("ok_tool", args -> "ok");
        ToolCatalog catalog = new ToolCatalog().register(okTool).freeze();
        RunKey runKey = RunKey.of(new SessionKey("t", "u", "outcome-err"), "r1");
        ToolIntent intent = preparedIntent(runKey, "b1", 0, "c0", okTool, ApprovalPolicy.defaults());
        ToolBatchExecutor executor = new ToolBatchExecutor();
        ToolBatchExecutor.IntentLifecycleListener failingListener =
                new ToolBatchExecutor.IntentLifecycleListener() {
                    @Override
                    public void onRunning(ToolIntent runningIntent, int attempt) {
                        // Recorded.
                    }

                    @Override
                    public void onOutcome(ToolIntent updatedIntent) {
                        throw new IllegalStateException("store write failed");
                    }
                };
        IllegalStateException thrown = assertThrows(
                IllegalStateException.class,
                () -> executor.execute(
                        runKey,
                        List.of(intent),
                        catalog,
                        ToolExecutionPolicy.defaults(),
                        CancellationToken.none(),
                        true,
                        event -> {
                        },
                        failingListener));
        assertEquals("store write failed", thrown.getMessage());
    }

    /** P1-04: Invalid resolution probe on a non-OUTCOME_UNKNOWN run is strictly read-only. */
    @Test
    void invalidResolutionOnRunningRunDoesNotMutateStore() {
        InMemoryAgentStore store = new InMemoryAgentStore();
        Phase9TestFixtures.MutableClock clock = new Phase9TestFixtures.MutableClock(BASE_TIME);
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider();
        try (AgentRuntime runtime = Phase9TestFixtures.runtime(provider)
                .store(store)
                .clock(clock)
                .build()) {
            SessionKey sessionKey = new SessionKey("t", "u", "readonly-probe");
            AgentSession session = runtime.openSession(sessionKey);
            RunProfileSnapshot snapshot = RunProfileSnapshot.fromProfile(
                    runtime.defaultProfile(), "1.0", AgentRuntime.profileFingerprint(runtime.defaultProfile()), sessionKey);
            CommitResult started = seedRunWithAssistantToolCall(
                    store, sessionKey, "run-probe", snapshot, "c1", "noop", clock);
            long revBefore = started.run().revision();

            OutcomeResolutionRequest invalidReq = new OutcomeResolutionRequest(
                    started.run().key(),
                    "batch-1",
                    0,
                    revBefore,
                    OutcomeDisposition.TERMINATE_RUN,
                    "ops",
                    "probe",
                    "op-probe-1",
                    null);
            JaException error = assertThrows(JaException.class, () -> session.resolveUnknownOutcome(invalidReq));
            assertEquals(JaErrorCode.RUN_OUTCOME_UNKNOWN, error.errorCode());
            StoredRun after = store.findRun(started.run().key()).orElseThrow();
            assertEquals(RunState.RUNNING, after.state());
            assertEquals(revBefore, after.revision());
            assertTrue(store.findOperation(sessionKey, "__ja_res__:op-probe-1").isEmpty());
        }
    }

    /** P1-05: TERMINATE_RUN completes the original parked AgentRun.result() and unblocks next session.start. */
    @Test
    void terminateRunCompletesOriginalHandleAndUnblocksNextStart() throws Exception {
        InMemoryAgentStore store = new InMemoryAgentStore();
        Phase9TestFixtures.MutableClock clock = new Phase9TestFixtures.MutableClock(BASE_TIME);
        AgentTool hangingSideEffect = Phase9TestFixtures.tool(
                "charge",
                ToolFlags.builder().readOnly(false).concurrencySafe(false).replayPolicy(ReplayPolicy.NEVER).build(),
                (ctx, args) -> CompletableFuture.supplyAsync(() -> {
                    try {
                        Thread.sleep(500L);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                    return ToolResult.text("late");
                }));
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueToolCall("c1", "charge", JsonObject.empty())
                .enqueueText("next-run-ok");
        try (AgentRuntime runtime = Phase9TestFixtures.runtime(provider)
                .store(store)
                .clock(clock)
                .tool(hangingSideEffect)
                .toolExecutionPolicy(new ToolExecutionPolicy(
                        Duration.ofMillis(60L), ToolExecutionMode.SEQUENTIAL, 1, 0))
                .build()) {
            AgentSession session = runtime.openSession(new SessionKey("t", "u", "term-unblock"));
            AgentRun<String> first = session.prompt("charge card");
            Phase9TestFixtures.awaitUntil(
                    "run parks in OUTCOME_UNKNOWN",
                    () -> first.state() == RunState.OUTCOME_UNKNOWN);
            StoredRun unknown = store.findRun(first.runKey()).orElseThrow();
            ToolIntent unknownIntent = store.findAllIntents(first.runKey()).getFirst();

            session.resolveUnknownOutcome(new OutcomeResolutionRequest(
                    first.runKey(),
                    unknownIntent.batchId(),
                    unknownIntent.callIndex(),
                    unknown.revision(),
                    OutcomeDisposition.TERMINATE_RUN,
                    "ops-admin",
                    "confirmed aborted",
                    "op-term-1",
                    null));

            AgentResult<String> firstResult = Phase9TestFixtures.await(first);
            assertEquals(RunState.FAILED, firstResult.state());
            assertEquals(JaErrorCode.RUN_OUTCOME_UNKNOWN, firstResult.failure().errorCode());

            AgentRun<String> second = session.prompt("next prompt");
            AgentResult<String> secondResult = Phase9TestFixtures.await(second);
            assertEquals(RunState.COMPLETED, secondResult.state());
            assertEquals("next-run-ok", secondResult.finalMessage().text());
        }
    }

    /** P1-06: RecoveryValidator accepts CANCEL_REQUESTED and SUSPENDED with CANCELLED batch. */
    @Test
    void recoveryValidatorAcceptsCancelRequestedAndCancelledSuspensionBatch() {
        InMemoryAgentStore store = new InMemoryAgentStore();
        Phase9TestFixtures.MutableClock clock = new Phase9TestFixtures.MutableClock(BASE_TIME);
        ModelRefModelHolder holder = new ModelRefModelHolder();
        CommitResult started = seedRunWithAssistantToolCall(
                store, holder.sessionKey, "run-c", holder.snapshot, "c1", "noop", clock);
        RecoveryValidator validator = new RecoveryValidator(
                id -> Optional.of(holder.profile),
                AgentRuntime::profileFingerprint,
                id -> Optional.empty(),
                holder.model::equals,
                name -> true);

        StoredRun cancelRequested = new StoredRun(
                started.run().key(),
                RunState.CANCEL_REQUESTED,
                started.run().phase(),
                started.run().revision(),
                started.run().fence(),
                started.run().firstEntryId(),
                started.run().finalEntryId(),
                started.run().profile(),
                started.run().accounting(),
                null,
                null,
                null,
                null,
                0,
                null,
                null,
                null,
                BASE_TIME,
                BASE_TIME,
                null);
        assertInstanceOf(
                RecoveryValidationResult.Valid.class,
                validator.validate(cancelRequested, started.checkpoint(), started.session(), null));

        StoredRun suspended = new StoredRun(
                started.run().key(),
                RunState.SUSPENDED,
                ExecutionPhase.EXECUTE_TOOLS,
                started.run().revision(),
                null,
                started.run().firstEntryId(),
                started.run().finalEntryId(),
                started.run().profile(),
                started.run().accounting(),
                null,
                null,
                null,
                null,
                0,
                null,
                null,
                null,
                BASE_TIME,
                BASE_TIME,
                null);
        SuspensionBatch cancelledBatch = new SuspensionBatch(
                "batch-cancel",
                started.run().key(),
                1L,
                SuspensionState.CANCELLED,
                List.of(new SuspensionItem(
                        "item-1",
                        0,
                        "batch-cancel:0",
                        new ApprovalRequest("c1", "noop", JsonObject.empty(), "ok"),
                        BASE_TIME.plusSeconds(60L),
                        ItemState.CANCELLED,
                        null,
                        "user:abort",
                        "aborted",
                        BASE_TIME)),
                BASE_TIME,
                BASE_TIME);
        assertInstanceOf(
                RecoveryValidationResult.Valid.class,
                validator.validate(suspended, started.checkpoint(), started.session(), cancelledBatch));
    }

    /** P1-06: Aborting a SUSPENDED/OPEN run cancels the durable suspension batch via cancelOpen. */
    @Test
    void abortingSuspendedOpenRunCancelsDurableSuspensionBatch() throws Exception {
        AgentTool approvalTool = Phase9TestFixtures.tool(
                "approve_me",
                ToolFlags.builder().readOnly(false).requiresApproval(true).replayPolicy(ReplayPolicy.NEVER).build(),
                (ctx, args) -> CompletableFuture.completedFuture(ToolResult.text("ran")));
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueToolCall("c1", "approve_me", JsonObject.empty());
        InMemoryAgentStore store = new InMemoryAgentStore();
        try (AgentRuntime runtime = Phase9TestFixtures.runtime(provider)
                .store(store)
                .tool(approvalTool)
                .build()) {
            AgentSession session = runtime.openSession(new SessionKey("t", "u", "abort-susp"));
            AgentRun<String> run = session.prompt("do sensitive");
            Phase9TestFixtures.awaitUntil("run suspended", () -> run.state() == RunState.SUSPENDED);
            SuspensionBatch open = session.openSuspension(run.runId()).orElseThrow();
            assertEquals(SuspensionState.OPEN, open.state());

            run.abort("user cancelled");
            AgentResult<String> result = Phase9TestFixtures.await(run);
            assertEquals(RunState.CANCELLED, result.state());
            SuspensionBatch after = store.findBatch(run.runKey(), open.batchId()).orElseThrow();
            assertEquals(SuspensionState.CANCELLED, after.state());
            assertEquals(ItemState.CANCELLED, after.items().getFirst().state());
        }
    }

    /** P1-08: TurnPlan.visibleTools rejects profile-allowed tools excluded from the frozen turn allowlist. */
    @Test
    void turnPlanVisibleToolsAreEnforcedDuringPreflight() {
        ModelRefModelHolder holder = new ModelRefModelHolder();
        AgentTool allowedTool = Phase9TestFixtures.readOnlyTool("allowed_tool", args -> "ok");
        AgentTool hiddenTool = Phase9TestFixtures.readOnlyTool("hidden_tool", args -> "secret");
        ToolCatalog catalog = new ToolCatalog().register(allowedTool).register(hiddenTool).freeze();
        ToolBatchPreflight preflight = new ToolBatchPreflight(
                new NetworkntJsonSchemaValidator(),
                List.of(),
                List.of());
        AssistantMessage assistant = Phase9TestFixtures.assistantMessage(
                List.of(
                        ToolCall.of("c1", "allowed_tool", JsonObject.empty()),
                        ToolCall.of("c2", "hidden_tool", JsonObject.empty())),
                StopReason.TOOL_USE,
                Usage.ZERO,
                holder.model);

        PreparedToolBatch prepared = preflight.prepare(
                RunKey.of(holder.sessionKey, "r1"),
                holder.snapshot,
                catalog,
                assistant,
                "batch-turn-allow",
                Set.of("allowed_tool"),
                CancellationToken.none());
        assertEquals(ToolIntentState.PREPARED, prepared.intents().get(0).state());
        assertEquals(ToolIntentState.REJECTED, prepared.intents().get(1).state());
    }

    /** P1-08: ApprovalPolicy.policyRevision changes invalidate frozen tool fingerprints. */
    @Test
    void approvalPolicyRevisionChangeChangesToolFingerprint() {
        AgentTool tool = Phase9TestFixtures.readOnlyTool("policy_tool", args -> "ok");
        ApprovalPolicy v1 = new ApprovalPolicy(
                Duration.ofHours(1L), DefaultApprovalArgumentProjector.strictDefault(), "rev-1");
        ApprovalPolicy v2 = new ApprovalPolicy(
                Duration.ofHours(1L), DefaultApprovalArgumentProjector.strictDefault(), "rev-2");
        assertNotEquals(
                ToolBatchPreflight.computeToolFingerprint(tool, v1),
                ToolBatchPreflight.computeToolFingerprint(tool, v2));
    }

    /** P1-08 / Environment fingerprint: resumed approval rejects execution when env fingerprint drifts. */
    @Test
    void environmentFingerprintChangeRejectsResumedApprovalWithZeroExecutions() throws Exception {
        AtomicReference<String> env = new AtomicReference<>("env-v1");
        AtomicInteger executions = new AtomicInteger();
        AgentTool base = Phase9TestFixtures.tool(
                "env_exec",
                ToolFlags.builder().readOnly(false).requiresApproval(true).replayPolicy(ReplayPolicy.NEVER).build(),
                (ctx, args) -> {
                    executions.incrementAndGet();
                    return CompletableFuture.completedFuture(ToolResult.text("executed"));
                });
        AgentTool dynamicEnvTool = new AgentTool() {
            @Override
            public ToolDefinition definition() {
                return base.definition();
            }

            @Override
            public ToolFlags flags() {
                return base.flags();
            }

            @Override
            public String environmentFingerprint() {
                return env.get();
            }

            @Override
            public CompletionStage<ToolResult> execute(
                    ToolCallContext context,
                    JsonObject arguments,
                    CancellationToken cancellation,
                    ToolUpdateSink updates) {
                return base.execute(context, arguments, cancellation, updates);
            }
        };
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueToolCall("c1", "env_exec", JsonObject.empty())
                .enqueueText("done-after-reject");
        try (AgentRuntime runtime = Phase9TestFixtures.runtime(provider)
                .tool(dynamicEnvTool)
                .build()) {
            AgentSession session = runtime.openSession(new SessionKey("t", "u", "env-drift"));
            AgentRun<String> run = session.prompt("run env tool");
            Phase9TestFixtures.awaitUntil("suspended", () -> run.state() == RunState.SUSPENDED);
            SuspensionBatch batch = session.openSuspension(run.runId()).orElseThrow();
            env.set("env-v2");
            session.submitSuspension(
                    run.runId(),
                    batch.batchId(),
                    new SuspensionSubmission(
                            batch.items().getFirst().itemId(),
                            batch.revision(),
                            "op-approve-env",
                            "reviewer",
                            new ApprovalAnswer(true, "approved on v1")));
            AgentResult<String> result = Phase9TestFixtures.await(run);
            assertEquals(RunState.COMPLETED, result.state());
            assertEquals(0, executions.get());
        }
    }

    /** P1-10: Per-session ContextManager keeps calibrationRatio isolated across tenants. */
    @Test
    void contextManagerCalibrationIsIsolatedPerSession() throws Exception {
        String longPrompt = "x".repeat(1_200);
        Phase9TestFixtures.SessionRoutingProvider router = new Phase9TestFixtures.SessionRoutingProvider()
                .register("sess-a", new Phase9TestFixtures.ScriptedProvider()
                        .enqueueTextWithUsage("reply-a", new Usage(2_000, 10, 0, 0, 0, 2_010)))
                .register("sess-b", new Phase9TestFixtures.ScriptedProvider()
                        .enqueueText("reply-b"));
        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(ModelRef.mock("test-model"))
                .providerRegistry(new ProviderRegistry(List.of(router)))
                .build()) {
            AgentSession sessionA = runtime.openSession(new SessionKey("tenant-a", "u1", "sess-a"));
            AgentSession sessionB = runtime.openSession(new SessionKey("tenant-b", "u2", "sess-b"));
            assertEquals(
                    RunState.COMPLETED,
                    Phase9TestFixtures.await(sessionA.prompt(longPrompt)).state());
            assertTrue(
                    sessionA.contextUsage().effectiveInputTokens()
                            > sessionA.contextUsage().estimatedInputTokens());
            assertEquals(EstimateSource.HEURISTIC, sessionB.contextUsage().source());
            assertEquals(
                    sessionB.contextUsage().estimatedInputTokens(),
                    sessionB.contextUsage().effectiveInputTokens());
        }
    }

    /** P1-12: Synchronous blocking ContextContributor times out cleanly within contributorTimeout. */
    @Test
    void synchronousBlockingContextContributorTimesOut() {
        ModelRefModelHolder holder = new ModelRefModelHolder();
        ContextContributor blocking = (ctx, cancel) -> {
            try {
                Thread.sleep(5_000L);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            return CompletableFuture.completedFuture(List.of());
        };
        RequestPlanner planner = new RequestPlanner(
                new ProviderRegistry(List.of(new Phase9TestFixtures.ScriptedProvider())),
                AttachmentPolicy.withDefaults(),
                new DefaultTokenEstimator(),
                new ContextManager(new DefaultTokenEstimator()),
                ContextPolicy.defaults(),
                null,
                null,
                List.of(blocking),
                List.of(),
                null,
                null,
                Duration.ofMillis(80L));
        TurnContext turnContext = new TurnContext(
                holder.sessionKey,
                RunKey.of(holder.sessionKey, "r1"),
                0,
                holder.model,
                ThinkingLevel.OFF,
                Usage.ZERO,
                Usage.ZERO,
                holder.profile.id(),
                null,
                List.of());
        long start = System.nanoTime();
        JaException error = assertThrows(
                JaException.class,
                () -> planner.collectContributions(turnContext, CancellationToken.none()));
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertEquals(JaErrorCode.NETWORK_TIMEOUT, error.errorCode());
        assertTrue(elapsedMs < 2_000L, "Expected timeout within contributorTimeout, took " + elapsedMs + "ms");
    }

    /** P1-14: SessionKey rejects unpaired UTF-16 surrogates and NUL characters in every partition field. */
    @Test
    void sessionKeyRejectsUnpairedSurrogatesAndNulCharacters() {
        assertThrows(IllegalArgumentException.class, () -> new SessionKey("bad\0tenant", "u", "s"));
        assertThrows(IllegalArgumentException.class, () -> new SessionKey("t", "bad\0user", "s"));
        assertThrows(IllegalArgumentException.class, () -> new SessionKey("t", "u", "bad\0session"));
        assertThrows(IllegalArgumentException.class, () -> new SessionKey("hi\uD800", "u", "s"));
        assertThrows(IllegalArgumentException.class, () -> new SessionKey("t", "\uDC00lo", "s"));
        assertThrows(IllegalArgumentException.class, () -> new SessionKey("t", "u", "bad\uD800x"));
        // Valid surrogate pair (emoji) must still be accepted.
        SessionKey valid = new SessionKey("tenant-\uD83D\uDE00", "user", "session");
        assertEquals("tenant-\uD83D\uDE00", valid.tenantId());
    }

    /** P2-01: In-flight RUNNING tool removed from catalog transitions to OUTCOME_UNKNOWN. */
    @Test
    void runningToolMissingFromCatalogTransitionsToOutcomeUnknown() {
        ToolCatalog emptyCatalog = new ToolCatalog().freeze();
        RunKey runKey = RunKey.of(new SessionKey("t", "u", "missing-running"), "r1");
        ToolIntent running = new ToolIntent(
                runKey,
                "b1",
                0,
                "c1",
                "vanished_tool",
                JsonObject.empty(),
                "fp-old",
                ReplayPolicy.NEVER,
                "ek-vanished",
                ToolIntentState.RUNNING,
                1,
                1L,
                null,
                null,
                null,
                BASE_TIME);
        ToolBatchExecutor executor = new ToolBatchExecutor();
        ToolBatchExecutor.BatchOutcome outcome = executor.execute(
                runKey,
                List.of(running),
                emptyCatalog,
                ToolExecutionPolicy.defaults(),
                CancellationToken.none(),
                true,
                event -> {
                },
                ToolBatchExecutor.IntentLifecycleListener.noop());
        assertTrue(outcome.hasOutcomeUnknown());
        assertEquals(ToolIntentState.OUTCOME_UNKNOWN, outcome.intents().getFirst().state());
    }

    /** P1-07: TurnSnapshot preserves returnDirectRequested and executableTools across round-trips. */
    @Test
    void turnSnapshotPreservesExecutableToolsAndReturnDirectRequested() {
        TurnSnapshot snap = new TurnSnapshot(
                2, "att-2", null, "fp-2", true, 1, Set.of("tool_a", "tool_b"), true);
        assertEquals(Set.of("tool_a", "tool_b"), snap.executableTools());
        assertTrue(snap.returnDirectRequested());
        TurnSnapshot legacy = new TurnSnapshot(1, "att-1", null, "fp-1", false, 0);
        assertEquals(null, legacy.executableTools());
        assertFalse(legacy.returnDirectRequested());
    }

    /** Ensures NATIVE_JSON_SCHEMA runs do not silently complete with null on stray synthetic tool calls. */
    @Test
    void nativeSchemaRunDoesNotSilentlyCompleteNullOnSyntheticToolCall() throws Exception {
        record SampleOutput(String summary) {}
        OutputContract<SampleOutput> contract =
                OutputContracts.forRecord("sample_output_v1", SampleOutput.class);
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueToolCall(
                        "stray-1",
                        ToolFallbackStrategy.STRUCTURED_OUTPUT_TOOL,
                        JsonObject.builder().put("summary", "wrong-channel").build())
                .enqueueText("{\"summary\":\"recovered-json\"}");
        InMemoryAgentStore store = new InMemoryAgentStore();
        ModelRef model = ModelRef.mock("native-schema-stray");
        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(model)
                .providerRegistry(new ProviderRegistry(List.of(provider)))
                .store(store)
                .outputContract(contract)
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun<SampleOutput> run = session.promptStructured(
                    UserMessage.text("produce sample"), contract);
            AgentResult<SampleOutput> result = Phase9TestFixtures.await(run);
            assertEquals(RunState.COMPLETED, result.state());
            assertNotNull(result.value());
            assertEquals("recovered-json", result.value().summary());
        }
    }

    /** Ensures CommitToolBatch persists tool.execution_end milestones for late SSE replay. */
    @Test
    void commitToolBatchPersistsToolExecutionEndInDurableJournal() throws Exception {
        AgentTool echoTool = Phase9TestFixtures.readOnlyTool("echo_msg", args -> "pong");
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueToolCall("call-echo", "echo_msg", JsonObject.empty())
                .enqueueText("done");
        InMemoryAgentStore store = new InMemoryAgentStore();
        ModelRef model = ModelRef.mock("durable-tool-end");
        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(model)
                .providerRegistry(new ProviderRegistry(List.of(provider)))
                .store(store)
                .tool(echoTool)
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun<String> run = session.prompt("ping");
            AgentResult<String> result = Phase9TestFixtures.await(run);
            assertEquals(RunState.COMPLETED, result.state());

            List<JournalEvent> events = store.readAfter(run.runKey(), 0L, 100);
            JournalEvent toolEnd = events.stream()
                    .filter(event -> "tool.execution_end".equals(event.eventType()))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("Expected durable tool.execution_end event"));
            assertEquals("call-echo", toolEnd.payload().getString("toolCallId"));
            assertEquals("echo_msg", toolEnd.payload().getString("toolName"));
            assertNotNull(toolEnd.payload().getString("executionKey"));
            assertNotNull(toolEnd.payload().getObject("result"));
            long batchCommittedIndex = -1L;
            long toolEndIndex = -1L;
            for (int i = 0; i < events.size(); i++) {
                if ("tool.execution_end".equals(events.get(i).eventType()) && toolEndIndex < 0) {
                    toolEndIndex = i;
                }
                if ("tool.batch_committed".equals(events.get(i).eventType()) && batchCommittedIndex < 0) {
                    batchCommittedIndex = i;
                }
            }
            assertTrue(toolEndIndex >= 0 && batchCommittedIndex > toolEndIndex,
                    "tool.execution_end should precede tool.batch_committed");
        }
    }

    private static ToolIntent preparedIntent(
            RunKey runKey,
            String batchId,
            int callIndex,
            String callId,
            AgentTool tool,
            ApprovalPolicy policy) {
        return new ToolIntent(
                runKey,
                batchId,
                callIndex,
                callId,
                tool.definition().name(),
                JsonObject.empty(),
                ToolBatchPreflight.computeToolFingerprint(tool, policy),
                tool.flags().replayPolicy(),
                "ek-" + batchId + "-" + callIndex,
                ToolIntentState.PREPARED,
                0,
                1L,
                null,
                null,
                null,
                BASE_TIME);
    }

    private static CommitResult seedRunWithAssistantToolCall(
            InMemoryAgentStore store,
            SessionKey sessionKey,
            String runId,
            RunProfileSnapshot snapshot,
            String callId,
            String toolName,
            Phase9TestFixtures.MutableClock clock) {
        if (store.find(sessionKey).isEmpty()) {
            store.create(sessionKey, "Seed", Map.of());
        }
        SessionSnapshot header = store.find(sessionKey).orElseThrow();
        Instant now = clock.instant();
        String userEntryId = "user-" + runId;
        String assistantEntryId = "asst-" + runId;
        SessionEntry userEntry = SessionEntry.message(
                userEntryId, sessionKey.sessionId(), header.tipEntryId(), header.version() + 1L,
                UserMessage.text("go"), now);
        AssistantMessage assistant = Phase9TestFixtures.assistantMessage(
                List.of(ToolCall.of(callId, toolName, JsonObject.empty())),
                StopReason.TOOL_USE,
                Usage.ZERO,
                snapshot.defaultModel());
        SessionEntry asstEntry = SessionEntry.message(
                assistantEntryId, sessionKey.sessionId(), userEntryId, header.version() + 2L,
                assistant, now);
        RunKey runKey = RunKey.of(sessionKey, runId);
        ExecutionFence fence = new ExecutionFence("owner-1", 1L, now.plus(Duration.ofMinutes(5L)));
        StoredRun run = new StoredRun(
                runKey,
                RunState.RUNNING,
                ExecutionPhase.PREPARE_TOOLS,
                0L,
                fence,
                userEntryId,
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

    /** P1-07: Crash after CommitToolBatch preserves returnDirectRequested so no extra model call fires. */
    @Test
    void crashAfterCommitToolBatchPreservesReturnDirectRequested() {
        InMemoryAgentStore store = new InMemoryAgentStore();
        Phase9TestFixtures.MutableClock clock = new Phase9TestFixtures.MutableClock(BASE_TIME);
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueText("must-not-be-called");
        ModelRefModelHolder holder = new ModelRefModelHolder();
        CommitResult started = seedRunWithAssistantToolCall(
                store, holder.sessionKey, "run-rd", holder.snapshot, "c-rd", "direct_tool", clock);
        ToolIntent prepared = new ToolIntent(
                started.run().key(),
                "batch-rd",
                0,
                "c-rd",
                "direct_tool",
                JsonObject.empty(),
                "fp-rd",
                ReplayPolicy.SAFE,
                "ek-rd",
                ToolIntentState.PREPARED,
                0,
                started.run().fence().generation(),
                null,
                null,
                null,
                clock.instant());
        RunCheckpoint executeCp = new RunCheckpoint(
                started.run().key(),
                started.run().revision() + 1L,
                ExecutionPhase.EXECUTE_TOOLS,
                0,
                started.session().tipEntryId(),
                started.checkpoint().assistantEntryId(),
                "batch-rd",
                holder.snapshot,
                TurnSnapshot.initial(0),
                RunAccounting.ZERO,
                OutputProgress.none(),
                PendingQueues.empty());
        CommitResult afterPrepare = store.commit(new RunCommit.PrepareToolBatch(
                started.run().key(),
                started.run().revision(),
                started.session().tipEntryId(),
                started.run().fence(),
                EntryBatch.of(List.of()),
                List.of(prepared),
                null,
                RunState.RUNNING,
                ExecutionPhase.EXECUTE_TOOLS,
                executeCp,
                List.of()));

        ToolResult directResult = ToolResult.text("direct-answer");
        ToolIntent succeeded = new ToolIntent(
                started.run().key(),
                "batch-rd",
                0,
                "c-rd",
                "direct_tool",
                JsonObject.empty(),
                "fp-rd",
                ReplayPolicy.SAFE,
                "ek-rd",
                ToolIntentState.SUCCEEDED,
                1,
                afterPrepare.run().fence().generation(),
                directResult,
                null,
                null,
                clock.instant());
        ToolResultMessage toolMessage = new ToolResultMessage(
                "c-rd",
                "direct_tool",
                List.of(TextContent.of("direct-answer")),
                false,
                clock.instant(),
                Duration.ZERO);
        SessionEntry toolEntry = SessionEntry.message(
                "tr-rd",
                holder.sessionKey.sessionId(),
                afterPrepare.session().tipEntryId(),
                afterPrepare.session().version() + 1L,
                toolMessage,
                clock.instant());
        TurnSnapshot turnWithReturnDirect = new TurnSnapshot(
                0, "att-0", holder.model, "fp-0", true, 0, Set.of("direct_tool"), true);
        RunCheckpoint finalizeTurnCp = new RunCheckpoint(
                started.run().key(),
                afterPrepare.run().revision() + 1L,
                ExecutionPhase.FINALIZE_TURN,
                0,
                toolEntry.id(),
                started.checkpoint().assistantEntryId(),
                null,
                holder.snapshot,
                turnWithReturnDirect,
                RunAccounting.ZERO,
                OutputProgress.none(),
                PendingQueues.empty());
        CommitResult afterBatch = store.commit(new RunCommit.CommitToolBatch(
                started.run().key(),
                afterPrepare.run().revision(),
                afterPrepare.session().tipEntryId(),
                afterPrepare.run().fence(),
                EntryBatch.single(toolEntry),
                List.of(succeeded),
                null,
                ExecutionPhase.FINALIZE_TURN,
                finalizeTurnCp,
                RunAccounting.ZERO,
                List.of()));

        RunEngine engine = newEngine(store, provider, clock);
        AtomicReference<AgentResult<?>> terminal = new AtomicReference<>();
        engine.advance(
                minimalHandle(started.run().key(), new ToolCatalog().freeze(), terminal),
                afterBatch.run().fence());

        assertEquals(RunState.COMPLETED, terminal.get().state());
        assertEquals(0, provider.recordedRequests().size());
    }

    private static RunEngine newEngine(
            InMemoryAgentStore store,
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
                store,
                store,
                store,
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
            RunKey runKey, ToolCatalog catalog, AtomicReference<AgentResult<?>> terminal) {
        return new RunEngine.RunHandle() {
            @Override
            public RunKey runKey() {
                return runKey;
            }

            @Override
            public CancellationToken cancellation() {
                return CancellationToken.none();
            }

            @Override
            public void transitionState(RunState target) {
                // Observed by store.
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

    private static final class ModelRefModelHolder {
        private final ModelRef model = ModelRef.mock("test-model");
        private final SessionKey sessionKey = new SessionKey("t", "u", "s-holder");
        private final RunProfile profile = RunProfile.defaults("default", model);
        private final RunProfileSnapshot snapshot = RunProfileSnapshot.fromProfile(
                profile, "1.0", AgentRuntime.profileFingerprint(profile), sessionKey);
    }
}
