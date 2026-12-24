/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.context.CompactionOutcome;
import io.github.kongweiguang.ja.agent.context.CompactionRequest;
import io.github.kongweiguang.ja.agent.context.CompactionStatus;
import io.github.kongweiguang.ja.agent.context.CompactionTrigger;
import io.github.kongweiguang.ja.agent.context.ContextBudget;
import io.github.kongweiguang.ja.agent.context.ContextManager;
import io.github.kongweiguang.ja.agent.context.ContextPolicy;
import io.github.kongweiguang.ja.agent.context.DefaultCompactionStrategy;
import io.github.kongweiguang.ja.agent.context.DefaultTokenEstimator;
import io.github.kongweiguang.ja.agent.context.ModelSummaryGenerator;
import io.github.kongweiguang.ja.agent.execution.ExecutionPhase;
import io.github.kongweiguang.ja.agent.execution.OutputProgress;
import io.github.kongweiguang.ja.agent.execution.PendingQueues;
import io.github.kongweiguang.ja.agent.execution.RunCheckpoint;
import io.github.kongweiguang.ja.agent.execution.TurnSnapshot;
import io.github.kongweiguang.ja.agent.execution.intent.OutcomeDisposition;
import io.github.kongweiguang.ja.agent.execution.intent.OutcomeResolutionRequest;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntent;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntentState;
import io.github.kongweiguang.ja.agent.delivery.LiveEventChannel;
import io.github.kongweiguang.ja.agent.delivery.LiveRunEvent;
import io.github.kongweiguang.ja.agent.delivery.ModelRouteResolver;
import io.github.kongweiguang.ja.agent.delivery.RuntimeSettings;
import io.github.kongweiguang.ja.agent.event.AgentEvent;
import io.github.kongweiguang.ja.agent.execution.internal.ExecutionSegment;
import io.github.kongweiguang.ja.agent.execution.internal.RecoveryValidator;
import io.github.kongweiguang.ja.agent.execution.internal.RunDispatcher;
import io.github.kongweiguang.ja.agent.execution.internal.RunEngine;
import io.github.kongweiguang.ja.agent.execution.internal.RunReconciler;
import io.github.kongweiguang.ja.agent.execution.internal.RunRecoveryScanner;
import io.github.kongweiguang.ja.agent.execution.internal.SegmentLease;
import io.github.kongweiguang.ja.agent.execution.internal.StoredRunResultResolver;
import io.github.kongweiguang.ja.agent.execution.internal.ToolBatchExecutor;
import io.github.kongweiguang.ja.agent.execution.internal.ToolBatchPreflight;
import io.github.kongweiguang.ja.agent.governance.CostEstimator;
import io.github.kongweiguang.ja.agent.governance.CostPolicy;
import io.github.kongweiguang.ja.agent.governance.ExecutionAdmissionController;
import io.github.kongweiguang.ja.agent.governance.ExecutionAdmissionPolicy;
import io.github.kongweiguang.ja.agent.governance.MoneyAmount;
import io.github.kongweiguang.ja.agent.governance.PendingQueuePolicy;
import io.github.kongweiguang.ja.agent.governance.RunAccounting;
import io.github.kongweiguang.ja.agent.governance.RunBudget;
import io.github.kongweiguang.ja.agent.internal.PendingMessageQueue;
import io.github.kongweiguang.ja.agent.run.QueueDrainMode;
import io.github.kongweiguang.ja.agent.internal.SessionLifecycle;
import io.github.kongweiguang.ja.agent.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.middleware.TurnPlanner;
import io.github.kongweiguang.ja.agent.output.OutputContract;
import io.github.kongweiguang.ja.agent.output.OutputStrategyMode;
import io.github.kongweiguang.ja.agent.output.StructuredOutputCoordinator;
import io.github.kongweiguang.ja.agent.output.ToolFallbackStrategy;
import io.github.kongweiguang.ja.agent.profile.RequestPlanner;
import io.github.kongweiguang.ja.agent.profile.RunFingerprints;
import io.github.kongweiguang.ja.agent.profile.RunProfile;
import io.github.kongweiguang.ja.agent.profile.RunProfileSnapshot;
import io.github.kongweiguang.ja.agent.profile.TurnPlan;
import io.github.kongweiguang.ja.agent.run.AgentResult;
import io.github.kongweiguang.ja.agent.run.AgentRun;
import io.github.kongweiguang.ja.agent.run.DrainResult;
import io.github.kongweiguang.ja.agent.run.ExecutionFence;
import io.github.kongweiguang.ja.agent.run.ProfileRunRequest;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunOptions;
import io.github.kongweiguang.ja.agent.run.RunRequest;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.run.RuntimeState;
import io.github.kongweiguang.ja.agent.session.EntryBatch;
import io.github.kongweiguang.ja.agent.session.EntryType;
import io.github.kongweiguang.ja.agent.session.SessionConflictException;
import io.github.kongweiguang.ja.agent.session.SessionEntry;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.store.AgentStore;
import io.github.kongweiguang.ja.agent.store.JournalEvent;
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
import io.github.kongweiguang.ja.agent.subrun.CancelSubtaskTool;
import io.github.kongweiguang.ja.agent.subrun.ChildRunHandle;
import io.github.kongweiguang.ja.agent.subrun.ChildRunRequest;
import io.github.kongweiguang.ja.agent.subrun.ChildRunResult;
import io.github.kongweiguang.ja.agent.subrun.DefaultSubRunExecutor;
import io.github.kongweiguang.ja.agent.subrun.DelegateSubtaskTool;
import io.github.kongweiguang.ja.agent.subrun.InitialContextSeed;
import io.github.kongweiguang.ja.agent.subrun.SubRunExecutor;
import io.github.kongweiguang.ja.agent.subrun.SubRunPolicy;
import io.github.kongweiguang.ja.agent.support.ScriptedMockProvider;
import io.github.kongweiguang.ja.agent.suspension.ApprovalAnswer;
import io.github.kongweiguang.ja.agent.suspension.ApprovalPolicy;
import io.github.kongweiguang.ja.agent.suspension.ChildWaitResult;
import io.github.kongweiguang.ja.agent.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.agent.suspension.SuspensionService;
import io.github.kongweiguang.ja.agent.suspension.SuspensionSubmission;
import io.github.kongweiguang.ja.agent.tool.AgentTool;
import io.github.kongweiguang.ja.agent.tool.ReplayPolicy;
import io.github.kongweiguang.ja.agent.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.tool.ToolCatalog;
import io.github.kongweiguang.ja.agent.tool.ToolExecutionMode;
import io.github.kongweiguang.ja.agent.tool.ToolExecutionPolicy;
import io.github.kongweiguang.ja.agent.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.tool.ToolOrigin;
import io.github.kongweiguang.ja.agent.tool.ToolOutcomeUnknownException;
import io.github.kongweiguang.ja.agent.tool.ToolOutputProjector;
import io.github.kongweiguang.ja.agent.tool.ToolResult;
import io.github.kongweiguang.ja.agent.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.agent.tool.internal.NetworkntJsonSchemaValidator;
import io.github.kongweiguang.ja.agent.trace.ExecutionTraceBridge;
import io.github.kongweiguang.ja.agent.trace.OperationalMetrics;
import io.github.kongweiguang.ja.agent.trace.TraceContext;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.media.AttachmentPolicy;
import io.github.kongweiguang.ja.ai.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.model.AttachmentLimits;
import io.github.kongweiguang.ja.ai.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.model.MediaModality;
import io.github.kongweiguang.ja.ai.model.ModelApi;
import io.github.kongweiguang.ja.ai.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.PromptCachePolicy;
import io.github.kongweiguang.ja.ai.model.ModelRouteSupport;
import io.github.kongweiguang.ja.ai.model.StopReason;
import io.github.kongweiguang.ja.ai.model.TextContent;
import io.github.kongweiguang.ja.ai.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.provider.MockModelProvider;
import io.github.kongweiguang.ja.ai.spi.FallbackModelRouter;
import io.github.kongweiguang.ja.ai.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.stream.DefaultEventStream;
import io.github.kongweiguang.ja.ai.stream.EventStream;
import io.github.kongweiguang.ja.ai.stream.EventSubscriber;
import io.github.kongweiguang.ja.ai.stream.ModelEventSink;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import io.github.kongweiguang.ja.ai.model.Usage;
import io.github.kongweiguang.ja.ai.model.UserMessage;
import io.github.kongweiguang.ja.ai.spi.ProviderRegistry;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.stream.CancellationTokenSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntSupplier;
import org.junit.jupiter.api.Test;

/**
 * Verifies Wave 2B runtime lifecycle contracts across {@code RT-01} through {@code RT-07}.
 *
 * @author kongweiguang
 */
class RuntimeLifecycleHardeningTest {
    private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

    record SummaryDto(String answer) {
    }

    @Test
    void pendingMessageQueueEnforcesItemAndByteBoundsWithoutDataLoss() {
        PendingMessageQueue queue = new PendingMessageQueue(new PendingQueuePolicy(2, 12));
        queue.enqueue("hello");
        queue.enqueue("world");
        assertEquals(2, queue.size());
        assertEquals(10L, queue.totalBytes());

        JaException itemOverflow = assertThrows(JaException.class, () -> queue.enqueue("!"));
        assertEquals(JaErrorCode.EXECUTION_REJECTED, itemOverflow.errorCode());
        assertEquals(2, queue.size());

        List<UserMessage> oversizedRestore = List.of(UserMessage.text("1234567890123"));
        JaException byteOverflow =
                assertThrows(JaException.class, () -> queue.restore(oversizedRestore));
        assertEquals(JaErrorCode.EXECUTION_REJECTED, byteOverflow.errorCode());
        assertEquals(2, queue.size());
        assertEquals(10L, queue.totalBytes());
    }

    @Test
    void executionAdmissionControllerSupportsNonBlockingAcquireAndTenantCleanup() {
        ExecutionAdmissionController controller = new ExecutionAdmissionController(
                new ExecutionAdmissionPolicy(1, 1, 2, 2, Duration.ofMillis(200)));
        Optional<ExecutionAdmissionController.AdmissionPermit> first =
                controller.tryAcquireRun("tenant-a");
        assertTrue(first.isPresent());
        assertEquals(1, controller.activeGlobalRuns());
        assertEquals(1, controller.activeTenantSlots());

        assertTrue(controller.tryAcquireRun("tenant-a").isEmpty());
        assertTrue(controller.tryAcquireRun("tenant-b").isEmpty());
        // Released slot immediately cleans up its tenant entry.
        assertEquals(1, controller.activeTenantSlots());

        first.get().close();
        first.get().close(); // Idempotent double-close.
        assertEquals(0, controller.activeGlobalRuns());
        assertEquals(0, controller.activeTenantSlots());
    }

    @Test
    void executionSegmentReleasesSessionEarlyAndIsIdempotent() {
        SessionLifecycle lifecycle = new SessionLifecycle("s1", Clock.fixed(T0, ZoneOffset.UTC));
        SessionLifecycle.SessionPermit sessionPermit =
                lifecycle.acquire(SessionLifecycle.Operation.RUN);
        ExecutionAdmissionController controller = new ExecutionAdmissionController(
                ExecutionAdmissionPolicy.defaults());
        ExecutionAdmissionController.AdmissionPermit runPermit =
                controller.tryAcquireRun("t1").orElseThrow();

        RunKey runKey = RunKey.of(new SessionKey("t1", "u1", "s1"), "r1");
        ExecutionFence fence = new ExecutionFence("node-a", 1L, T0.plusSeconds(60));
        DefaultAgentRun<String> handle = new DefaultAgentRun<>(
                runKey,
                RunState.RUNNING,
                null,
                Clock.fixed(T0, ZoneOffset.UTC),
                null,
                null,
                io.github.kongweiguang.ja.agent.tool.ToolCatalog::new,
                "",
                List::of,
                null,
                null,
                null,
                null,
                mode -> List.of(),
                mode -> List.of(),
                null,
                null,
                null,
                List.of());
        ExecutionSegment segment =
                new ExecutionSegment(handle, fence, sessionPermit, runPermit, null);
        assertEquals(TraceContext.empty(), segment.traceContext());
        assertFalse(lifecycle.isIdle());
        assertEquals(1, controller.activeGlobalRuns());

        segment.releaseSessionPermit();
        segment.releaseSessionPermit();
        assertTrue(lifecycle.isIdle());
        assertEquals(1, controller.activeGlobalRuns());

        segment.close();
        segment.close();
        assertEquals(0, controller.activeGlobalRuns());
    }

    @Test
    void segmentLeaseContinuesRenewingOnCancelRequestedAndRespectsFenceLost() {
        InMemoryAgentStore store = new InMemoryAgentStore(Clock.fixed(T0, ZoneOffset.UTC));
        SessionKey sessionKey = new SessionKey("t1", "u1", "s-lease");
        store.create(sessionKey, "lease test", Map.of());
        RunKey runKey = RunKey.of(sessionKey, "r-lease");
        ModelRef model = ModelRef.mock("m");
        RunProfile profile = RunProfile.defaults("p", model);
        RunProfileSnapshot snapshot = RunProfileSnapshot.fromProfile(
                profile, "1.0", RunFingerprints.profile(profile), sessionKey);
        ExecutionFence initialFence = new ExecutionFence("node-a", 0L, T0.plusSeconds(30));
        StoredRun run = new StoredRun(
                runKey, RunState.RUNNING, ExecutionPhase.PREPARE_TURN, 0L, initialFence,
                null, null, snapshot, RunAccounting.ZERO, null, null, null, null, 0,
                null, null, null, T0, T0, null);
        RunCheckpoint cp = new RunCheckpoint(
                runKey, 0L, ExecutionPhase.PREPARE_TURN, 0, null, null, null, snapshot,
                TurnSnapshot.initial(0), RunAccounting.ZERO, OutputProgress.none(), PendingQueues.empty());
        store.start(new StartRunCommand(
                sessionKey, 0L, null, EntryBatch.of(List.of()), run, cp,
                "op-lease", "fp-lease", initialFence, List.of()));

        AtomicInteger cancelCallbacks = new AtomicInteger();
        AtomicBoolean fenceLost = new AtomicBoolean();
        try (SegmentLease lease = new SegmentLease(
                store,
                runKey,
                initialFence,
                Duration.ofSeconds(30),
                Duration.ofSeconds(10),
                Clock.fixed(T0.plusSeconds(5), ZoneOffset.UTC),
                () -> fenceLost.set(true),
                intent -> cancelCallbacks.incrementAndGet())) {
            assertTrue(lease.renewNow());
            assertFalse(lease.isCancelRequested());

            CancelResult cancelResult = store.requestCancel(
                    new CancelRequest(runKey, "cancel-op-1", "user", "stop now"));
            assertTrue(cancelResult.newlyRequested());
            assertFalse(cancelResult.terminal());

            // Lease renewal must continue returning true while cancel is requested.
            assertTrue(lease.renewNow());
            assertTrue(lease.isCancelRequested());
            assertEquals(1, cancelCallbacks.get());
            assertFalse(fenceLost.get());
            assertTrue(lease.renewNow());
            assertEquals(1, cancelCallbacks.get());
        }
    }

    @Test
    void startWithProfileDefaultsPersistsContractAndSamplingOverrides() throws Exception {
        OutputContract<SummaryDto> contract = new OutputContract<>(
                "summary-v1",
                SummaryDto.class,
                JsonObject.builder()
                        .put("type", "object")
                        .put("properties", JsonObject.builder()
                                .put("answer", JsonObject.builder().put("type", "string").build())
                                .build())
                        .put("required", io.github.kongweiguang.ja.ai.json.JsonArray.of(
                                new io.github.kongweiguang.ja.ai.json.JsonString("answer")))
                        .put("additionalProperties", false)
                        .build(),
                OutputStrategyMode.TOOL_FALLBACK,
                1);
        ModelRef model = ModelRef.mock("mock-structured");
        RunProfile profile = RunProfile.builder("structured-profile", model)
                .defaultOutputContractId(contract.id())
                .build();
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueueToolCall(
                        "call-out",
                        ToolFallbackStrategy.STRUCTURED_OUTPUT_TOOL,
                        JsonObject.builder().put("answer", "ok").build())
                .enqueueText("done");
        ProviderRegistry registry = new ProviderRegistry().register(provider);

        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(model)
                .profile(profile)
                .defaultProfile(profile.id())
                .outputContract(contract)
                .providerRegistry(registry)
                .maxTokens(512)
                .temperature(0.25)
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun<?> run = session.startWithProfileDefaults(
                    ProfileRunRequest.builder()
                            .text("summarize")
                            .operationKey("op-prof-default")
                            .options(RunOptions.builder().temperature(0.1).build())
                            .build());
            AgentResult<?> result = run.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(RunState.COMPLETED, result.state());
            SummaryDto dto = assertInstanceOf(SummaryDto.class, result.value());
            assertEquals("ok", dto.answer());

            StoredRun stored = runtime.store().findRun(run.runKey()).orElseThrow();
            assertEquals(contract.id(), stored.outputContractId());
            assertEquals(contract.fingerprint(), stored.outputContractFingerprint());
            assertEquals(512, stored.profile().maxTokens());
            assertEquals(0.1, stored.profile().temperature());

            // Restoring from a fresh runtime resolves finalMessage and decoded DTO.
            Optional<AgentRun<?>> restoredOpt = session.findRun(run.runId());
            assertTrue(restoredOpt.isPresent());
            AgentResult<?> restored =
                    restoredOpt.get().result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(RunState.COMPLETED, restored.state());
        }
    }

    @Test
    void drainTransitionsLifecycleAndRejectsNewRuns() {
        ModelRef model = ModelRef.mock("m-drain");
        ProviderRegistry registry = new ProviderRegistry()
                .register(new ScriptedMockProvider().enqueueText("hi"));
        AgentRuntime runtime = AgentRuntime.builder()
                .model(model)
                .providerRegistry(registry)
                .build();
        assertEquals(RuntimeState.RUNNING, runtime.state());

        DrainResult drained = runtime.drain(Duration.ofSeconds(1));
        assertTrue(drained.drained());
        assertEquals(0, drained.activeRuns());
        assertEquals(RuntimeState.DRAINING, runtime.state());

        JaException rejected = assertThrows(JaException.class, runtime::openSession);
        assertEquals(JaErrorCode.EXECUTION_REJECTED, rejected.errorCode());

        runtime.close(Duration.ofSeconds(1));
        assertEquals(RuntimeState.CLOSED, runtime.state());
    }

    @Test
    void cancelSubtaskToolReportsTruthfulCancelResult() throws Exception {
        InMemoryAgentStore store = new InMemoryAgentStore(Clock.fixed(T0, ZoneOffset.UTC));
        SessionKey parentSession = new SessionKey("t1", "u1", "parent-s");
        SessionKey childSession = new SessionKey("t1", "u1", "child-s");
        store.create(parentSession, "parent", Map.of());
        store.create(childSession, "child", Map.of());
        RunKey parentKey = RunKey.of(parentSession, "parent-r");
        RunKey childKey = RunKey.of(childSession, "child-r");
        ModelRef model = ModelRef.mock("m");
        RunProfile profile = RunProfile.defaults("p", model);
        RunProfileSnapshot childSnap = RunProfileSnapshot.fromProfile(
                profile, "1.0", RunFingerprints.profile(profile), childSession);
        StoredRun childRun = new StoredRun(
                childKey, RunState.RUNNING, ExecutionPhase.PREPARE_TURN, 0L,
                new ExecutionFence("remote-node", 1L, T0.plusSeconds(60)),
                null, null, childSnap, RunAccounting.ZERO, null, null,
                parentSession.sessionId(), parentKey.runId(), 1, null, null, null, T0, T0, null);
        RunCheckpoint childCp = new RunCheckpoint(
                childKey, 0L, ExecutionPhase.PREPARE_TURN, 0, null, null, null, childSnap,
                TurnSnapshot.initial(0), RunAccounting.ZERO, OutputProgress.none(), PendingQueues.empty());
        store.start(new StartRunCommand(
                childSession, 0L, null, EntryBatch.of(List.of()), childRun, childCp,
                "op-child", "fp-child", childRun.fence(), List.of()));

        SubRunExecutor stubExecutor = new SubRunExecutor() {
            @Override
            public <T> ChildRunHandle<T> spawn(
                    RunKey p, RunProfileSnapshot pp, int d, ChildRunRequest<T> r, CancellationToken c) {
                throw new AssertionError("unused");
            }

            @Override
            public ChildWaitResult waitForChildren(
                    RunKey p, List<RunKey> c, boolean all, Duration t, CancellationToken ct) {
                throw new AssertionError("unused");
            }

            @Override
            public CancelResult cancelChild(RunKey parent, CancelRequest request) {
                return store.requestCancel(request);
            }

            @Override
            public Optional<ChildRunResult<?>> getChildResult(RunKey p, RunKey c) {
                return Optional.empty();
            }
        };

        CancelSubtaskTool tool = new CancelSubtaskTool(stubExecutor, store);
        ToolCallContext ctx = new ToolCallContext(
                parentSession, parentKey, "call-1", "exec-1", 0,
                CancellationToken.none(), ToolUpdateSink.noop());
        ToolResult result = tool.execute(
                ctx,
                JsonObject.builder().put("childRunId", childKey.runId()).put("reason", "no longer needed").build(),
                CancellationToken.none(),
                ToolUpdateSink.noop()).toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertFalse(result.isError());
        assertTrue(result.text().contains("\"state\":\"RUNNING\""));
        assertTrue(result.text().contains("\"newlyRequested\":true"));
        assertTrue(result.text().contains("\"terminal\":false"));
        assertTrue(result.text().contains("\"cancelled\":false"));
    }

    @Test
    void recoveryScannerRefreshesClaimTimeAndPaginatesCompositeCursors() {
        AtomicReference<Instant> nowRef = new AtomicReference<>(T0);
        Clock mutableClock = new Clock() {
            @Override
            public ZoneOffset getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return nowRef.get();
            }
        };
        InMemoryAgentStore baseStore = new InMemoryAgentStore(mutableClock);
        ModelRef model = ModelRef.mock("m");
        RunProfile profile = RunProfile.defaults("p", model);

        for (String tenant : List.of("tenant-a", "tenant-b")) {
            SessionKey sk = new SessionKey(tenant, "u1", "shared-s");
            baseStore.create(sk, tenant, Map.of());
            RunKey rk = RunKey.of(sk, "same-run-id");
            RunProfileSnapshot snap = RunProfileSnapshot.fromProfile(
                    profile, "1.0", RunFingerprints.profile(profile), sk);
            ExecutionFence expired = new ExecutionFence("dead-node", 0L, T0.minusSeconds(10));
            StoredRun stored = new StoredRun(
                    rk, RunState.ACCEPTED, ExecutionPhase.PREPARE_TURN, 0L, expired,
                    null, null, snap, RunAccounting.ZERO, null, null, null, null, 0,
                    null, null, null, T0, T0, null);
            RunCheckpoint cp = new RunCheckpoint(
                    rk, 0L, ExecutionPhase.PREPARE_TURN, 0, null, null, null, snap,
                    TurnSnapshot.initial(0), RunAccounting.ZERO, OutputProgress.none(), PendingQueues.empty());
            baseStore.start(new StartRunCommand(
                    sk, 0L, null, EntryBatch.of(List.of()), stored, cp,
                    "op-" + tenant, "fp-" + tenant, expired, List.of()));
        }

        List<ExecutionFence> claimedFences = new ArrayList<>();
        RunExecutionStore advancingStore = new RunExecutionStore() {
            @Override
            public CommitResult start(StartRunCommand c) {
                return baseStore.start(c);
            }

            @Override
            public Optional<ExecutionFence> claim(RunKey rk, String owner, Instant now, Instant leaseUntil) {
                // Advance clock during scan so claim must use fresh clock.instant().
                nowRef.set(nowRef.get().plusSeconds(120));
                return baseStore.claim(rk, owner, now, leaseUntil);
            }

            @Override
            public RenewResult renew(RunKey rk, ExecutionFence f, Instant until) {
                return baseStore.renew(rk, f, until);
            }

            @Override
            public CancelResult requestCancel(CancelRequest req) {
                return baseStore.requestCancel(req);
            }

            @Override
            public Map<RunKey, RunStatus> findRunStatuses(Collection<RunKey> keys) {
                return baseStore.findRunStatuses(keys);
            }

            @Override
            public CommitResult commit(RunCommit commit) {
                return baseStore.commit(commit);
            }

            @Override
            public Optional<StoredRun> findRun(RunKey rk) {
                return baseStore.findRun(rk);
            }

            @Override
            public Optional<StoredOperation> findOperation(SessionKey sk, String op) {
                return baseStore.findOperation(sk, op);
            }

            @Override
            public List<StoredRun> listRuns(SessionKey sk) {
                return baseStore.listRuns(sk);
            }

            @Override
            public List<StoredRun> findChildren(RunKey parent) {
                return baseStore.findChildren(parent);
            }

            @Override
            public Optional<RunCheckpoint> findCheckpoint(RunKey rk) {
                return baseStore.findCheckpoint(rk);
            }

            @Override
            public List<ToolIntent> findIntents(RunKey rk, String batchId) {
                return baseStore.findIntents(rk, batchId);
            }

            @Override
            public List<ToolIntent> findAllIntents(RunKey rk) {
                return baseStore.findAllIntents(rk);
            }

            @Override
            public List<StoredRun> findRecoverable(Instant now, int limit, RecoveryCursor after) {
                return baseStore.findRecoverable(now, limit, after);
            }

            @Override
            public Optional<CommitResult> admitChildRun(ChildRunAdmission admission) {
                return baseStore.admitChildRun(admission);
            }
        };

        RecoveryValidator validator = new RecoveryValidator(
                id -> Optional.of(profile), RunFingerprints::profile, id -> Optional.empty(), m -> true, null);
        SuspensionService suspensionService = new SuspensionService(
                baseStore, new NetworkntJsonSchemaValidator(), mutableClock, rk -> {});
        try (RunRecoveryScanner scanner = new RunRecoveryScanner(
                advancingStore, baseStore, baseStore, suspensionService, validator,
                "node-b", Duration.ofSeconds(60), Duration.ofSeconds(30), Duration.ofSeconds(2),
                1, mutableClock, null, (rk, f, p) -> claimedFences.add(f), null)) {
            RunRecoveryScanner.ScanResult scan = scanner.scanOnce();
            assertEquals(2, scan.claimedRuns());
            assertEquals(2, claimedFences.size());
            assertTrue(claimedFences.get(1).leaseUntil().isAfter(claimedFences.get(0).leaseUntil()));
        }
    }

    @Test
    void runReconcilerRestoresFinalMessageAndStructuredDto() {
        InMemoryAgentStore store = new InMemoryAgentStore(Clock.fixed(T0, ZoneOffset.UTC));
        SessionKey sk = new SessionKey("t1", "u1", "s-rec");
        SessionSnapshot header = store.create(sk, "reconcile", Map.of());
        RunKey rk = RunKey.of(sk, "r-rec");
        OutputContract<SummaryDto> contract = new OutputContract<>(
                "sum-rec",
                SummaryDto.class,
                JsonObject.builder()
                        .put("type", "object")
                        .put("properties", JsonObject.builder()
                                .put("answer", JsonObject.builder().put("type", "string").build())
                                .build())
                        .put("required", io.github.kongweiguang.ja.ai.json.JsonArray.of(
                                new io.github.kongweiguang.ja.ai.json.JsonString("answer")))
                        .put("additionalProperties", false)
                        .build(),
                OutputStrategyMode.TOOL_FALLBACK,
                1);
        ModelRef model = ModelRef.mock("m");
        RunProfile profile = RunProfile.defaults("p", model);
        RunProfileSnapshot snap = RunProfileSnapshot.fromProfile(
                profile, "1.0", RunFingerprints.profile(profile), sk);
        ExecutionFence fence = new ExecutionFence("node-a", 0L, T0.plusSeconds(60));
        StoredRun initial = new StoredRun(
                rk, RunState.RUNNING, ExecutionPhase.PREPARE_TURN, 0L, fence,
                null, null, snap, RunAccounting.ZERO, contract.id(), contract.fingerprint(),
                null, null, 0, null, null, null, T0, T0, null);
        RunCheckpoint cp = new RunCheckpoint(
                rk, 0L, ExecutionPhase.PREPARE_TURN, 0, null, null, null, snap,
                TurnSnapshot.initial(0), RunAccounting.ZERO, OutputProgress.none(), PendingQueues.empty());
        store.start(new StartRunCommand(
                sk, header.version(), header.tipEntryId(), EntryBatch.of(List.of()),
                initial, cp, "op-rec", "fp-rec", fence, List.of()));

        AssistantMessage finalMsg = new AssistantMessage(
                List.of(TextContent.of("final-text")), model.api(), model.provider(),
                model.model(), "resp-1", Usage.ZERO, StopReason.STOP, null, T0, Duration.ZERO);
        SessionEntry finalEntry = new SessionEntry(
                "entry-final", sk.sessionId(), null, 2L, EntryType.MESSAGE,
                MessageCodec.toJson(finalMsg), T0);
        StoredRun terminal = new StoredRun(
                rk, RunState.COMPLETED, ExecutionPhase.FINALIZE_RUN, 1L, null,
                finalEntry.id(), finalEntry.id(), snap, RunAccounting.ZERO,
                contract.id(), contract.fingerprint(), null, null, 0, null, null,
                JsonObject.builder().put("answer", "42").build(), T0, T0, T0);
        store.commit(new RunCommit.FinishRun(
                rk, 0L, null, fence, EntryBatch.single(finalEntry), terminal, null, null,
                terminal.terminalResultJson(), List.of()));

        StoredRunResultResolver resolver = new StoredRunResultResolver(
                store, id -> contract.id().equals(id) ? Optional.of(contract) : Optional.empty());
        RunReconciler reconciler = new RunReconciler(store, resolver);
        List<AgentResult<?>> results = new ArrayList<>();
        int reconciled = reconciler.reconcile(
                List.of(rk), rt -> results.add(rt.result()), status -> {});
        assertEquals(1, reconciled);
        assertEquals(1, results.size());
        assertNotNull(results.getFirst().finalMessage());
        assertEquals("final-text", results.getFirst().finalMessage().text());
        SummaryDto dto = assertInstanceOf(SummaryDto.class, results.getFirst().value());
        assertEquals("42", dto.answer());
    }

    @Test
    void postPersistDispatchFailureWithFailingFinishRunReportsRecoverableAndNeverFabricatesFailed() {
        InMemoryAgentStore baseStore = new InMemoryAgentStore(Clock.fixed(T0, ZoneOffset.UTC));
        SessionKey sk = new SessionKey("t1", "u1", "s-p001");
        SessionSnapshot header = baseStore.create(sk, "p001", Map.of());
        RunKey rk = RunKey.of(sk, "r-p001");
        ModelRef model = ModelRef.mock("m");
        RunProfile profile = RunProfile.defaults("p", model);
        RunProfileSnapshot snap = RunProfileSnapshot.fromProfile(
                profile, "1.0", RunFingerprints.profile(profile), sk);
        ExecutionFence fence = new ExecutionFence("node-a", 0L, T0.plusSeconds(60));
        StoredRun initial = new StoredRun(
                rk, RunState.ACCEPTED, ExecutionPhase.PREPARE_TURN, 0L, fence,
                null, null, snap, RunAccounting.ZERO, null, null,
                null, null, 0, null, null, null, T0, T0, null);
        RunCheckpoint cp = new RunCheckpoint(
                rk, 0L, ExecutionPhase.PREPARE_TURN, 0, null, null, null, snap,
                TurnSnapshot.initial(0), RunAccounting.ZERO, OutputProgress.none(), PendingQueues.empty());
        baseStore.start(new StartRunCommand(
                sk, header.version(), header.tipEntryId(), EntryBatch.of(List.of()),
                initial, cp, "op-p001", "fp-p001", fence, List.of()));

        RunExecutionStore failingFinishStore = new RunExecutionStore() {
            @Override
            public CommitResult start(StartRunCommand command) {
                return baseStore.start(command);
            }

            @Override
            public Optional<ExecutionFence> claim(RunKey key, String owner, Instant now, Instant until) {
                return baseStore.claim(key, owner, now, until);
            }

            @Override
            public RenewResult renew(RunKey key, ExecutionFence f, Instant until) {
                return baseStore.renew(key, f, until);
            }

            @Override
            public CancelResult requestCancel(CancelRequest request) {
                return baseStore.requestCancel(request);
            }

            @Override
            public Map<RunKey, RunStatus> findRunStatuses(Collection<RunKey> keys) {
                return baseStore.findRunStatuses(keys);
            }

            @Override
            public CommitResult commit(RunCommit commit) {
                if (commit instanceof RunCommit.FinishRun) {
                    throw new RuntimeException("simulated FinishRun outage");
                }
                return baseStore.commit(commit);
            }

            @Override
            public Optional<StoredRun> findRun(RunKey key) {
                return baseStore.findRun(key);
            }

            @Override
            public Optional<StoredOperation> findOperation(SessionKey key, String op) {
                return baseStore.findOperation(key, op);
            }

            @Override
            public List<StoredRun> listRuns(SessionKey key) {
                return baseStore.listRuns(key);
            }

            @Override
            public List<StoredRun> findChildren(RunKey parent) {
                return baseStore.findChildren(parent);
            }

            @Override
            public Optional<RunCheckpoint> findCheckpoint(RunKey key) {
                return baseStore.findCheckpoint(key);
            }

            @Override
            public List<ToolIntent> findIntents(RunKey key, String batchId) {
                return baseStore.findIntents(key, batchId);
            }

            @Override
            public List<ToolIntent> findAllIntents(RunKey key) {
                return baseStore.findAllIntents(key);
            }

            @Override
            public List<StoredRun> findRecoverable(Instant now, int limit, RecoveryCursor after) {
                return baseStore.findRecoverable(now, limit, after);
            }

            @Override
            public Optional<CommitResult> admitChildRun(ChildRunAdmission admission) {
                return baseStore.admitChildRun(admission);
            }
        };

        ExecutorService rejectingExecutor = new AbstractExecutorService() {
            @Override
            public void shutdown() {
            }

            @Override
            public List<Runnable> shutdownNow() {
                return List.of();
            }

            @Override
            public boolean isShutdown() {
                return false;
            }

            @Override
            public boolean isTerminated() {
                return false;
            }

            @Override
            public boolean awaitTermination(long timeout, TimeUnit unit) {
                return true;
            }

            @Override
            public void execute(Runnable command) {
                throw new RejectedExecutionException("executor saturated");
            }
        };

        try (AgentRuntime dummy = AgentRuntime.builder()
                .model(model)
                .providerRegistry(new ProviderRegistry()
                        .register(new ScriptedMockProvider()))
                .store(baseStore)
                .build()) {
            ExecutionAdmissionController admission = new ExecutionAdmissionController(
                    ExecutionAdmissionPolicy.defaults());
            RunDispatcher dispatcher = new RunDispatcher(
                    baseStore,
                    failingFinishStore,
                    dummy.runEngine(),
                    admission,
                    null,
                    rejectingExecutor,
                    Clock.fixed(T0, ZoneOffset.UTC),
                    () -> {});
            SessionLifecycle lifecycle = new SessionLifecycle(sk.sessionId(), Clock.fixed(T0, ZoneOffset.UTC));
            SessionLifecycle.SessionPermit sessionPermit = lifecycle.acquire(SessionLifecycle.Operation.RUN);
            ExecutionAdmissionController.AdmissionPermit runPermit =
                    admission.tryAcquireRun(sk.tenantId()).orElseThrow();
            DefaultAgentRun<String> handle = new DefaultAgentRun<>(
                    rk,
                    RunState.ACCEPTED,
                    null,
                    Clock.fixed(T0, ZoneOffset.UTC),
                    null,
                    null,
                    io.github.kongweiguang.ja.agent.tool.ToolCatalog::new,
                    "",
                    List::of,
                    null,
                    null,
                    null,
                    null,
                    mode -> List.of(),
                    mode -> List.of(),
                    null,
                    null,
                    null,
                    List.of());
            ExecutionSegment segment = new ExecutionSegment(
                    handle, fence, sessionPermit, runPermit, TraceContext.empty());
            AtomicReference<RunDispatcher.DispatchFailureOutcome> observedOutcome =
                    new AtomicReference<>();
            JaException thrown = assertThrows(
                    JaException.class,
                    () -> dispatcher.dispatch(
                            segment,
                            s -> {},
                            (s, e) -> {
                                throw new AssertionError("onExecutionFailure must not fire on rejection");
                            },
                            (s, e, report) -> observedOutcome.set(report.outcome()),
                            s -> {}));
            assertEquals(JaErrorCode.RUN_ADMISSION_OUTCOME_UNKNOWN, thrown.errorCode());
            assertEquals(RunDispatcher.DispatchFailureOutcome.RECOVERABLE, observedOutcome.get());
            assertEquals(RunState.ACCEPTED, handle.state());
            assertEquals(RunState.ACCEPTED, baseStore.findRun(rk).orElseThrow().state());
            assertEquals(0, admission.activeGlobalRuns());
        }
    }

    @Test
    void resolveUnknownOutcomeHandlesCancelledUnknownAndPreservesSiblingTerminateRun() {
        Clock clock = Clock.fixed(T0, ZoneOffset.UTC);
        InMemoryAgentStore store = new InMemoryAgentStore(clock);
        ModelRef model = ModelRef.mock("m");
        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(model)
                .providerRegistry(new ProviderRegistry()
                        .register(new ScriptedMockProvider()))
                .store(store)
                .clock(clock)
                .autoRecovery(false)
                .build()) {
            // Scenario 1: Cancelled OUTCOME_UNKNOWN -> CANCEL_REQUESTED -> CANCELLED.
            SessionKey sk1 = new SessionKey("t1", "u1", "s-p101-cancel");
            AgentSession session1 = runtime.openSession(sk1);
            RunKey rk1 = RunKey.of(sk1, "r-p101-cancel");
            String batch1 = "batch-1";
            RunProfileSnapshot snap1 = RunProfileSnapshot.fromProfile(
                    runtime.defaultProfile(), "1.0", RunFingerprints.profile(runtime.defaultProfile()), sk1);
            ExecutionFence fence1 = new ExecutionFence(runtime.instanceId(), 0L, T0.plusSeconds(60));
            SessionSnapshot h1 = store.find(sk1).orElseThrow();
            StoredRun run1 = new StoredRun(
                    rk1, RunState.RUNNING, ExecutionPhase.EXECUTE_TOOLS, 0L, fence1,
                    null, null, snap1, RunAccounting.ZERO, null, null,
                    null, null, 0, null, null, null, T0, T0, null);
            RunCheckpoint cp1 = new RunCheckpoint(
                    rk1, 0L, ExecutionPhase.EXECUTE_TOOLS, 0, h1.tipEntryId(), null, batch1, snap1,
                    TurnSnapshot.initial(0), RunAccounting.ZERO, OutputProgress.none(), PendingQueues.empty());
            store.start(new StartRunCommand(
                    sk1, h1.version(), h1.tipEntryId(), EntryBatch.of(List.of()),
                    run1, cp1, "op-c1", "fp-c1", fence1, List.of()));
            ToolIntent i1 = new ToolIntent(
                    rk1, batch1, 0, "tc-1", "pay", JsonObject.builder().build(),
                    "tfp-1", ReplayPolicy.NEVER, "ek-1", ToolIntentState.PREPARED,
                    0, 0L, null, null, null, T0, ToolOrigin.local());
            RunCheckpoint cp1b = new RunCheckpoint(
                    rk1, 1L, ExecutionPhase.EXECUTE_TOOLS, 0, h1.tipEntryId(), null, batch1, snap1,
                    TurnSnapshot.initial(0), RunAccounting.ZERO, OutputProgress.none(), PendingQueues.empty());
            StoredRun afterPrep1 = store.commit(new RunCommit.PrepareToolBatch(
                    rk1, 0L, h1.tipEntryId(), fence1, EntryBatch.of(List.of()),
                    List.of(i1), null, RunState.RUNNING, ExecutionPhase.EXECUTE_TOOLS, cp1b, List.of())).run();
            afterPrep1 = store.commit(new RunCommit.CommitToolIntentResult(
                    rk1, afterPrep1.revision(), h1.tipEntryId(), fence1, batch1, 0,
                    ToolIntentState.RUNNING, null, List.of())).run();
            afterPrep1 = store.commit(new RunCommit.CommitToolIntentResult(
                    rk1, afterPrep1.revision(), h1.tipEntryId(), fence1, batch1, 0,
                    ToolIntentState.OUTCOME_UNKNOWN, null, List.of())).run();
            RunCheckpoint cp1u = new RunCheckpoint(
                    rk1, afterPrep1.revision() + 1L, ExecutionPhase.EXECUTE_TOOLS, 0, h1.tipEntryId(),
                    null, batch1, snap1, TurnSnapshot.initial(0), RunAccounting.ZERO,
                    OutputProgress.none(), PendingQueues.empty());
            afterPrep1 = store.commit(new RunCommit.AdvancePhase(
                    rk1, afterPrep1.revision(), h1.tipEntryId(), fence1, ExecutionPhase.EXECUTE_TOOLS,
                    RunState.OUTCOME_UNKNOWN, cp1u, List.of())).run();
            store.requestCancel(new CancelRequest(rk1, "op-cancel-1", "user", "stop now"));
            StoredRun cancelledUnknown = store.findRun(rk1).orElseThrow();
            assertEquals(RunState.OUTCOME_UNKNOWN, cancelledUnknown.state());
            assertTrue(cancelledUnknown.isCancelRequested());

            CommitResult res1 = session1.resolveUnknownOutcome(new OutcomeResolutionRequest(
                    rk1, batch1, 0, cancelledUnknown.revision(), OutcomeDisposition.CONFIRM_SUCCEEDED,
                    "ops", "confirmed", "res-c1", ToolResult.text("paid")));
            assertEquals(RunState.CANCEL_REQUESTED, res1.run().state());
            assertEquals(ExecutionPhase.FINALIZE_RUN, res1.checkpoint().phase());

            // Scenario 2: Earlier sibling TERMINATE_RUN preserved when final sibling is CONFIRM_SUCCEEDED.
            SessionKey sk2 = new SessionKey("t1", "u1", "s-p101-sibling");
            AgentSession session2 = runtime.openSession(sk2);
            RunKey rk2 = RunKey.of(sk2, "r-p101-sibling");
            String batch2 = "batch-2";
            RunProfileSnapshot snap2 = RunProfileSnapshot.fromProfile(
                    runtime.defaultProfile(), "1.0", RunFingerprints.profile(runtime.defaultProfile()), sk2);
            ExecutionFence fence2 = new ExecutionFence(runtime.instanceId(), 0L, T0.plusSeconds(60));
            SessionSnapshot h2 = store.find(sk2).orElseThrow();
            StoredRun run2 = new StoredRun(
                    rk2, RunState.RUNNING, ExecutionPhase.EXECUTE_TOOLS, 0L, fence2,
                    null, null, snap2, RunAccounting.ZERO, null, null,
                    null, null, 0, null, null, null, T0, T0, null);
            RunCheckpoint cp2 = new RunCheckpoint(
                    rk2, 0L, ExecutionPhase.EXECUTE_TOOLS, 0, h2.tipEntryId(), null, batch2, snap2,
                    TurnSnapshot.initial(0), RunAccounting.ZERO, OutputProgress.none(), PendingQueues.empty());
            store.start(new StartRunCommand(
                    sk2, h2.version(), h2.tipEntryId(), EntryBatch.of(List.of()),
                    run2, cp2, "op-s2", "fp-s2", fence2, List.of()));
            ToolIntent ia = new ToolIntent(
                    rk2, batch2, 0, "tc-a", "pay-a", JsonObject.builder().build(),
                    "tfp-a", ReplayPolicy.NEVER, "ek-a", ToolIntentState.PREPARED,
                    0, 0L, null, null, null, T0, ToolOrigin.local());
            ToolIntent ib = new ToolIntent(
                    rk2, batch2, 1, "tc-b", "pay-b", JsonObject.builder().build(),
                    "tfp-b", ReplayPolicy.NEVER, "ek-b", ToolIntentState.PREPARED,
                    0, 0L, null, null, null, T0, ToolOrigin.local());
            RunCheckpoint cp2b = new RunCheckpoint(
                    rk2, 1L, ExecutionPhase.EXECUTE_TOOLS, 0, h2.tipEntryId(), null, batch2, snap2,
                    TurnSnapshot.initial(0), RunAccounting.ZERO, OutputProgress.none(), PendingQueues.empty());
            StoredRun afterPrep2 = store.commit(new RunCommit.PrepareToolBatch(
                    rk2, 0L, h2.tipEntryId(), fence2, EntryBatch.of(List.of()),
                    List.of(ia, ib), null, RunState.RUNNING, ExecutionPhase.EXECUTE_TOOLS, cp2b, List.of())).run();
            for (int idx = 0; idx < 2; idx++) {
                afterPrep2 = store.commit(new RunCommit.CommitToolIntentResult(
                        rk2, afterPrep2.revision(), h2.tipEntryId(), fence2, batch2, idx,
                        ToolIntentState.RUNNING, null, List.of())).run();
                afterPrep2 = store.commit(new RunCommit.CommitToolIntentResult(
                        rk2, afterPrep2.revision(), h2.tipEntryId(), fence2, batch2, idx,
                        ToolIntentState.OUTCOME_UNKNOWN, null, List.of())).run();
            }
            RunCheckpoint cp2u = new RunCheckpoint(
                    rk2, afterPrep2.revision() + 1L, ExecutionPhase.EXECUTE_TOOLS, 0, h2.tipEntryId(),
                    null, batch2, snap2, TurnSnapshot.initial(0), RunAccounting.ZERO,
                    OutputProgress.none(), PendingQueues.empty());
            afterPrep2 = store.commit(new RunCommit.AdvancePhase(
                    rk2, afterPrep2.revision(), h2.tipEntryId(), fence2, ExecutionPhase.EXECUTE_TOOLS,
                    RunState.OUTCOME_UNKNOWN, cp2u, List.of())).run();

            CommitResult first = session2.resolveUnknownOutcome(new OutcomeResolutionRequest(
                    rk2, batch2, 0, afterPrep2.revision(), OutcomeDisposition.TERMINATE_RUN,
                    "ops", "abort batch", "res-s2-a", null));
            assertEquals(RunState.OUTCOME_UNKNOWN, first.run().state());

            CommitResult second = session2.resolveUnknownOutcome(new OutcomeResolutionRequest(
                    rk2, batch2, 1, first.run().revision(), OutcomeDisposition.CONFIRM_SUCCEEDED,
                    "ops", "settled", "res-s2-b", ToolResult.text("ok")));
            assertEquals(RunState.FAILED, second.run().state());
            assertEquals(ExecutionPhase.FINALIZE_RUN, second.run().phase());
            assertNull(second.checkpoint());
        }
    }

    @Test
    void readyApprovalResumesAutomaticallyAfterPermitReleaseWithAutoRecoveryDisabled() throws Exception {
        ModelRef model = ModelRef.mock("m");
        CountDownLatch blockerEntered = new CountDownLatch(1);
        CountDownLatch releaseBlocker = new CountDownLatch(1);
        AgentTool approveTool = new AgentTool() {
            @Override
            public ToolDefinition definition() {
                return new ToolDefinition(
                        "approve_me",
                        "Requires approval",
                        JsonObject.builder().put("type", "object").build());
            }

            @Override
            public ToolFlags flags() {
                return ToolFlags.builder()
                        .requiresApproval(true)
                        .replayPolicy(ReplayPolicy.SAFE)
                        .build();
            }

            @Override
            public CompletionStage<ToolResult> execute(
                    ToolCallContext context,
                    JsonObject arguments,
                    CancellationToken cancellation,
                    ToolUpdateSink updates) {
                return CompletableFuture.completedFuture(ToolResult.text("approved-ok"));
            }
        };
        AgentTool blockTool = new AgentTool() {
            @Override
            public ToolDefinition definition() {
                return new ToolDefinition(
                        "block_permit",
                        "Holds the sole permit",
                        JsonObject.builder().put("type", "object").build());
            }

            @Override
            public CompletionStage<ToolResult> execute(
                    ToolCallContext context,
                    JsonObject arguments,
                    CancellationToken cancellation,
                    ToolUpdateSink updates) {
                blockerEntered.countDown();
                try {
                    assertTrue(releaseBlocker.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                return CompletableFuture.completedFuture(ToolResult.text("released"));
            }
        };

        ModelProvider routingProvider = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                String firstText = request.messages().stream()
                        .filter(UserMessage.class::isInstance)
                        .map(Object::toString)
                        .findFirst()
                        .orElse("");
                boolean hasToolResult = request.messages().stream()
                        .anyMatch(ToolResultMessage.class::isInstance);
                MockModelProvider step = new MockModelProvider();
                if (firstText.contains("start-A")) {
                    if (hasToolResult) {
                        step.enqueueText("run-a-done");
                    } else {
                        step.enqueueToolCall("call-a", "approve_me", JsonObject.builder().build());
                    }
                } else {
                    if (hasToolResult) {
                        step.enqueueText("run-b-done");
                    } else {
                        step.enqueueToolCall("call-b", "block_permit", JsonObject.builder().build());
                    }
                }
                return step.stream(request, cancellation, sink);
            }
        };

        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(model)
                .providerRegistry(new ProviderRegistry().register(routingProvider))
                .tool(approveTool)
                .tool(blockTool)
                .admissionPolicy(new ExecutionAdmissionPolicy(1, 1, 4, 4, Duration.ofSeconds(5)))
                .autoRecovery(false)
                .build()) {
            AgentSession sessionA = runtime.openSession();
            AgentRun<String> runA = sessionA.prompt("start-A");
            long deadline = System.currentTimeMillis() + 5_000L;
            Optional<SuspensionBatch> batchOpt = Optional.empty();
            while (System.currentTimeMillis() < deadline) {
                batchOpt = sessionA.openSuspension(runA.runId());
                if (batchOpt.isPresent()) {
                    break;
                }
                Thread.sleep(10);
            }
            assertTrue(batchOpt.isPresent(), "Run A should suspend for approval");
            SuspensionBatch batch = batchOpt.get();

            AgentSession sessionB = runtime.openSession();
            AgentRun<String> runB = sessionB.prompt("start-B");
            assertTrue(blockerEntered.await(5, TimeUnit.SECONDS), "Run B should hold the sole permit");

            // Approve Run A while Run B holds the sole global permit.
            sessionA.submitSuspension(
                    runA.runId(),
                    batch.batchId(),
                    new SuspensionSubmission(
                            batch.items().getFirst().itemId(),
                            batch.revision(),
                            "op-approve-a",
                            "approver",
                            new ApprovalAnswer(true, "ok")));
            assertEquals(RunState.SUSPENDED, runA.state());

            // Release Run B -> permit release must automatically resume and complete Run A.
            releaseBlocker.countDown();
            AgentResult<String> resultB = runB.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(RunState.COMPLETED, resultB.state());

            AgentResult<String> resultA = runA.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(RunState.COMPLETED, resultA.state());
            assertEquals("run-a-done", resultA.finalMessage().text());
        }
    }

    @Test
    void promptOnProfileWithDefaultContractPersistsNullContractPairAndBuilderExposesRuntimeControls() {
        OutputContract<SummaryDto> contract = new OutputContract<>(
                "sum-default",
                SummaryDto.class,
                JsonObject.builder()
                        .put("type", "object")
                        .put("properties", JsonObject.builder()
                                .put("answer", JsonObject.builder().put("type", "string").build())
                                .build())
                        .put("required", io.github.kongweiguang.ja.ai.json.JsonArray.of(
                                new io.github.kongweiguang.ja.ai.json.JsonString("answer")))
                        .put("additionalProperties", false)
                        .build(),
                OutputStrategyMode.TOOL_FALLBACK,
                1);
        ModelRef model = ModelRef.mock("m");
        RunProfile profileWithDefault = RunProfile.builder("p-def", model)
                .defaultOutputContractId(contract.id())
                .build();
        AtomicInteger scansRecorded = new AtomicInteger();
        AtomicReference<IntSupplier> sseGauge = new AtomicReference<>();
        AtomicReference<IntSupplier> backlogGauge = new AtomicReference<>();
        OperationalMetrics metrics = new OperationalMetrics() {
            @Override
            public void recordRecoveryScan(int scanned, int recovered) {
                scansRecorded.incrementAndGet();
            }

            @Override
            public void bindActiveSseSubscriptions(IntSupplier countSupplier) {
                sseGauge.set(countSupplier);
            }

            @Override
            public void bindRecoveryBacklog(IntSupplier countSupplier) {
                backlogGauge.set(countSupplier);
            }
        };
        InMemoryAgentStore store = new InMemoryAgentStore(Clock.fixed(T0, ZoneOffset.UTC));
        try (AgentRuntime runtime = AgentRuntime.builder()
                .profile(profileWithDefault)
                .defaultProfile("p-def")
                .outputContract(contract)
                .providerRegistry(new ProviderRegistry()
                        .register(new ScriptedMockProvider().enqueueText("plain")))
                .store(store)
                .streamEpoch(42L)
                .ttftTimeout(Duration.ofSeconds(3))
                .operationalMetrics(metrics)
                .autoRecovery(false)
                .build()) {
            assertEquals(42L, runtime.streamEpoch());
            assertEquals(Duration.ofSeconds(3), runtime.ttftTimeout());
            assertNotNull(sseGauge.get());
            assertNotNull(backlogGauge.get());
            assertEquals(0, sseGauge.get().getAsInt());
            assertEquals(0, backlogGauge.get().getAsInt());
            runtime.recoveryScanner().scanOnce();
            assertEquals(1, scansRecorded.get());

            AgentSession session = runtime.openSession();
            AgentRun<String> run = session.prompt("hello");
            AgentResult<String> result = run.result().toCompletableFuture().join();
            assertEquals(RunState.COMPLETED, result.state());
            StoredRun stored = store.findRun(run.runKey()).orElseThrow();
            assertEquals(null, stored.outputContractId());
            assertEquals(null, stored.outputContractFingerprint());
        }
    }

    @Test
    void defaultAgentRunKeysToolMilestoneCursorsByToolCallId() {
        RunKey rk = RunKey.of(new SessionKey("t1", "u1", "s-cur"), "r-cur");
        List<LiveRunEvent> published = new ArrayList<>();
        LiveEventChannel channel = new LiveEventChannel() {
            @Override
            public void publish(RunKey key, LiveRunEvent event) {
                published.add(event);
            }

            @Override
            public AutoCloseable subscribe(RunKey key, EventSubscriber<LiveRunEvent> subscriber) {
                return () -> {};
            }
        };
        DefaultAgentRun<String> run = new DefaultAgentRun<>(
                rk, RunState.RUNNING, channel, 7L, Clock.fixed(T0, ZoneOffset.UTC),
                null, null, io.github.kongweiguang.ja.agent.tool.ToolCatalog::new,
                "", List::of, null, null, null, null,
                m -> List.of(), m -> List.of(), null, null, null, List.of());
        run.onCommittedEvents(List.of(
                new JournalEvent(rk, 5L, "run.started", null,
                        JsonObject.builder().build(), T0),
                new JournalEvent(rk, 10L, "tool.execution_end", null,
                        JsonObject.builder().put("toolCallId", "tc-1").build(), T0),
                new JournalEvent(rk, 11L, "tool.execution_end", null,
                        JsonObject.builder().put("toolCallId", "tc-2").build(), T0),
                new JournalEvent(rk, 12L, "tool.outcome_unknown", null,
                        JsonObject.builder().put("toolCallId", "tc-3").build(), T0)));
        run.emit(new AgentEvent.ToolExecutionEnd(rk, "tc-2", "t", "ek-2", ToolResult.text("b")));
        run.emit(new AgentEvent.ToolExecutionEnd(rk, "tc-1", "t", "ek-1", ToolResult.text("a")), 21L);
        run.emit(new AgentEvent.ToolOutcomeUnknown(rk, "b1", 0, "tc-3", "t", "ek-3", "unknown"), 22L);
        run.emit(new AgentEvent.RunStarted(rk, "default"), 8L);
        run.emit(new AgentEvent.RunStarted(rk, "default"));
        assertEquals(5, published.size());
        assertNull(published.get(0).journalCursor());
        assertEquals(21L, published.get(1).journalCursor());
        assertEquals(22L, published.get(2).journalCursor());
        assertEquals(8L, published.get(3).journalCursor());
        assertNull(published.get(4).journalCursor());
        assertEquals(7L, published.get(0).streamEpoch());
    }

    @Test
    void p1r1DuplicateReplayRecoversAndPublicFindRunConverges() throws Exception {
        AtomicReference<Instant> nowRef = new AtomicReference<>(T0);
        Clock mutableClock = mutableClock(nowRef);
        InMemoryAgentStore sharedStore = new InMemoryAgentStore(mutableClock);
        ModelRef model = ModelRef.mock("m-p1r1");
        CountDownLatch runtimeAEntered = new CountDownLatch(1);
        CountDownLatch releaseRuntimeA = new CountDownLatch(1);

        ModelProvider blockingProvider = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                runtimeAEntered.countDown();
                try {
                    releaseRuntimeA.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                return new MockModelProvider().enqueueText("from-a").stream(request, cancellation, sink);
            }
        };
        ModelProvider recoveringProvider = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                return new MockModelProvider().enqueueText("recovered-by-b").stream(request, cancellation, sink);
            }
        };

        SessionKey sk = new SessionKey("t1", "u1", "s-p1r1-dup");
        try (AgentRuntime runtimeA = AgentRuntime.builder()
                .instanceId("node-a")
                .model(model)
                .providerRegistry(new ProviderRegistry().register(blockingProvider))
                .store(sharedStore)
                .clock(mutableClock)
                .executingClaimLease(Duration.ofSeconds(10))
                .autoRecovery(false)
                .build();
                AgentRuntime runtimeB = AgentRuntime.builder()
                        .instanceId("node-b")
                        .model(model)
                        .providerRegistry(new ProviderRegistry().register(recoveringProvider))
                        .store(sharedStore)
                        .clock(mutableClock)
                        .executingClaimLease(Duration.ofSeconds(10))
                        .autoRecovery(false)
                        .build()) {
            AgentSession sessionA = runtimeA.openSession(sk);
            RunRequest<String> req = RunRequest.<String>builder()
                    .text("hello")
                    .operationKey("op-p1r1-dup")
                    .build();
            AgentRun<String> handleA = sessionA.start(req);
            assertTrue(runtimeAEntered.await(5, TimeUnit.SECONDS));

            // Duplicate start on B returns a non-terminal replay handle.
            AgentSession sessionB = runtimeB.openSession(sk);
            AgentRun<String> replayHandle = sessionB.start(req);
            assertEquals(handleA.runKey(), replayHandle.runKey());
            assertFalse(replayHandle.state().isTerminal());

            // Public findRun() returns a tracked non-terminal handle that must also converge.
            AgentRun<?> findHandle = sessionB.findRun(handleA.runId()).orElseThrow();
            assertFalse(findHandle.state().isTerminal());

            // Expire A's lease so B claims, recovers on a fresh handle, and completes.
            nowRef.set(T0.plusSeconds(30));
            RunRecoveryScanner.ScanResult scan = runtimeB.recoveryScanner().scanOnce();
            assertEquals(1, scan.claimedRuns());

            AgentResult<String> replayResult =
                    replayHandle.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            AgentResult<?> findResult =
                    findHandle.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(RunState.COMPLETED, replayResult.state());
            assertEquals("recovered-by-b", replayResult.finalMessage().text());
            assertEquals(RunState.COMPLETED, findResult.state());
            assertEquals("recovered-by-b", findResult.finalMessage().text());
        } finally {
            releaseRuntimeA.countDown();
        }
    }

    @Test
    void p1r1CancelledOutcomeUnknownConvergesToCancelled() throws Exception {
        Clock clock = Clock.fixed(T0, ZoneOffset.UTC);
        InMemoryAgentStore store = new InMemoryAgentStore(clock);
        ModelRef model = ModelRef.mock("m-p1r1-cancel");
        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(model)
                .providerRegistry(new ProviderRegistry().register(new ScriptedMockProvider()))
                .store(store)
                .clock(clock)
                .autoRecovery(false)
                .build()) {
            SessionKey sk = new SessionKey("t1", "u1", "s-p1r1-unk");
            AgentSession session = runtime.openSession(sk);
            RunKey rk = RunKey.of(sk, "r-p1r1-unk");
            String batchId = "batch-unk";
            RunProfileSnapshot snap = RunProfileSnapshot.fromProfile(
                    runtime.defaultProfile(), "1.0", RunFingerprints.profile(runtime.defaultProfile()), sk);
            ExecutionFence fence = new ExecutionFence(runtime.instanceId(), 0L, T0.plusSeconds(60));
            SessionSnapshot h = store.find(sk).orElseThrow();
            StoredRun run = new StoredRun(
                    rk, RunState.RUNNING, ExecutionPhase.EXECUTE_TOOLS, 0L, fence,
                    null, null, snap, RunAccounting.ZERO, null, null,
                    null, null, 0, null, null, null, T0, T0, null);
            RunCheckpoint cp = new RunCheckpoint(
                    rk, 0L, ExecutionPhase.EXECUTE_TOOLS, 0, h.tipEntryId(), null, batchId, snap,
                    TurnSnapshot.initial(0), RunAccounting.ZERO, OutputProgress.none(), PendingQueues.empty());
            store.start(new StartRunCommand(
                    sk, h.version(), h.tipEntryId(), EntryBatch.of(List.of()),
                    run, cp, "op-unk", "fp-unk", fence, List.of()));
            ToolIntent intent = new ToolIntent(
                    rk, batchId, 0, "tc-u", "pay", JsonObject.builder().build(),
                    "tfp-u", ReplayPolicy.NEVER, "ek-u", ToolIntentState.PREPARED,
                    0, 0L, null, null, null, T0, ToolOrigin.local());
            RunCheckpoint cpB = new RunCheckpoint(
                    rk, 1L, ExecutionPhase.EXECUTE_TOOLS, 0, h.tipEntryId(), null, batchId, snap,
                    TurnSnapshot.initial(0), RunAccounting.ZERO, OutputProgress.none(), PendingQueues.empty());
            StoredRun afterPrep = store.commit(new RunCommit.PrepareToolBatch(
                    rk, 0L, h.tipEntryId(), fence, EntryBatch.of(List.of()),
                    List.of(intent), null, RunState.RUNNING, ExecutionPhase.EXECUTE_TOOLS, cpB, List.of())).run();
            afterPrep = store.commit(new RunCommit.CommitToolIntentResult(
                    rk, afterPrep.revision(), h.tipEntryId(), fence, batchId, 0,
                    ToolIntentState.RUNNING, null, List.of())).run();
            afterPrep = store.commit(new RunCommit.CommitToolIntentResult(
                    rk, afterPrep.revision(), h.tipEntryId(), fence, batchId, 0,
                    ToolIntentState.OUTCOME_UNKNOWN, null, List.of())).run();
            RunCheckpoint cpU = new RunCheckpoint(
                    rk, afterPrep.revision() + 1L, ExecutionPhase.EXECUTE_TOOLS, 0, h.tipEntryId(),
                    null, batchId, snap, TurnSnapshot.initial(0), RunAccounting.ZERO,
                    OutputProgress.none(), PendingQueues.empty());
            afterPrep = store.commit(new RunCommit.AdvancePhase(
                    rk, afterPrep.revision(), h.tipEntryId(), fence, ExecutionPhase.EXECUTE_TOOLS,
                    RunState.OUTCOME_UNKNOWN, cpU, List.of())).run();

            // Obtain a non-terminal handle through public findRun() while OUTCOME_UNKNOWN.
            AgentRun<?> observed = session.findRun(rk.runId()).orElseThrow();
            store.requestCancel(new CancelRequest(rk, "op-cancel-unk", "user", "stop unk"));
            session.reconcileLocalHandles();
            assertTrue(((DefaultAgentRun<?>) observed).cancellation().isCancelled());

            session.resolveUnknownOutcome(new OutcomeResolutionRequest(
                    rk, batchId, 0, afterPrep.revision(), OutcomeDisposition.CONFIRM_SUCCEEDED,
                    "ops", "settled", "res-unk-1", ToolResult.text("ok")));
            AgentResult<?> finalResult =
                    observed.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(RunState.CANCELLED, finalResult.state());
        }
    }

    /** Verifies public abort intent survives an ambiguous tool result and blocks automatic continuation. */
    @Test
    void publicAbortIntentSurvivesOutcomeUnknownAndBlocksResolutionRetry() throws Exception {
        assertPublicAbortOutcomeUnknownResolution(OutcomeDisposition.CONFIRM_SUCCEEDED);
        assertPublicAbortOutcomeUnknownResolution(OutcomeDisposition.AUTHORIZE_RETRY);
    }

    /** Exercises one public abort while a non-replayable tool is in flight. */
    private void assertPublicAbortOutcomeUnknownResolution(OutcomeDisposition disposition) throws Exception {
        Clock clock = Clock.fixed(T0, ZoneOffset.UTC);
        InMemoryAgentStore store = new InMemoryAgentStore(clock);
        CountDownLatch toolEntered = new CountDownLatch(1);
        CountDownLatch releaseTool = new CountDownLatch(1);
        AtomicInteger toolCalls = new AtomicInteger();
        AtomicInteger modelCalls = new AtomicInteger();
        AgentTool chargeTool = new AgentTool() {
            @Override
            public ToolDefinition definition() {
                return new ToolDefinition(
                        "charge_card", "Charges a card", JsonObject.builder().put("type", "object").build());
            }

            @Override
            public ToolFlags flags() {
                return ToolFlags.builder().readOnly(false).replayPolicy(ReplayPolicy.NEVER).build();
            }

            @Override
            public CompletionStage<ToolResult> execute(
                    ToolCallContext context,
                    JsonObject arguments,
                    CancellationToken cancellation,
                    ToolUpdateSink updates) {
                toolCalls.incrementAndGet();
                toolEntered.countDown();
                // Wait past abort-induced interruption so the non-interruptible remote call stays
                // in flight until the test verifies the pre-outcome abort revision/fence snapshot.
                if (!awaitUninterruptibly(releaseTool, Duration.ofSeconds(5))) {
                    return CompletableFuture.failedFuture(
                            new AssertionError("Tool was not released by the regression test"));
                }
                return CompletableFuture.failedFuture(new ToolOutcomeUnknownException("gateway timeout"));
            }
        };
        ScriptedMockProvider scripted = new ScriptedMockProvider()
                .enqueueToolCall("tc-abort-unknown", "charge_card", JsonObject.empty())
                .enqueueText("must-not-run");
        ModelProvider countedProvider = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                modelCalls.incrementAndGet();
                return scripted.stream(request, cancellation, sink);
            }
        };
        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(ModelRef.mock("m-public-abort-unknown-" + disposition.name().toLowerCase()))
                .providerRegistry(new ProviderRegistry().register(countedProvider))
                .tool(chargeTool)
                .store(store)
                .clock(clock)
                .autoRecovery(false)
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun<String> run = session.prompt("charge the card");
            assertTrue(toolEntered.await(5, TimeUnit.SECONDS));
            StoredRun beforeAbort = store.findRun(run.runKey()).orElseThrow();

            run.abort("user cancelled");

            StoredRun afterAbort = store.findRun(run.runKey()).orElseThrow();
            assertNotNull(afterAbort.cancellation());
            assertEquals(beforeAbort.revision(), afterAbort.revision());
            assertEquals(beforeAbort.fence(), afterAbort.fence());
            releaseTool.countDown();
            waitForState(store, run.runKey(), RunState.OUTCOME_UNKNOWN);
            StoredRun unknown = store.findRun(run.runKey()).orElseThrow();
            String batchId = store.findCheckpoint(run.runKey()).orElseThrow().batchId();
            assertNotNull(batchId);

            if (disposition == OutcomeDisposition.CONFIRM_SUCCEEDED) {
                session.resolveUnknownOutcome(new OutcomeResolutionRequest(
                        run.runKey(),
                        batchId,
                        0,
                        unknown.revision(),
                        disposition,
                        "ops",
                        "confirmed after cancellation",
                        "abort-confirm-" + run.runId(),
                        ToolResult.text("charge confirmed")));
                AgentResult<String> result = run.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertEquals(RunState.CANCELLED, result.state());
                ToolIntent confirmed = store.findIntents(run.runKey(), batchId).getFirst();
                assertEquals(ToolIntentState.SUCCEEDED, confirmed.state());
                assertEquals("charge confirmed", confirmed.result().text());
            } else {
                JaException refused = assertThrows(JaException.class, () -> session.resolveUnknownOutcome(
                        new OutcomeResolutionRequest(
                                run.runKey(),
                                batchId,
                                0,
                                unknown.revision(),
                                disposition,
                                "ops",
                                "retry after cancellation",
                                "abort-retry-" + run.runId(),
                                null)));
                assertEquals(JaErrorCode.CANCELLED, refused.errorCode());
                assertEquals(RunState.OUTCOME_UNKNOWN, store.findRun(run.runKey()).orElseThrow().state());
            }
            assertEquals(1, toolCalls.get());
            assertEquals(1, modelCalls.get());
        } finally {
            releaseTool.countDown();
        }
    }

    /** Awaits {@code latch} until {@code timeout}, keeping the interrupt flag restored on exit. */
    private static boolean awaitUninterruptibly(CountDownLatch latch, Duration timeout) {
        long deadlineNanos = System.nanoTime() + timeout.toNanos();
        boolean interrupted = false;
        try {
            while (true) {
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0L) {
                    return latch.getCount() == 0L;
                }
                try {
                    return latch.await(remainingNanos, TimeUnit.NANOSECONDS);
                } catch (InterruptedException ignored) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** P1-05: a synchronous result callback can acquire the sole run permit for its next prompt. */
    @Test
    void terminalResultCallbackCanStartNextRunWithSinglePermit() throws Exception {
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueueText("first complete")
                .enqueueText("second complete");
        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(ModelRef.mock("m-p1-05-single-permit"))
                .providerRegistry(new ProviderRegistry().register(provider))
                .admissionPolicy(new ExecutionAdmissionPolicy(
                        1, 1, 1, 1, Duration.ofSeconds(2)))
                .autoRecovery(false)
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun<String> first = session.prompt("first prompt");
            AgentResult<String> second = first.result()
                    .thenCompose(ignored -> session.prompt("next prompt").result())
                    .toCompletableFuture()
                    .get(5, TimeUnit.SECONDS);

            assertEquals(RunState.COMPLETED, second.state());
            assertEquals("second complete", second.finalMessage().text());
        }
    }

    /** P1-06: one steering message is checkpointed before model entry and the next waits for recovery. */
    @Test
    void oneAtATimeSteeringSurvivesCallModelCrashWithoutConsumingSecondMessage() throws Exception {
        AtomicReference<Instant> nowRef = new AtomicReference<>(T0);
        Clock clock = mutableClock(nowRef);
        InMemoryAgentStore backing = new InMemoryAgentStore(clock);
        AtomicBoolean crashAfterAdvance = new AtomicBoolean(true);
        CountDownLatch crashInjected = new CountDownLatch(1);
        AgentStore crashStore = (AgentStore) Proxy.newProxyInstance(
                AgentStore.class.getClassLoader(),
                new Class<?>[] { AgentStore.class },
                (proxy, method, args) -> {
                    if ("commit".equals(method.getName())
                            && args != null
                            && args.length == 1
                            && args[0] instanceof RunCommit.AdvancePhase advance
                            && advance.targetPhase() == ExecutionPhase.CALL_MODEL
                            && !advance.checkpoint().queues().steering().isEmpty()
                            && crashAfterAdvance.compareAndSet(true, false)) {
                        Object committed = invokeStore(backing, method, args);
                        crashInjected.countDown();
                        throw new SessionConflictException(
                                advance.runKey().sessionId(), "simulated crash after CALL_MODEL checkpoint");
                    }
                    return invokeStore(backing, method, args);
                });
        CountDownLatch toolEntered = new CountDownLatch(1);
        CountDownLatch releaseTool = new CountDownLatch(1);
        AgentTool stepTool = new AgentTool() {
            @Override
            public ToolDefinition definition() {
                return new ToolDefinition(
                        "step_once", "Runs one step", JsonObject.builder().put("type", "object").build());
            }

            @Override
            public ToolFlags flags() {
                return ToolFlags.builder().readOnly(true).replayPolicy(ReplayPolicy.SAFE).build();
            }

            @Override
            public CompletionStage<ToolResult> execute(
                    ToolCallContext context,
                    JsonObject arguments,
                    CancellationToken cancellation,
                    ToolUpdateSink updates) {
                toolEntered.countDown();
                try {
                    if (!releaseTool.await(5, TimeUnit.SECONDS)) {
                        return CompletableFuture.failedFuture(
                                new AssertionError("Steering test tool was not released"));
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return CompletableFuture.failedFuture(interrupted);
                }
                return CompletableFuture.completedFuture(ToolResult.text("step complete"));
            }
        };
        CopyOnWriteArrayList<CompletionRequest> requests = new CopyOnWriteArrayList<>();
        ScriptedMockProvider scripted = new ScriptedMockProvider()
                .enqueueToolCall("tc-step-once", "step_once", JsonObject.empty())
                .enqueueText("after first steering")
                .enqueueText("after second steering");
        ModelProvider countedProvider = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                requests.add(request);
                return scripted.stream(request, cancellation, sink);
            }
        };
        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(ModelRef.mock("m-p1-06-steering-crash"))
                .providerRegistry(new ProviderRegistry().register(countedProvider))
                .tool(stepTool)
                .store(crashStore)
                .clock(clock)
                .executingClaimLease(Duration.ofSeconds(30))
                .autoRecovery(false)
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun<String> run = session.prompt("start steering test");
            assertTrue(toolEntered.await(5, TimeUnit.SECONDS));
            run.steer(UserMessage.text("steering-one"));
            session.steer(run.runId(), UserMessage.text("steering-two"));
            releaseTool.countDown();
            assertTrue(crashInjected.await(5, TimeUnit.SECONDS));

            RunCheckpoint afterCrash = backing.findCheckpoint(run.runKey()).orElseThrow();
            assertEquals(ExecutionPhase.CALL_MODEL, afterCrash.phase());
            assertEquals(1, afterCrash.queues().steering().size());
            assertTrue(containsUserTextInMessage(afterCrash.queues().steering().getFirst(), "steering-one"));
            assertEquals(1, requests.size(), "The selected turn must not have reached the model before recovery");

            nowRef.set(T0.plusSeconds(60));
            RunRecoveryScanner.ScanResult scan = runtime.recoveryScanner().scanOnce();
            assertEquals(1, scan.claimedRuns());
            AgentResult<String> result = run.result().toCompletableFuture().get(10, TimeUnit.SECONDS);
            assertEquals(RunState.COMPLETED, result.state());
            assertEquals(3, requests.size());
            assertTrue(containsUserText(requests.get(1), "steering-one"));
            assertFalse(containsUserText(requests.get(1), "steering-two"));
            assertTrue(containsUserText(requests.get(2), "steering-two"));
        } finally {
            releaseTool.countDown();
        }
    }

    /** P1-06: commands addressed to a completed run are rejected and cannot flow into the next run. */
    @Test
    void completedRunRejectsScopedSteeringAndFollowUpWithoutLeakingToNextRun() throws Exception {
        CopyOnWriteArrayList<CompletionRequest> requests = new CopyOnWriteArrayList<>();
        ScriptedMockProvider scripted = new ScriptedMockProvider()
                .enqueueText("run a complete")
                .enqueueText("run b complete");
        ModelProvider countedProvider = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                requests.add(request);
                return scripted.stream(request, cancellation, sink);
            }
        };
        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(ModelRef.mock("m-p1-06-command-boundary"))
                .providerRegistry(new ProviderRegistry().register(countedProvider))
                .autoRecovery(false)
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun<String> runA = session.prompt("run a");
            assertEquals(RunState.COMPLETED, runA.result().toCompletableFuture().get(5, TimeUnit.SECONDS).state());
            assertThrows(
                    SessionConflictException.class,
                    () -> session.steer(runA.runId(), UserMessage.text("late steering")));
            assertThrows(
                    SessionConflictException.class,
                    () -> session.followUp(runA.runId(), UserMessage.text("late follow-up")));

            AgentRun<String> runB = session.prompt("run b");
            assertEquals(RunState.COMPLETED, runB.result().toCompletableFuture().get(5, TimeUnit.SECONDS).state());
            assertEquals(2, requests.size());
            assertFalse(containsUserText(requests.get(1), "late steering"));
            assertFalse(containsUserText(requests.get(1), "late follow-up"));
        }
    }

    @Test
    void p1r1MissingRecordOnExecutionFailureFailsWithC0409InsteadOfFabricatingFailed() throws Exception {
        Clock clock = Clock.fixed(T0, ZoneOffset.UTC);
        InMemoryAgentStore backing = new InMemoryAgentStore(clock);
        AtomicBoolean hideRuns = new AtomicBoolean();
        AgentStore hidingStore = (AgentStore) Proxy.newProxyInstance(
                AgentStore.class.getClassLoader(),
                new Class<?>[] {AgentStore.class},
                (proxy, method, args) -> {
                    if ("findRun".equals(method.getName()) && hideRuns.get()) {
                        return Optional.empty();
                    }
                    if ("commit".equals(method.getName())
                            && args != null
                            && args.length == 1
                            && args[0] instanceof RunCommit.FinishRun) {
                        hideRuns.set(true);
                        throw new IllegalStateException("unexpected escape during finish");
                    }
                    try {
                        return method.invoke(backing, args);
                    } catch (InvocationTargetException wrapped) {
                        throw wrapped.getCause();
                    }
                });
        ModelRef model = ModelRef.mock("m-p1r1-miss");
        ModelProvider failingProvider = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                throw new IllegalStateException("trigger finish commit");
            }
        };
        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(model)
                .providerRegistry(new ProviderRegistry().register(failingProvider))
                .store(hidingStore)
                .clock(clock)
                .autoRecovery(false)
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun<String> run = session.prompt("boom");
            ExecutionException thrown = assertThrows(
                    ExecutionException.class,
                    () -> run.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
            JaException ja = assertInstanceOf(JaException.class, thrown.getCause());
            assertEquals(JaErrorCode.RUN_ADMISSION_OUTCOME_UNKNOWN, ja.errorCode());
            assertFalse(run.state().isTerminal());
        }
    }

    @Test
    void p1r3QueuedChildOnRuntimeCloseFailsWithC0409AndNoPrematureSubRunEnded() throws Exception {
        ModelRef model = ModelRef.mock("m-p1r3");
        CountDownLatch parentEntered = new CountDownLatch(1);
        CountDownLatch releaseParent = new CountDownLatch(1);
        List<AgentEvent> observedEvents = new CopyOnWriteArrayList<>();

        AgentTool blockTool = new AgentTool() {
            @Override
            public ToolDefinition definition() {
                return new ToolDefinition(
                        "block_sole", "Blocks sole permit", JsonObject.builder().put("type", "object").build());
            }

            @Override
            public CompletionStage<ToolResult> execute(
                    ToolCallContext context,
                    JsonObject arguments,
                    CancellationToken cancellation,
                    ToolUpdateSink updates) {
                parentEntered.countDown();
                try {
                    releaseParent.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                return CompletableFuture.completedFuture(ToolResult.text("unblocked"));
            }
        };
        ModelProvider provider = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                boolean hasToolResult = request.messages().stream()
                        .anyMatch(ToolResultMessage.class::isInstance);
                MockModelProvider step = new MockModelProvider();
                if (hasToolResult) {
                    step.enqueueText("parent-done");
                } else {
                    step.enqueueToolCall("call-b", "block_sole", JsonObject.builder().build());
                }
                return step.stream(request, cancellation, sink);
            }
        };
        AgentMiddleware observer = new AgentMiddleware() {
            @Override
            public Optional<EventSubscriber<AgentEvent>> observeRun(RunKey runKey) {
                return Optional.of(event -> observedEvents.add(event.event()));
            }
        };

        InMemoryAgentStore store = new InMemoryAgentStore();
        AgentRuntime runtime = AgentRuntime.builder()
                .model(model)
                .providerRegistry(new ProviderRegistry().register(provider))
                .store(store)
                .tool(blockTool)
                .middleware(observer)
                .admissionPolicy(new ExecutionAdmissionPolicy(1, 1, 4, 4, Duration.ofSeconds(5)))
                .autoRecovery(false)
                .build();
        try {
            AgentSession session = runtime.openSession();
            AgentRun<String> parent = session.prompt("go");
            assertTrue(parentEntered.await(5, TimeUnit.SECONDS));

            ChildRunHandle<String> child =
                    session.spawnChild(parent.runId(), ChildRunRequest.of("queued-child"));
            runtime.close(Duration.ofMillis(200));

            ExecutionException thrown = assertThrows(
                    ExecutionException.class,
                    () -> child.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
            JaException ja = assertInstanceOf(JaException.class, thrown.getCause());
            assertEquals(JaErrorCode.RUN_ADMISSION_OUTCOME_UNKNOWN, ja.errorCode());
            assertTrue(
                    observedEvents.stream().noneMatch(AgentEvent.SubRunEnded.class::isInstance),
                    "Unresolved queued child must not emit SubRunEnded");
            StoredRun storedChild = store.findRun(child.childRunKey()).orElseThrow();
            assertEquals(RunState.ACCEPTED, storedChild.state());
        } finally {
            releaseParent.countDown();
            runtime.close(Duration.ofMillis(200));
        }
    }

    @Test
    void p1r4DrainRejectsSpawnChildAndShutdownPreservesSuspendedChild() throws Exception {
        // (a) spawnChild after drain() fails immediately with zero child records persisted.
        InMemoryAgentStore storeA = new InMemoryAgentStore();
        ModelRef model = ModelRef.mock("m-p1r4");
        AgentRuntime runtimeA = AgentRuntime.builder()
                .model(model)
                .providerRegistry(new ProviderRegistry().register(new ScriptedMockProvider().enqueueText("ok")))
                .store(storeA)
                .autoRecovery(false)
                .build();
        try {
            AgentSession session = runtimeA.openSession();
            AgentRun<String> parent = session.prompt("start");
            assertEquals(
                    RunState.COMPLETED,
                    parent.result().toCompletableFuture().get(5, TimeUnit.SECONDS).state());
            assertTrue(runtimeA.drain(Duration.ofSeconds(1)).drained());
            JaException rejected = assertThrows(
                    JaException.class,
                    () -> session.spawnChild(parent.runId(), ChildRunRequest.of("after-drain")));
            assertEquals(JaErrorCode.EXECUTION_REJECTED, rejected.errorCode());
            assertTrue(storeA.findChildren(parent.runKey()).isEmpty());
        } finally {
            runtimeA.close(Duration.ofMillis(200));
        }

        // (b) shutdown with active parent + SUSPENDED child preserves recoverable durable state.
        InMemoryAgentStore storeB = new InMemoryAgentStore();
        CountDownLatch parentBlocked = new CountDownLatch(1);
        CountDownLatch releaseParent = new CountDownLatch(1);
        AgentTool approveTool = new AgentTool() {
            @Override
            public ToolDefinition definition() {
                return new ToolDefinition(
                        "child_approve", "Needs approval", JsonObject.builder().put("type", "object").build());
            }

            @Override
            public ToolFlags flags() {
                return ToolFlags.builder().requiresApproval(true).replayPolicy(ReplayPolicy.SAFE).build();
            }

            @Override
            public CompletionStage<ToolResult> execute(
                    ToolCallContext context,
                    JsonObject arguments,
                    CancellationToken cancellation,
                    ToolUpdateSink updates) {
                return CompletableFuture.completedFuture(ToolResult.text("approved"));
            }
        };
        AgentTool holdTool = new AgentTool() {
            @Override
            public ToolDefinition definition() {
                return new ToolDefinition(
                        "hold_parent", "Holds parent", JsonObject.builder().put("type", "object").build());
            }

            @Override
            public CompletionStage<ToolResult> execute(
                    ToolCallContext context,
                    JsonObject arguments,
                    CancellationToken cancellation,
                    ToolUpdateSink updates) {
                parentBlocked.countDown();
                try {
                    releaseParent.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                return CompletableFuture.completedFuture(ToolResult.text("done"));
            }
        };
        ModelProvider provider = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                String joined = request.messages().stream()
                        .filter(UserMessage.class::isInstance)
                        .map(Object::toString)
                        .reduce("", String::concat);
                MockModelProvider step = new MockModelProvider();
                if (joined.contains("child-task")) {
                    step.enqueueToolCall("tc-ch", "child_approve", JsonObject.builder().build());
                } else {
                    step.enqueueToolCall("tc-pa", "hold_parent", JsonObject.builder().build());
                }
                return step.stream(request, cancellation, sink);
            }
        };
        AgentRuntime runtimeB = AgentRuntime.builder()
                .model(model)
                .providerRegistry(new ProviderRegistry().register(provider))
                .store(storeB)
                .tool(approveTool)
                .tool(holdTool)
                .admissionPolicy(new ExecutionAdmissionPolicy(4, 4, 4, 4, Duration.ofSeconds(5)))
                .autoRecovery(false)
                .build();
        try {
            AgentSession session = runtimeB.openSession();
            AgentRun<String> parent = session.prompt("parent-task");
            assertTrue(parentBlocked.await(5, TimeUnit.SECONDS));

            ChildRunHandle<String> child =
                    session.spawnChild(parent.runId(), ChildRunRequest.of("child-task"));
            long deadline = System.currentTimeMillis() + 5_000L;
            while (System.currentTimeMillis() < deadline) {
                StoredRun sc = storeB.findRun(child.childRunKey()).orElse(null);
                if (sc != null && sc.state() == RunState.SUSPENDED) {
                    break;
                }
                Thread.sleep(10);
            }
            assertEquals(RunState.SUSPENDED, storeB.findRun(child.childRunKey()).orElseThrow().state());

            runtimeB.close(Duration.ofMillis(300));
            assertEquals(RunState.SUSPENDED, storeB.findRun(child.childRunKey()).orElseThrow().state());
            assertFalse(
                    storeB.findRun(parent.runKey()).orElseThrow().state() == RunState.CANCELLED,
                    "Shutdown must not durably cancel active parent");
        } finally {
            releaseParent.countDown();
            runtimeB.close(Duration.ofMillis(200));
        }
    }

    @Test
    void p1r7ManualCompactEnforcesRequirePricingAndPersistsActualAccounting() {
        ModelRef mainModel = ModelRef.mock("m-main");
        ModelRef summaryModel = ModelRef.mock("m-summary");
        AtomicInteger providerCalls = new AtomicInteger();
        ModelProvider summaryProvider = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                providerCalls.incrementAndGet();
                return new MockModelProvider()
                        .enqueueText("## Goal\nShort.")
                        .enqueueUsage(new Usage(120L, 40L, 0L, 0L, 0L, 160L))
                        .stream(request, cancellation, sink);
            }
        };
        ContextPolicy policy = new ContextPolicy(
                new ContextBudget(2_000, 200, 0.80, 1),
                true,
                100,
                100,
                0.55,
                100,
                128,
                4,
                true,
                true,
                1);
        DefaultCompactionStrategy strategy = new DefaultCompactionStrategy(
                new DefaultTokenEstimator(),
                new ModelSummaryGenerator(summaryProvider, summaryModel, ThinkingLevel.OFF));

        // Missing pricing under REQUIRE_PRICING -> BUDGET_EXCEEDED with zero provider calls.
        InMemoryAgentStore storeNoPrice = new InMemoryAgentStore(Clock.fixed(T0, ZoneOffset.UTC));
        SessionKey sk1 = new SessionKey("t1", "u1", "s-compact-noprice");
        seedCompactionHistory(storeNoPrice, sk1);
        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(mainModel)
                .providerRegistry(new ProviderRegistry().register(new ScriptedMockProvider()))
                .store(storeNoPrice)
                .compaction(policy, strategy)
                .costPolicy(CostPolicy.REQUIRE_PRICING)
                .costEstimator(CostEstimator.none())
                .clock(Clock.fixed(T0, ZoneOffset.UTC))
                .autoRecovery(false)
                .build()) {
            AgentSession session = runtime.getSession(sk1);
            JaException exceeded = assertThrows(
                    JaException.class, () -> session.compact(CompactionRequest.manual()));
            assertEquals(JaErrorCode.BUDGET_EXCEEDED, exceeded.errorCode());
            assertEquals(0, providerCalls.get());
        }

        // Valid pricing -> persists actual summary-model tokens, call count, and cost.
        InMemoryAgentStore storePriced = new InMemoryAgentStore(Clock.fixed(T0, ZoneOffset.UTC));
        SessionKey sk2 = new SessionKey("t1", "u1", "s-compact-priced");
        seedCompactionHistory(storePriced, sk2);
        CostEstimator estimator = (m, u) -> summaryModel.equals(m)
                ? Optional.of(new MoneyAmount(new BigDecimal("0.0123"), "USD"))
                : Optional.empty();
        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(mainModel)
                .providerRegistry(new ProviderRegistry().register(new ScriptedMockProvider()))
                .store(storePriced)
                .compaction(policy, strategy)
                .costPolicy(CostPolicy.REQUIRE_PRICING)
                .costEstimator(estimator)
                .clock(Clock.fixed(T0, ZoneOffset.UTC))
                .autoRecovery(false)
                .build()) {
            AgentSession session = runtime.getSession(sk2);
            CompactionOutcome outcome = session.compact(CompactionRequest.manual());
            assertTrue(outcome.isApplied());
            assertEquals(1, providerCalls.get());
            List<StoredRun> runs = storePriced.listRuns(sk2);
            assertEquals(1, runs.size());
            RunAccounting accounting = runs.getFirst().accounting();
            assertEquals(1, accounting.modelCalls());
            assertEquals(120L, accounting.consumedUsage().inputTokens());
            assertEquals(40L, accounting.consumedUsage().outputTokens());
            assertNotNull(accounting.estimatedCost());
            assertEquals(0, new BigDecimal("0.0123").compareTo(accounting.estimatedCost().amount()));
        }
    }

    @Test
    void p101SharedChildAdmissionGuardRejectsSubRunExecutorAndDelegateToolDuringDrain()
            throws Exception {
        ModelRef model = ModelRef.mock("m-p101");
        InMemoryAgentStore store = new InMemoryAgentStore(Clock.fixed(T0, ZoneOffset.UTC));
        ProviderRegistry registry = new ProviderRegistry()
                .register(new ScriptedMockProvider().enqueueText("parent-done"));
        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(model)
                .providerRegistry(registry)
                .store(store)
                .subRunPolicy(SubRunPolicy.defaults())
                .enableSubtaskTool(true)
                .autoRecovery(false)
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun<String> parent = session.prompt("start-parent");
            assertEquals(
                    RunState.COMPLETED,
                    parent.result().toCompletableFuture().get(5, TimeUnit.SECONDS).state());
            StoredRun parentStored = store.findRun(parent.runKey()).orElseThrow();

            DrainResult drained = runtime.drain(Duration.ofSeconds(1));
            assertTrue(drained.drained());
            assertEquals(RuntimeState.DRAINING, runtime.state());

            JaException rejected = assertThrows(
                    JaException.class,
                    () -> runtime.subRunExecutor().spawn(
                            parent.runKey(),
                            parentStored.profile(),
                            0,
                            ChildRunRequest.of("blocked-child"),
                            CancellationToken.none()));
            assertEquals(JaErrorCode.EXECUTION_REJECTED, rejected.errorCode());
            assertTrue(store.findChildren(parent.runKey()).isEmpty());

            AgentTool delegateTool = runtime.baseTools()
                    .find(DelegateSubtaskTool.TOOL_NAME)
                    .orElseThrow();
            ToolCallContext callCtx = new ToolCallContext(
                    parent.runKey().sessionKey(),
                    parent.runKey(),
                    "tc-del-1",
                    "ek-del-1",
                    0,
                    CancellationToken.none(),
                    ToolUpdateSink.noop());
            ToolResult toolResult = delegateTool.execute(
                            callCtx,
                            JsonObject.builder().put("task", "blocked-via-tool").build(),
                            CancellationToken.none(),
                            ToolUpdateSink.noop())
                    .toCompletableFuture()
                    .get(5, TimeUnit.SECONDS);
            assertTrue(toolResult.isError());
            assertTrue(store.findChildren(parent.runKey()).isEmpty());
        }
    }

    @Test
    void p102OperatorConfirmedOutcomeUnknownRoutesThroughToolOutputProjector() throws Exception {
        String privateMarker = "SECRET-RECEIPT-998877";
        String safeProjected = "{\"status\":\"confirmed\",\"redacted\":true}";
        ModelRef model = ModelRef.mock("m-p102");
        InMemoryAgentStore store = new InMemoryAgentStore(Clock.fixed(T0, ZoneOffset.UTC));
        AtomicReference<String> resumedModelPayload = new AtomicReference<>();
        ModelProvider provider = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                StringBuilder joined = new StringBuilder();
                for (io.github.kongweiguang.ja.ai.model.Message message : request.messages()) {
                    if (message instanceof ToolResultMessage toolMsg) {
                        joined.append(toolMsg.content());
                    }
                }
                resumedModelPayload.set(joined.toString());
                return new MockModelProvider()
                        .enqueueText("reconciled-done")
                        .stream(request, cancellation, sink);
            }
        };
        AgentTool chargeTool = new AgentTool() {
            @Override
            public ToolDefinition definition() {
                return new ToolDefinition(
                        "charge_card", "Charges card", JsonObject.builder().put("type", "object").build());
            }

            @Override
            public ToolFlags flags() {
                return ToolFlags.builder().replayPolicy(ReplayPolicy.NEVER).build();
            }

            @Override
            public CompletionStage<ToolResult> execute(
                    ToolCallContext context,
                    JsonObject arguments,
                    CancellationToken cancellation,
                    ToolUpdateSink updates) {
                return CompletableFuture.completedFuture(ToolResult.text("should-not-run"));
            }
        };
        ToolOutputProjector projector = (ctx, tool, raw) -> ToolResult.text(safeProjected);
        SessionKey sessionKey = new SessionKey("t1", "u1", "s-p102");
        store.create(sessionKey, "p102", Map.of());
        RunKey runKey = RunKey.of(sessionKey, "r-p102");
        RunProfile profile = RunProfile.defaults("p", model);
        RunProfileSnapshot snapshot = RunProfileSnapshot.fromProfile(
                profile, "1.0", RunFingerprints.profile(profile), sessionKey);
        ExecutionFence fence = new ExecutionFence("rt-p102", 0L, T0.plusSeconds(60));
        AssistantMessage assistantCall = new AssistantMessage(
                List.of(new io.github.kongweiguang.ja.ai.model.ToolCall(
                        "tc-charge", "charge_card", JsonObject.builder().build(), null, null)),
                model.api(),
                model.provider(),
                model.model(),
                "resp-charge",
                Usage.ZERO,
                StopReason.TOOL_USE,
                null,
                T0,
                Duration.ZERO);
        SessionEntry userEntry = new SessionEntry(
                "e-user", sessionKey.sessionId(), null, 1L, EntryType.MESSAGE,
                MessageCodec.toJson(UserMessage.text("charge")), T0);
        SessionEntry assistantEntry = new SessionEntry(
                "e-asst", sessionKey.sessionId(), "e-user", 2L, EntryType.MESSAGE,
                MessageCodec.toJson(assistantCall), T0);
        StoredRun initial = new StoredRun(
                runKey, RunState.RUNNING, ExecutionPhase.PREPARE_TOOLS, 0L, fence,
                "e-user", null, snapshot, RunAccounting.ZERO, null, null, null, null, 0,
                null, null, null, T0, T0, null);
        RunCheckpoint cp0 = new RunCheckpoint(
                runKey, 0L, ExecutionPhase.PREPARE_TOOLS, 0, "e-asst", "e-asst", null, snapshot,
                TurnSnapshot.initial(0), RunAccounting.ZERO, OutputProgress.none(), PendingQueues.empty());
        store.start(new StartRunCommand(
                sessionKey, 0L, null, EntryBatch.of(List.of(userEntry, assistantEntry)),
                initial, cp0, "op-p102", "fp-p102", fence, List.of()));
        String batchId = "b-p102";
        String fingerprint = io.github.kongweiguang.ja.agent.execution.internal.ToolBatchPreflight
                .computeToolFingerprint(chargeTool, ApprovalPolicy.defaults());
        ToolIntent prepared = new ToolIntent(
                runKey, batchId, 0, "tc-charge", "charge_card",
                JsonObject.builder().build(), fingerprint, ReplayPolicy.NEVER,
                "ek-charge-1", ToolIntentState.PREPARED, 0, 0L, null, null, null, T0, ToolOrigin.local());
        RunCheckpoint cp1 = new RunCheckpoint(
                runKey, 1L, ExecutionPhase.EXECUTE_TOOLS, 0, "e-asst", "e-asst", batchId, snapshot,
                TurnSnapshot.initial(0), RunAccounting.ZERO, OutputProgress.none(), PendingQueues.empty());
        CommitResult prepCommit = store.commit(new RunCommit.PrepareToolBatch(
                runKey, 0L, "e-asst", fence, EntryBatch.of(List.of()),
                List.of(prepared), null, RunState.RUNNING, ExecutionPhase.EXECUTE_TOOLS,
                cp1, List.of()));
        CommitResult runCommit = store.commit(new RunCommit.CommitToolIntentResult(
                runKey, prepCommit.run().revision(), "e-asst", fence,
                batchId, 0, ToolIntentState.RUNNING, null, List.of()));
        CommitResult unkIntentCommit = store.commit(new RunCommit.CommitToolIntentResult(
                runKey, runCommit.run().revision(), "e-asst", fence,
                batchId, 0, ToolIntentState.OUTCOME_UNKNOWN, null, List.of()));
        RunCheckpoint cpUnk = new RunCheckpoint(
                runKey, unkIntentCommit.run().revision() + 1L, ExecutionPhase.EXECUTE_TOOLS,
                0, "e-asst", "e-asst", batchId, snapshot,
                TurnSnapshot.initial(0), RunAccounting.ZERO, OutputProgress.none(), PendingQueues.empty());
        CommitResult parked = store.commit(new RunCommit.AdvancePhase(
                runKey, unkIntentCommit.run().revision(), "e-asst", fence,
                ExecutionPhase.EXECUTE_TOOLS, RunState.OUTCOME_UNKNOWN, cpUnk, List.of()));

        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(model)
                .profile(profile)
                .defaultProfile(profile.id())
                .providerRegistry(new ProviderRegistry().register(provider))
                .store(store)
                .tool(chargeTool)
                .toolOutputProjector(projector)
                .clock(Clock.fixed(T0, ZoneOffset.UTC))
                .autoRecovery(false)
                .build()) {
            AgentSession session = runtime.getSession(sessionKey);
            session.resolveUnknownOutcome(new OutcomeResolutionRequest(
                    runKey,
                    batchId,
                    0,
                    parked.run().revision(),
                    OutcomeDisposition.CONFIRM_SUCCEEDED,
                    "operator-1",
                    "Bank receipt confirmed",
                    "op-res-p102",
                    ToolResult.text(privateMarker)));
            AgentRun<?> handle = session.findRun(runKey.runId()).orElseThrow();
            AgentResult<?> result = handle.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(RunState.COMPLETED, result.state());

            ToolIntent resolvedIntent = store.findIntents(runKey, batchId).getFirst();
            assertEquals(privateMarker, resolvedIntent.result().text());
            assertNotNull(resolvedIntent.projectedResult());
            assertEquals(safeProjected, resolvedIntent.projectedResult().text());

            String seenByModel = resumedModelPayload.get();
            assertNotNull(seenByModel);
            assertTrue(seenByModel.contains("redacted"), "Projected output should reach model");
            assertFalse(
                    seenByModel.contains(privateMarker),
                    "Raw private receipt must never reach resumed model request");
        }
    }

    @Test
    void p103ShutdownAndMissingRecordReconciliationSettleAllLocalFutures() throws Exception {
        ModelRef model = ModelRef.mock("m-p103");
        InMemoryAgentStore backing = new InMemoryAgentStore(Clock.fixed(T0, ZoneOffset.UTC));
        AtomicBoolean hideFromStore = new AtomicBoolean();
        AgentStore store = (AgentStore) Proxy.newProxyInstance(
                AgentStore.class.getClassLoader(),
                new Class<?>[] {AgentStore.class},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if (hideFromStore.get() && "findRunStatuses".equals(name)) {
                        return Map.of();
                    }
                    if (hideFromStore.get() && "findRun".equals(name)) {
                        return Optional.empty();
                    }
                    try {
                        return method.invoke(backing, args);
                    } catch (InvocationTargetException error) {
                        throw error.getCause();
                    }
                });
        AgentTool approveTool = new AgentTool() {
            @Override
            public ToolDefinition definition() {
                return new ToolDefinition(
                        "approve_p103", "Approval", JsonObject.builder().put("type", "object").build());
            }

            @Override
            public ToolFlags flags() {
                return ToolFlags.builder().requiresApproval(true).build();
            }

            @Override
            public CompletionStage<ToolResult> execute(
                    ToolCallContext context,
                    JsonObject arguments,
                    CancellationToken cancellation,
                    ToolUpdateSink updates) {
                return CompletableFuture.completedFuture(ToolResult.text("ok"));
            }
        };
        ModelProvider provider = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                return new MockModelProvider()
                        .enqueueToolCall("tc-a103", "approve_p103", JsonObject.builder().build())
                        .stream(request, cancellation, sink);
            }
        };

        // Part A: shutdown settles suspended run, replay handle, findRun handle, and suspended child with C0409.
        AgentRuntime runtimeA = AgentRuntime.builder()
                .model(model)
                .providerRegistry(new ProviderRegistry().register(provider))
                .store(backing)
                .tool(approveTool)
                .admissionPolicy(new ExecutionAdmissionPolicy(4, 4, 4, 4, Duration.ofSeconds(5)))
                .autoRecovery(false)
                .build();
        AgentRun<?> parent;
        AgentRun<?> replay;
        AgentRun<?> found;
        ChildRunHandle<String> child;
        try {
            AgentSession session = runtimeA.openSession();
            parent = session.start(RunRequest.builder()
                    .text("parent-p103")
                    .operationKey("op-p103")
                    .build());
            waitForState(backing, parent.runKey(), RunState.SUSPENDED);
            replay = session.start(RunRequest.builder()
                    .text("parent-p103")
                    .operationKey("op-p103")
                    .build());
            found = session.findRun(parent.runId()).orElseThrow();
            child = session.spawnChild(parent.runId(), ChildRunRequest.of("child-p103"));
            waitForState(backing, child.childRunKey(), RunState.SUSPENDED);
            runtimeA.close(Duration.ofMillis(300));
        } finally {
            runtimeA.close(Duration.ofMillis(100));
        }
        assertFailsWithCode(parent.result(), JaErrorCode.RUN_ADMISSION_OUTCOME_UNKNOWN);
        assertFailsWithCode(replay.result(), JaErrorCode.RUN_ADMISSION_OUTCOME_UNKNOWN);
        assertFailsWithCode(found.result(), JaErrorCode.RUN_ADMISSION_OUTCOME_UNKNOWN);
        assertFailsWithCode(child.result(), JaErrorCode.RUN_ADMISSION_OUTCOME_UNKNOWN);
        assertEquals(RunState.SUSPENDED, backing.findRun(parent.runKey()).orElseThrow().state());
        assertEquals(RunState.SUSPENDED, backing.findRun(child.childRunKey()).orElseThrow().state());

        // Part B: missing-record reconciliation settles handle with C0409 and frees session.
        try (AgentRuntime runtimeB = AgentRuntime.builder()
                .model(model)
                .providerRegistry(new ProviderRegistry().register(provider))
                .store(store)
                .tool(approveTool)
                .autoRecovery(false)
                .build()) {
            AgentSession sessionB = runtimeB.openSession();
            AgentRun<String> missingRun = sessionB.prompt("will-vanish");
            waitForState(backing, missingRun.runKey(), RunState.SUSPENDED);
            hideFromStore.set(true);
            sessionB.reconcileLocalHandles();
            assertFailsWithCode(missingRun.result(), JaErrorCode.RUN_ADMISSION_OUTCOME_UNKNOWN);
            assertTrue(sessionB.isIdle());
        }
    }

    @Test
    void p104ChildFailureResolvesAuthoritativelyAcrossMissingAndCompletedDurableStates()
            throws Exception {
        InMemoryAgentStore store = new InMemoryAgentStore(Clock.fixed(T0, ZoneOffset.UTC));
        SessionKey parentKey = new SessionKey("t1", "u1", "p-p104");
        store.create(parentKey, "parent", Map.of());
        ModelRef model = ModelRef.mock("m-p104");
        RunProfile profile = RunProfile.defaults("p", model);
        RunProfileSnapshot parentSnapshot = RunProfileSnapshot.fromProfile(
                profile, "1.0", RunFingerprints.profile(profile), parentKey);
        RunKey parentRunKey = RunKey.of(parentKey, "rp-p104");
        SessionSnapshot parentHeader = store.find(parentKey).orElseThrow();
        ExecutionFence parentFence = new ExecutionFence("rt-1", 1L, T0.plusSeconds(300));
        StoredRun parentRun = new StoredRun(
                parentRunKey, RunState.RUNNING, ExecutionPhase.EXECUTE_TOOLS, 0L, parentFence,
                null, null, parentSnapshot, RunAccounting.ZERO, null, null,
                null, null, 0, null, null, null, T0, T0, null);
        RunCheckpoint parentCp = new RunCheckpoint(
                parentRunKey, 0L, ExecutionPhase.EXECUTE_TOOLS, 0, parentHeader.tipEntryId(),
                null, null, parentSnapshot, TurnSnapshot.initial(0), RunAccounting.ZERO,
                OutputProgress.none(), PendingQueues.empty());
        store.start(new StartRunCommand(
                parentKey, parentHeader.version(), parentHeader.tipEntryId(),
                EntryBatch.of(List.of()), parentRun, parentCp,
                "op-parent-p104", "fp-parent-p104", parentFence, List.of()));

        // Case 1: missing durable child record -> C0409 and NO SubRunEnded event.
        AtomicInteger endedCountMissing = new AtomicInteger();
        DefaultSubRunExecutor.SubRunRuntimeAdapter missingAdapter =
                new DefaultSubRunExecutor.SubRunRuntimeAdapter() {
                    @Override
                    public Optional<RunProfile> resolveProfile(String profileId) {
                        return Optional.of(profile);
                    }

                    @Override
                    public <T> CompletionStage<ChildRunResult<T>> startChildSessionRun(
                            ChildRunAdmission admission,
                            UserMessage taskMessage,
                            RunProfileSnapshot effectiveProfile,
                            OutputContract<T> output,
                            CancellationTokenSource childCancellation) {
                        return CompletableFuture.failedFuture(new RuntimeException("child vanished"));
                    }

                    @Override
                    public Optional<StoredRun> findRun(RunKey runKey) {
                        return Optional.empty();
                    }

                    @Override
                    public <T> AgentResult<T> resolveTerminalRun(
                            StoredRun stored, OutputContract<T> output) {
                        return new StoredRunResultResolver(store, id -> Optional.empty())
                                .resolve(stored, output);
                    }

                    @Override
                    public void onChildRunEnded(
                            RunKey parent, RunKey child, RunState terminalState, String errorCode) {
                        endedCountMissing.incrementAndGet();
                    }

                    @Override
                    public void abortRun(RunKey runKey, String reason) {
                        // No-op in unit fixture.
                    }
                };
        AgentStore missingBacking = (AgentStore) Proxy.newProxyInstance(
                AgentStore.class.getClassLoader(),
                new Class<?>[] {AgentStore.class},
                (proxy, method, args) -> {
                    if ("findRun".equals(method.getName())
                            && args != null
                            && args.length == 1
                            && args[0] instanceof RunKey rk
                            && !rk.equals(parentRunKey)) {
                        return Optional.empty();
                    }
                    try {
                        return method.invoke(store, args);
                    } catch (InvocationTargetException error) {
                        throw error.getCause();
                    }
                });
        DefaultSubRunExecutor missingExecutor = new DefaultSubRunExecutor(
                missingBacking, missingBacking, missingAdapter,
                Clock.fixed(T0, ZoneOffset.UTC), "rt-1", Duration.ofMinutes(1));
        ChildRunHandle<String> missingHandle = missingExecutor.spawn(
                parentRunKey, parentSnapshot, 0, ChildRunRequest.of("gone"), CancellationToken.none());
        assertFailsWithCode(missingHandle.result(), JaErrorCode.RUN_ADMISSION_OUTCOME_UNKNOWN);
        assertEquals(0, endedCountMissing.get());

        // Case 2: dispatch failure racing with peer COMPLETED -> restores real COMPLETED result and emits SubRunEnded.
        List<RunState> endedStates = new CopyOnWriteArrayList<>();
        DefaultSubRunExecutor.SubRunRuntimeAdapter completedAdapter =
                new DefaultSubRunExecutor.SubRunRuntimeAdapter() {
                    @Override
                    public Optional<RunProfile> resolveProfile(String profileId) {
                        return Optional.of(profile);
                    }

                    @Override
                    public <T> CompletionStage<ChildRunResult<T>> startChildSessionRun(
                            ChildRunAdmission admission,
                            UserMessage taskMessage,
                            RunProfileSnapshot effectiveProfile,
                            OutputContract<T> output,
                            CancellationTokenSource childCancellation) {
                        StoredRun child = admission.initialRun();
                        SessionSnapshot childHeader = store.find(child.sessionKey()).orElseThrow();
                        AssistantMessage doneMsg = new AssistantMessage(
                                List.of(TextContent.of("peer-done")),
                                model.api(),
                                model.provider(),
                                model.model(),
                                "resp-done",
                                Usage.ZERO,
                                StopReason.STOP,
                                null,
                                T0,
                                Duration.ZERO);
                        SessionEntry finalEntry = new SessionEntry(
                                "e-done", child.sessionId(), childHeader.tipEntryId(),
                                childHeader.version() + 1L, EntryType.MESSAGE,
                                MessageCodec.toJson(doneMsg), T0);
                        StoredRun running = store.commit(new RunCommit.AdvancePhase(
                                child.key(), child.revision(), childHeader.tipEntryId(), admission.fence(),
                                ExecutionPhase.FINALIZE_RUN, RunState.RUNNING,
                                new RunCheckpoint(
                                        child.key(), child.revision() + 1L, ExecutionPhase.FINALIZE_RUN,
                                        0, childHeader.tipEntryId(), null, null, child.profile(),
                                        TurnSnapshot.initial(0), RunAccounting.ZERO,
                                        OutputProgress.none(), PendingQueues.empty()),
                                List.of())).run();
                        StoredRun completed = new StoredRun(
                                child.key(), RunState.COMPLETED, ExecutionPhase.FINALIZE_RUN,
                                running.revision() + 1L, null, finalEntry.id(), finalEntry.id(),
                                running.profile(), running.accounting(), null, null,
                                running.parentSessionId(), running.parentRunId(), running.subrunDepth(),
                                null, null, null, running.createdAt(), T0, T0);
                        store.commit(new RunCommit.FinishRun(
                                child.key(), running.revision(),
                                childHeader.tipEntryId(),
                                admission.fence(), EntryBatch.single(finalEntry),
                                completed, null, null, null, List.of()));
                        return CompletableFuture.failedFuture(new RuntimeException("dispatch ack lost"));
                    }

                    @Override
                    public Optional<StoredRun> findRun(RunKey runKey) {
                        return store.findRun(runKey);
                    }

                    @Override
                    public <T> AgentResult<T> resolveTerminalRun(StoredRun stored, OutputContract<T> output) {
                        return new StoredRunResultResolver(store, id -> Optional.empty())
                                .resolve(stored, output);
                    }

                    @Override
                    public void onChildRunEnded(
                            RunKey parent, RunKey child, RunState terminalState, String errorCode) {
                        endedStates.add(terminalState);
                    }

                    @Override
                    public void abortRun(RunKey runKey, String reason) {
                        // No-op in unit fixture.
                    }
                };
        DefaultSubRunExecutor completedExecutor = new DefaultSubRunExecutor(
                store, store, completedAdapter,
                Clock.fixed(T0, ZoneOffset.UTC), "rt-1", Duration.ofMinutes(1));
        ChildRunHandle<String> raceHandle = completedExecutor.spawn(
                parentRunKey, parentSnapshot, 0, ChildRunRequest.of("raced"), CancellationToken.none());
        ChildRunResult<String> restored =
                raceHandle.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(RunState.COMPLETED, restored.terminalState());
        assertNull(restored.failure());
        assertEquals(List.of(RunState.COMPLETED), endedStates);
    }

    @Test
    void p106DuplicateHandleRecoveryPublishesExactlyOneLiveTerminalEvent() throws Exception {
        ModelRef model = ModelRef.mock("m-p106");
        InMemoryAgentStore store = new InMemoryAgentStore(Clock.fixed(T0, ZoneOffset.UTC));
        AgentTool approveTool = new AgentTool() {
            @Override
            public ToolDefinition definition() {
                return new ToolDefinition(
                        "approve_p106", "Approval", JsonObject.builder().put("type", "object").build());
            }

            @Override
            public ToolFlags flags() {
                return ToolFlags.builder().requiresApproval(true).build();
            }

            @Override
            public CompletionStage<ToolResult> execute(
                    ToolCallContext context,
                    JsonObject arguments,
                    CancellationToken cancellation,
                    ToolUpdateSink updates) {
                return CompletableFuture.completedFuture(ToolResult.text("approved-ok"));
            }
        };
        ModelProvider provider = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                boolean hasToolResult = request.messages().stream()
                        .anyMatch(ToolResultMessage.class::isInstance);
                MockModelProvider step = new MockModelProvider();
                if (!hasToolResult) {
                    step.enqueueToolCall("tc-a106", "approve_p106", JsonObject.builder().build());
                } else {
                    step.enqueueText("done-p106");
                }
                return step.stream(request, cancellation, sink);
            }
        };

        SessionKey sessionKey;
        RunKey runKey;
        String batchId;
        String itemId;
        long batchRevision;
        AgentRuntime runtimeA = AgentRuntime.builder()
                .model(model)
                .providerRegistry(new ProviderRegistry().register(provider))
                .store(store)
                .tool(approveTool)
                .autoRecovery(false)
                .build();
        try {
            AgentSession sessionA = runtimeA.openSession();
            sessionKey = sessionA.key();
            AgentRun<String> runA = sessionA.prompt("start-p106");
            runKey = runA.runKey();
            waitForState(store, runKey, RunState.SUSPENDED);
            SuspensionBatch batch = store.findOpen(runKey).orElseThrow();
            batchId = batch.batchId();
            itemId = batch.items().getFirst().itemId();
            batchRevision = batch.revision();
            runtimeA.close(Duration.ofMillis(200));
        } finally {
            runtimeA.close(Duration.ofMillis(100));
        }

        List<LiveRunEvent> liveEvents = new CopyOnWriteArrayList<>();
        LiveEventChannel capturingChannel = new LiveEventChannel() {
            @Override
            public void publish(RunKey key, LiveRunEvent event) {
                liveEvents.add(event);
            }

            @Override
            public AutoCloseable subscribe(
                    RunKey key, EventSubscriber<LiveRunEvent> subscriber) {
                return () -> {
                    // No-op test stub.
                };
            }
        };
        try (AgentRuntime runtimeB = AgentRuntime.builder()
                .model(model)
                .providerRegistry(new ProviderRegistry().register(provider))
                .store(store)
                .liveEventChannel(capturingChannel)
                .tool(approveTool)
                .autoRecovery(false)
                .build()) {
            AgentSession sessionB = runtimeB.getSession(sessionKey);
            AgentRun<?> foundHandle = sessionB.findRun(runKey.runId()).orElseThrow();
            sessionB.submitSuspension(
                    runKey.runId(),
                    batchId,
                    new SuspensionSubmission(
                            itemId, batchRevision, "op-ans-p106", "user-1",
                            new ApprovalAnswer(true, "approved")));
            AgentResult<?> resolved =
                    foundHandle.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(RunState.COMPLETED, resolved.state());
            long terminalCount = liveEvents.stream()
                    .filter(ev -> ev.runKey().equals(runKey))
                    .filter(ev -> ev.event() instanceof AgentEvent.RunCompleted
                            || ev.event() instanceof AgentEvent.RunFailed)
                    .count();
            assertEquals(1L, terminalCount, "Expected exactly 1 live terminal event");
        }
    }

    @Test
    void p108GovernedManualCompactionDeadlineAccountingAndIdempotency() throws Exception {
        ModelRef mainModel = ModelRef.mock("m-p108-main");
        ModelRef summaryModel = ModelRef.mock("m-p108-sum");
        ContextPolicy policy = new ContextPolicy(
                new ContextBudget(2_000, 200, 0.80, 1),
                true, 100, 100, 0.55, 100, 128, 4, true, true, 1);

        // Part A: single-token-then-stalled summary actively cancels at deadline -> BUDGET_EXCEEDED.
        CountDownLatch cancelObserved = new CountDownLatch(1);
        ModelProvider stalledProvider = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                DefaultEventStream<AssistantMessageEvent, AssistantMessage> stream =
                        new DefaultEventStream<>();
                Thread.ofVirtual().start(() -> {
                    AssistantMessage partial = new AssistantMessage(
                            List.of(TextContent.of("tok")),
                            summaryModel.api(),
                            summaryModel.provider(),
                            summaryModel.model(),
                            "resp-stall",
                            Usage.ZERO,
                            StopReason.STOP,
                            null,
                            T0,
                            Duration.ZERO);
                    stream.emit(new AssistantMessageEvent.TextDelta(0, "tok", partial));
                    try {
                        while (!cancellation.isCancelled()) {
                            Thread.sleep(5);
                        }
                        cancelObserved.countDown();
                        stream.fail(JaException.cancelled("deadline"));
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        stream.fail(interrupted);
                    }
                });
                return stream;
            }
        };
        InMemoryAgentStore stallStore = new InMemoryAgentStore(Clock.fixed(T0, ZoneOffset.UTC));
        SessionKey stallKey = new SessionKey("t1", "u1", "s-p108-stall");
        seedCompactionHistory(stallStore, stallKey);
        RunProfile stallProfile = RunProfile.builder("stall", mainModel)
                .defaultBudget(RunBudget.builder().maxActiveDuration(Duration.ofMillis(150)).build())
                .build();
        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(mainModel)
                .profile(stallProfile)
                .defaultProfile(stallProfile.id())
                .providerRegistry(new ProviderRegistry().register(new ScriptedMockProvider()))
                .store(stallStore)
                .compaction(policy, new DefaultCompactionStrategy(
                        new DefaultTokenEstimator(),
                        new ModelSummaryGenerator(stalledProvider, summaryModel, ThinkingLevel.OFF)))
                .autoRecovery(false)
                .build()) {
            AgentSession session = runtime.getSession(stallKey);
            JaException exceeded = assertThrows(
                    JaException.class, () -> session.compact(CompactionRequest.manual()));
            assertEquals(JaErrorCode.BUDGET_EXCEEDED, exceeded.errorCode());
            assertTrue(cancelObserved.await(2, TimeUnit.SECONDS));
        }

        // Part B: billable NO_TOKEN_GAIN persists accounting without compaction boundary and replays with 0 calls.
        AtomicInteger noGainCalls = new AtomicInteger();
        String bloatedSummary = "Much longer summary than removed messages. ".repeat(40);
        ModelProvider noGainProvider = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                noGainCalls.incrementAndGet();
                return new MockModelProvider()
                        .enqueueText(bloatedSummary)
                        .enqueueUsage(new Usage(90L, 60L, 0L, 0L, 0L, 150L))
                        .stream(request, cancellation, sink);
            }
        };
        InMemoryAgentStore noGainStore = new InMemoryAgentStore(Clock.fixed(T0, ZoneOffset.UTC));
        SessionKey noGainKey = new SessionKey("t1", "u1", "s-p108-nogain");
        seedCompactionHistory(noGainStore, noGainKey);
        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(mainModel)
                .providerRegistry(new ProviderRegistry().register(new ScriptedMockProvider()))
                .store(noGainStore)
                .compaction(policy, new DefaultCompactionStrategy(
                        new DefaultTokenEstimator(),
                        new ModelSummaryGenerator(noGainProvider, summaryModel, ThinkingLevel.OFF)))
                .clock(Clock.fixed(T0, ZoneOffset.UTC))
                .autoRecovery(false)
                .build()) {
            AgentSession session = runtime.getSession(noGainKey);
            CompactionRequest req = new CompactionRequest(
                    CompactionTrigger.MANUAL, null, "op-compact-nogain");
            CompactionOutcome first = session.compact(req);
            assertEquals(CompactionStatus.SKIPPED, first.status());
            assertEquals(CompactionOutcome.SkipReason.NO_TOKEN_GAIN.name(), first.reason());
            assertEquals(1, noGainCalls.get());
            assertTrue(session.readTree().allEntries().stream()
                    .noneMatch(e -> e.type() == EntryType.COMPACTION));
            List<StoredRun> runs = noGainStore.listRuns(noGainKey);
            assertEquals(1, runs.size());
            assertEquals(1, runs.getFirst().accounting().modelCalls());
            assertEquals(150L, runs.getFirst().accounting().consumedUsage().totalTokens());

            CompactionOutcome replay = session.compact(req);
            assertEquals(CompactionStatus.SKIPPED, replay.status());
            assertEquals(1, noGainCalls.get());
        }

        // Part C: applied compaction idempotent replay (0 extra calls) and conflicting fingerprint rejection.
        AtomicInteger appliedCalls = new AtomicInteger();
        ModelProvider appliedProvider = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                appliedCalls.incrementAndGet();
                return new MockModelProvider()
                        .enqueueText("## Goal\nShort.")
                        .enqueueUsage(new Usage(80L, 20L, 0L, 0L, 0L, 100L))
                        .stream(request, cancellation, sink);
            }
        };
        InMemoryAgentStore appliedStore = new InMemoryAgentStore(Clock.fixed(T0, ZoneOffset.UTC));
        SessionKey appliedKey = new SessionKey("t1", "u1", "s-p108-ok");
        seedCompactionHistory(appliedStore, appliedKey);
        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(mainModel)
                .providerRegistry(new ProviderRegistry().register(new ScriptedMockProvider()))
                .store(appliedStore)
                .compaction(policy, new DefaultCompactionStrategy(
                        new DefaultTokenEstimator(),
                        new ModelSummaryGenerator(appliedProvider, summaryModel, ThinkingLevel.OFF)))
                .clock(Clock.fixed(T0, ZoneOffset.UTC))
                .autoRecovery(false)
                .build()) {
            AgentSession session = runtime.getSession(appliedKey);
            CompactionRequest req = new CompactionRequest(
                    CompactionTrigger.MANUAL, "focus", "op-compact-ok");
            CompactionOutcome first = session.compact(req);
            assertTrue(first.isApplied());
            assertEquals(1, appliedCalls.get());

            CompactionOutcome replay = session.compact(req);
            assertTrue(replay.isApplied());
            assertEquals(first.payload().summary(), replay.payload().summary());
            assertEquals(1, appliedCalls.get());

            CompactionRequest conflicting = new CompactionRequest(
                    CompactionTrigger.MANUAL, "other", "op-compact-ok");
            assertThrows(SessionConflictException.class, () -> session.compact(conflicting));
            assertEquals(1, appliedCalls.get());
        }
    }

    /** Record verifying typed structured child restoration across peer-completion and ack loss. */
    record OrderSummary(String orderId, int totalCents) {
    }

    @Test
    void p1cManualCompactionCrashRecoveryAndReplayFaithfulness() throws Exception {
        ModelRef mainModel = ModelRef.mock("m-p1c-main");
        ModelRef summaryModel = ModelRef.mock("m-p1c-sum");
        ContextPolicy policy = new ContextPolicy(
                new ContextBudget(2_000, 200, 0.80, 1),
                true, 100, 100, 0.55, 100, 128, 4, true, true, 1);

        // Scenario 1: simulated crash immediately after durable StartRunCommand (before FinishRun).
        AtomicReference<Instant> now1 = new AtomicReference<>(T0);
        Clock clock1 = mutableClock(now1);
        InMemoryAgentStore baseStore1 = new InMemoryAgentStore(clock1);
        SessionKey sk1 = new SessionKey("t1", "u1", "s-p1c-start-crash");
        seedCompactionHistory(baseStore1, sk1);
        AgentStore failOnFinishStore1 = (AgentStore) Proxy.newProxyInstance(
                AgentStore.class.getClassLoader(),
                new Class<?>[] { AgentStore.class },
                (proxy, method, args) -> {
                    if ("commit".equals(method.getName())
                            && args != null
                            && args.length == 1
                            && args[0] instanceof RunCommit.FinishRun) {
                        throw new IllegalStateException("simulated crash before FinishRun");
                    }
                    try {
                        return method.invoke(baseStore1, args);
                    } catch (InvocationTargetException wrapped) {
                        throw wrapped.getCause();
                    }
                });
        AtomicInteger calls1 = new AtomicInteger();
        ModelProvider provider1 = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                calls1.incrementAndGet();
                return new MockModelProvider()
                        .enqueueText("## Goal\nShort.")
                        .enqueueUsage(new Usage(80L, 20L, 0L, 0L, 0L, 100L))
                        .stream(request, cancellation, sink);
            }
        };
        CompactionRequest req1 = new CompactionRequest(
                CompactionTrigger.MANUAL, "focus-1", "op-p1c-start-crash");
        try (AgentRuntime rt1 = AgentRuntime.builder()
                .model(mainModel)
                .providerRegistry(new ProviderRegistry().register(new ScriptedMockProvider()))
                .store(failOnFinishStore1)
                .compaction(policy, new DefaultCompactionStrategy(
                        new DefaultTokenEstimator(),
                        new ModelSummaryGenerator(provider1, summaryModel, ThinkingLevel.OFF)))
                .clock(clock1)
                .executingClaimLease(Duration.ofSeconds(10))
                .autoRecovery(false)
                .build()) {
            assertThrows(IllegalStateException.class, () -> rt1.getSession(sk1).compact(req1));
        }
        assertEquals(1, calls1.get());
        StoredRun crashed1 = baseStore1.listRuns(sk1).getFirst();
        assertEquals(RunState.RUNNING, crashed1.state());
        assertEquals(JaErrorCode.RUN_ADMISSION_OUTCOME_UNKNOWN.code(), crashed1.errorCode());
        assertTrue(crashed1.accounting().unknownUsagePresent());
        assertEquals("IN_PROGRESS", crashed1.terminalResultJson().getString("status"));

        now1.set(T0.plusSeconds(30));
        try (AgentRuntime rt2 = AgentRuntime.builder()
                .model(mainModel)
                .providerRegistry(new ProviderRegistry().register(new ScriptedMockProvider()))
                .store(baseStore1)
                .compaction(policy, new DefaultCompactionStrategy(
                        new DefaultTokenEstimator(),
                        new ModelSummaryGenerator(provider1, summaryModel, ThinkingLevel.OFF)))
                .clock(clock1)
                .executingClaimLease(Duration.ofSeconds(10))
                .autoRecovery(false)
                .build()) {
            rt2.recoveryScanner().scanOnce();
            waitForState(baseStore1, crashed1.key(), RunState.FAILED);
            StoredRun recovered1 = baseStore1.findRun(crashed1.key()).orElseThrow();
            assertEquals(RunState.FAILED, recovered1.state());
            assertEquals(JaErrorCode.RUN_ADMISSION_OUTCOME_UNKNOWN.code(), recovered1.errorCode());
            assertTrue(recovered1.accounting().unknownUsagePresent());
            assertEquals("FAILED", recovered1.terminalResultJson().getString("status"));

            CompactionOutcome replay1 = rt2.getSession(sk1).compact(req1);
            assertEquals(CompactionStatus.FAILED, replay1.status());
            assertEquals(1, calls1.get());
        }

        // Scenario 2: simulated crash immediately after AdvancePhase(CANCEL_REQUESTED).
        AtomicReference<Instant> now2 = new AtomicReference<>(T0);
        Clock clock2 = mutableClock(now2);
        InMemoryAgentStore baseStore2 = new InMemoryAgentStore(clock2);
        SessionKey sk2 = new SessionKey("t1", "u1", "s-p1c-cancel-crash");
        seedCompactionHistory(baseStore2, sk2);
        AgentStore failAfterCancelPhaseStore = (AgentStore) Proxy.newProxyInstance(
                AgentStore.class.getClassLoader(),
                new Class<?>[] { AgentStore.class },
                (proxy, method, args) -> {
                    if ("commit".equals(method.getName())
                            && args != null
                            && args.length == 1
                            && args[0] instanceof RunCommit.FinishRun finish
                            && finish.terminalRun().state() == RunState.CANCELLED) {
                        throw new IllegalStateException("simulated crash after CANCEL_REQUESTED");
                    }
                    try {
                        return method.invoke(baseStore2, args);
                    } catch (InvocationTargetException wrapped) {
                        throw wrapped.getCause();
                    }
                });
        AtomicInteger calls2 = new AtomicInteger();
        io.github.kongweiguang.ja.agent.context.CompactionStrategy cancellingStrategy =
                (tree, p, req, fixed, current, source, cancel) -> {
                    calls2.incrementAndGet();
                    return CompactionOutcome.cancelled("caller cancelled", Usage.ZERO, Duration.ZERO);
                };
        CompactionRequest req2 = new CompactionRequest(
                CompactionTrigger.MANUAL, "focus-2", "op-p1c-cancel-crash");
        try (AgentRuntime rt1 = AgentRuntime.builder()
                .model(mainModel)
                .providerRegistry(new ProviderRegistry().register(new ScriptedMockProvider()))
                .store(failAfterCancelPhaseStore)
                .compaction(policy, cancellingStrategy)
                .clock(clock2)
                .executingClaimLease(Duration.ofSeconds(10))
                .autoRecovery(false)
                .build()) {
            assertThrows(IllegalStateException.class, () -> rt1.getSession(sk2).compact(req2));
        }
        assertEquals(1, calls2.get());
        StoredRun crashed2 = baseStore2.listRuns(sk2).getFirst();
        assertEquals(RunState.CANCEL_REQUESTED, crashed2.state());

        now2.set(T0.plusSeconds(30));
        try (AgentRuntime rt2 = AgentRuntime.builder()
                .model(mainModel)
                .providerRegistry(new ProviderRegistry().register(new ScriptedMockProvider()))
                .store(baseStore2)
                .compaction(policy, cancellingStrategy)
                .clock(clock2)
                .executingClaimLease(Duration.ofSeconds(10))
                .autoRecovery(false)
                .build()) {
            rt2.recoveryScanner().scanOnce();
            waitForState(baseStore2, crashed2.key(), RunState.CANCELLED);
            StoredRun recovered2 = baseStore2.findRun(crashed2.key()).orElseThrow();
            assertEquals(RunState.CANCELLED, recovered2.state());
            assertEquals("CANCELLED", recovered2.terminalResultJson().getString("status"));

            CompactionOutcome replay2 = rt2.getSession(sk2).compact(req2);
            assertEquals(CompactionStatus.CANCELLED, replay2.status());
            assertEquals(1, calls2.get());
        }
    }

    @Test
    void p1fSilentPeerReconciliationAndCompensationCommitAccounting() throws Exception {
        // Part A: two live runtimes sharing one store + capturing LiveEventChannel produce exactly 1 terminal event.
        ModelRef model = ModelRef.mock("m-p1f");
        InMemoryAgentStore store = new InMemoryAgentStore(Clock.fixed(T0, ZoneOffset.UTC));
        AgentTool approveTool = new AgentTool() {
            @Override
            public ToolDefinition definition() {
                return new ToolDefinition(
                        "approve_p1f", "Approval", JsonObject.builder().put("type", "object").build());
            }

            @Override
            public CompletionStage<ToolResult> execute(
                    ToolCallContext context,
                    JsonObject args,
                    CancellationToken cancellation,
                    ToolUpdateSink updates) {
                return CompletableFuture.completedFuture(ToolResult.text("approved"));
            }

            @Override
            public ToolFlags flags() {
                return ToolFlags.builder()
                        .readOnly(true)
                        .concurrencySafe(true)
                        .requiresApproval(true)
                        .replayPolicy(ReplayPolicy.SAFE)
                        .build();
            }
        };
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueueToolCall("tc-p1f", "approve_p1f", JsonObject.empty())
                .enqueueText("peer-completed");
        List<LiveRunEvent> liveEvents = new CopyOnWriteArrayList<>();
        LiveEventChannel capturingChannel = new LiveEventChannel() {
            @Override
            public void publish(RunKey key, LiveRunEvent event) {
                liveEvents.add(event);
            }

            @Override
            public AutoCloseable subscribe(RunKey key, EventSubscriber<LiveRunEvent> subscriber) {
                return () -> {
                    // No-op test stub.
                };
            }
        };
        SessionKey sk = new SessionKey("t1", "u1", "s-p1f-peer");
        try (AgentRuntime rtA = AgentRuntime.builder()
                .model(model)
                .providerRegistry(new ProviderRegistry().register(provider))
                .store(store)
                .liveEventChannel(capturingChannel)
                .tool(approveTool)
                .approvalPolicy(ApprovalPolicy.defaults())
                .autoRecovery(false)
                .build();
                AgentRuntime rtB = AgentRuntime.builder()
                        .model(model)
                        .providerRegistry(new ProviderRegistry().register(provider))
                        .store(store)
                        .liveEventChannel(capturingChannel)
                        .tool(approveTool)
                        .approvalPolicy(ApprovalPolicy.defaults())
                        .autoRecovery(false)
                        .build()) {
            AgentSession sessionA = rtA.openSession(sk);
            AgentRun<String> runA = sessionA.prompt("start-p1f");
            waitForState(store, runA.runKey(), RunState.SUSPENDED);
            SuspensionBatch batch = store.findOpen(runA.runKey()).orElseThrow();

            AgentSession sessionB = rtB.getSession(sk);
            AgentRun<?> peerObserver = sessionB.findRun(runA.runId()).orElseThrow();
            assertFalse(peerObserver.result().toCompletableFuture().isDone());

            sessionA.submitSuspension(
                    runA.runId(),
                    batch.batchId(),
                    new SuspensionSubmission(
                            batch.items().getFirst().itemId(),
                            batch.revision(),
                            "op-ans-p1f",
                            "user-1",
                            new ApprovalAnswer(true, "ok")));
            assertEquals(
                    RunState.COMPLETED,
                    runA.result().toCompletableFuture().get(5, TimeUnit.SECONDS).state());

            sessionB.reconcileLocalHandles();
            assertEquals(
                    RunState.COMPLETED,
                    peerObserver.result().toCompletableFuture().get(5, TimeUnit.SECONDS).state());

            long terminalCount = liveEvents.stream()
                    .filter(ev -> ev.runKey().equals(runA.runKey()))
                    .filter(ev -> ev.event() instanceof AgentEvent.RunCompleted
                            || ev.event() instanceof AgentEvent.RunFailed)
                    .count();
            assertEquals(1L, terminalCount, "Peer reconciliation must not republish terminal event");
        }

        // Part B: rejected dispatch of a previously billed run preserves durable accounting and journal cursor.
        SessionKey skBilled = new SessionKey("t1", "u1", "s-p1f-billed");
        SessionSnapshot header = store.create(skBilled, "billed", Map.of());
        RunKey rkBilled = RunKey.of(skBilled, "r-p1f-billed");
        RunProfile profile = RunProfile.defaults("p", model);
        RunProfileSnapshot snap = RunProfileSnapshot.fromProfile(
                profile, "1.0", RunFingerprints.profile(profile), skBilled);
        ExecutionFence fence = new ExecutionFence("node-a", 0L, T0.plusSeconds(60));
        RunAccounting billed = new RunAccounting(
                2, 1, new Usage(100L, 80L, 0L, 0L, 0L, 180L),
                Usage.ZERO, false, 1, Duration.ofSeconds(2), null);
        StoredRun billedRun = new StoredRun(
                rkBilled, RunState.RUNNING, ExecutionPhase.PREPARE_TURN, 0L, fence,
                null, null, snap, billed, null, null, null, null, 0,
                null, null, null, T0, T0, null);
        RunCheckpoint cp = new RunCheckpoint(
                rkBilled, 0L, ExecutionPhase.PREPARE_TURN, 0, header.tipEntryId(), null, null, snap,
                TurnSnapshot.initial(0), billed, OutputProgress.none(), PendingQueues.empty());
        store.start(new StartRunCommand(
                skBilled, header.version(), header.tipEntryId(), EntryBatch.of(List.of()),
                billedRun, cp, "op-p1f-billed", "fp-p1f-billed", fence, List.of()));
        ExecutorService rejectingExecutor = new AbstractExecutorService() {
            @Override
            public void shutdown() {
            }

            @Override
            public List<Runnable> shutdownNow() {
                return List.of();
            }

            @Override
            public boolean isShutdown() {
                return false;
            }

            @Override
            public boolean isTerminated() {
                return false;
            }

            @Override
            public boolean awaitTermination(long timeout, TimeUnit unit) {
                return true;
            }

            @Override
            public void execute(Runnable command) {
                throw new RejectedExecutionException("executor saturated");
            }
        };
        try (AgentRuntime dummy = AgentRuntime.builder()
                .model(model)
                .providerRegistry(new ProviderRegistry().register(new ScriptedMockProvider()))
                .store(store)
                .clock(Clock.fixed(T0, ZoneOffset.UTC))
                .autoRecovery(false)
                .build()) {
            ExecutionAdmissionController admission = new ExecutionAdmissionController(
                    ExecutionAdmissionPolicy.defaults());
            RunDispatcher dispatcher = new RunDispatcher(
                    store, store, dummy.runEngine(), admission, null, rejectingExecutor,
                    Clock.fixed(T0, ZoneOffset.UTC), () -> {});
            SessionLifecycle lifecycle = new SessionLifecycle(skBilled.sessionId(), Clock.fixed(T0, ZoneOffset.UTC));
            SessionLifecycle.SessionPermit sessionPermit = lifecycle.acquire(SessionLifecycle.Operation.RUN);
            ExecutionAdmissionController.AdmissionPermit runPermit =
                    admission.tryAcquireRun(skBilled.tenantId()).orElseThrow();
            DefaultAgentRun<String> handle = new DefaultAgentRun<>(
                    rkBilled, RunState.RUNNING, capturingChannel, Clock.fixed(T0, ZoneOffset.UTC),
                    null, null, io.github.kongweiguang.ja.agent.tool.ToolCatalog::new,
                    "", List::of, null, null, null, null,
                    mode -> List.of(), mode -> List.of(), null, null, null, List.of());
            ExecutionSegment segment = new ExecutionSegment(
                    handle, fence, sessionPermit, runPermit, TraceContext.empty());
            AtomicReference<RunDispatcher.DispatchFailureReport> reportRef = new AtomicReference<>();
            assertThrows(
                    RejectedExecutionException.class,
                    () -> dispatcher.dispatch(
                            segment,
                            s -> {},
                            (s, e) -> {
                                throw new AssertionError("onExecutionFailure must not fire on rejection");
                            },
                            (s, e, report) -> reportRef.set(report),
                            s -> {}));
            RunDispatcher.DispatchFailureReport report = reportRef.get();
            assertNotNull(report);
            assertEquals(RunDispatcher.DispatchFailureOutcome.DURABLY_FAILED, report.outcome());
            CommitResult commit = report.compensationCommit();
            assertNotNull(commit);
            assertEquals(2, commit.run().accounting().modelCalls());
            assertEquals(180L, commit.run().accounting().consumedUsage().totalTokens());
            assertEquals(1, commit.run().accounting().turnCount());
            assertEquals(Duration.ofSeconds(2), commit.run().accounting().activeDuration());
            assertFalse(commit.appendedEvents().isEmpty());
            assertTrue(commit.appendedEvents().getFirst().cursor() > 0L);
        }
    }

    @Test
    void p1gTypedChildResultRestorationFromDurableRecord() throws Exception {
        ModelRef model = ModelRef.mock("m-p1g");
        RunProfile profile = RunProfile.builder("parent-p1g", model)
                .subRunPolicy(new SubRunPolicy(2, 2, false, java.util.Set.of()))
                .build();
        InMemoryAgentStore store = new InMemoryAgentStore(Clock.fixed(T0, ZoneOffset.UTC));
        SessionKey parentSessionKey = new SessionKey("t1", "u1", "s-p1g-parent");
        SessionSnapshot parentHeader = store.create(parentSessionKey, "parent", Map.of());
        RunKey parentRunKey = RunKey.of(parentSessionKey, "r-p1g-parent");
        RunProfileSnapshot parentSnapshot = RunProfileSnapshot.fromProfile(
                profile, "1.0", RunFingerprints.profile(profile), parentSessionKey);
        ExecutionFence parentFence = new ExecutionFence("rt-1", 0L, T0.plusSeconds(60));
        StoredRun parentRun = new StoredRun(
                parentRunKey, RunState.RUNNING, ExecutionPhase.EXECUTE_TOOLS, 0L, parentFence,
                null, null, parentSnapshot, RunAccounting.ZERO, null, null, null, null, 0,
                null, null, null, T0, T0, null);
        RunCheckpoint parentCp = new RunCheckpoint(
                parentRunKey, 0L, ExecutionPhase.EXECUTE_TOOLS, 0, parentHeader.tipEntryId(),
                null, null, parentSnapshot, TurnSnapshot.initial(0), RunAccounting.ZERO,
                OutputProgress.none(), PendingQueues.empty());
        store.start(new StartRunCommand(
                parentSessionKey, parentHeader.version(), parentHeader.tipEntryId(),
                EntryBatch.of(List.of()), parentRun, parentCp,
                "op-p1g-parent", "fp-p1g-parent", parentFence, List.of()));

        OutputContract<OrderSummary> orderContract = new OutputContract<>(
                "order-summary-v1",
                OrderSummary.class,
                JsonObject.builder()
                        .put("type", "object")
                        .put("properties", JsonObject.builder()
                                .put("orderId", JsonObject.builder().put("type", "string").build())
                                .put("totalCents", JsonObject.builder().put("type", "integer").build())
                                .build())
                        .put("required", io.github.kongweiguang.ja.ai.json.JsonArray.of(
                                new io.github.kongweiguang.ja.ai.json.JsonString("orderId"),
                                new io.github.kongweiguang.ja.ai.json.JsonString("totalCents")))
                        .put("additionalProperties", false)
                        .build(),
                OutputStrategyMode.TOOL_FALLBACK,
                1);
        StoredRunResultResolver resolver = new StoredRunResultResolver(
                store, id -> orderContract.id().equals(id) ? Optional.of(orderContract) : Optional.empty());
        DefaultSubRunExecutor.SubRunRuntimeAdapter adapter =
                new DefaultSubRunExecutor.SubRunRuntimeAdapter() {
                    @Override
                    public Optional<RunProfile> resolveProfile(String profileId) {
                        return Optional.of(profile);
                    }

                    @Override
                    public <T> CompletionStage<ChildRunResult<T>> startChildSessionRun(
                            ChildRunAdmission admission,
                            UserMessage taskMessage,
                            RunProfileSnapshot effectiveProfile,
                            OutputContract<T> output,
                            CancellationTokenSource childCancellation) {
                        StoredRun child = admission.initialRun();
                        SessionSnapshot childHeader = store.find(child.sessionKey()).orElseThrow();
                        AssistantMessage doneMsg = new AssistantMessage(
                                List.of(TextContent.of("{\"orderId\":\"ORD-42\",\"totalCents\":9900}")),
                                model.api(), model.provider(), model.model(), "resp-ord",
                                new Usage(30L, 12L, 0L, 0L, 0L, 42L),
                                StopReason.STOP, null, T0, Duration.ZERO);
                        SessionEntry finalEntry = new SessionEntry(
                                "e-ord-done", child.sessionId(), childHeader.tipEntryId(),
                                childHeader.version() + 1L, EntryType.MESSAGE,
                                MessageCodec.toJson(doneMsg), T0);
                        StoredRun running = store.commit(new RunCommit.AdvancePhase(
                                child.key(), child.revision(), childHeader.tipEntryId(), admission.fence(),
                                ExecutionPhase.FINALIZE_RUN, RunState.RUNNING,
                                new RunCheckpoint(
                                        child.key(), child.revision() + 1L, ExecutionPhase.FINALIZE_RUN,
                                        0, childHeader.tipEntryId(), null, null, child.profile(),
                                        TurnSnapshot.initial(0), RunAccounting.ZERO,
                                        OutputProgress.none(), PendingQueues.empty()),
                                List.of())).run();
                        JsonObject terminalJson = JsonObject.builder()
                                .put("orderId", "ORD-42")
                                .put("totalCents", 9900L)
                                .build();
                        StoredRun completed = new StoredRun(
                                child.key(), RunState.COMPLETED, ExecutionPhase.FINALIZE_RUN,
                                running.revision() + 1L, null, finalEntry.id(), finalEntry.id(),
                                running.profile(),
                                new RunAccounting(1, 0, doneMsg.usage(), Usage.ZERO, false, 1, Duration.ZERO, null),
                                output.id(), output.fingerprint(),
                                running.parentSessionId(), running.parentRunId(), running.subrunDepth(),
                                null, null, terminalJson, running.createdAt(), T0, T0);
                        store.commit(new RunCommit.FinishRun(
                                child.key(), running.revision(), childHeader.tipEntryId(),
                                admission.fence(), EntryBatch.single(finalEntry),
                                completed, null, null, terminalJson, List.of()));
                        return CompletableFuture.failedFuture(new RuntimeException("dispatch ack lost"));
                    }

                    @Override
                    public Optional<StoredRun> findRun(RunKey runKey) {
                        return store.findRun(runKey);
                    }

                    @Override
                    public <T> AgentResult<T> resolveTerminalRun(
                            StoredRun stored, OutputContract<T> output) {
                        return resolver.resolve(stored, output);
                    }

                    @Override
                    public void abortRun(RunKey runKey, String reason) {
                        // No-op in unit fixture.
                    }
                };
        DefaultSubRunExecutor executor = new DefaultSubRunExecutor(
                store, store, adapter, Clock.fixed(T0, ZoneOffset.UTC), "rt-1", Duration.ofMinutes(1));
        ChildRunRequest<OrderSummary> childRequest = new ChildRunRequest<>(
                null,
                UserMessage.text("summarize order"),
                null,
                false,
                orderContract);
        ChildRunHandle<OrderSummary> handle = executor.spawn(
                parentRunKey, parentSnapshot, 0, childRequest, CancellationToken.none());
        ChildRunResult<OrderSummary> restored =
                handle.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(RunState.COMPLETED, restored.terminalState());
        assertNull(restored.failure());
        OrderSummary summary = assertInstanceOf(OrderSummary.class, restored.value());
        assertEquals("ORD-42", summary.orderId());
        assertEquals(9900, summary.totalCents());
        assertEquals(42L, restored.usage().totalTokens());
    }

    @Test
    void p1hShutdownVsConcurrentObserverRegistrationRace() throws Exception {
        ModelRef model = ModelRef.mock("m-p1h");
        Clock clock = Clock.fixed(T0, ZoneOffset.UTC);
        InMemoryAgentStore baseStore = new InMemoryAgentStore(clock);
        SessionKey sk = new SessionKey("t1", "u1", "s-p1h");
        SessionSnapshot header = baseStore.create(sk, "p1h", Map.of());
        RunKey rk = RunKey.of(sk, "r-p1h");
        RunProfile profile = RunProfile.defaults("p", model);
        RunProfileSnapshot snap = RunProfileSnapshot.fromProfile(
                profile, "1.0", RunFingerprints.profile(profile), sk);
        ExecutionFence fence = new ExecutionFence("peer-node", 0L, T0.plusSeconds(60));
        StoredRun nonTerminal = new StoredRun(
                rk, RunState.RUNNING, ExecutionPhase.PREPARE_TURN, 0L, fence,
                null, null, snap, RunAccounting.ZERO, null, null, null, null, 0,
                null, null, null, T0, T0, null);
        RunCheckpoint cp = new RunCheckpoint(
                rk, 0L, ExecutionPhase.PREPARE_TURN, 0, header.tipEntryId(), null, null, snap,
                TurnSnapshot.initial(0), RunAccounting.ZERO, OutputProgress.none(), PendingQueues.empty());
        String opKey = "op-p1h-dup";
        UserMessage reqMsg = UserMessage.text("dup-p1h");
        String fp = RunFingerprints.request(snap, OutputProgress.none(), reqMsg, Map.of());
        baseStore.start(new StartRunCommand(
                sk, header.version(), header.tipEntryId(), EntryBatch.of(List.of()),
                nonTerminal, cp, opKey, fp, fence, List.of()));

        // Case 1: findRun() paused across session.close() -> returned future settles immediately with C0409.
        CountDownLatch enteredFind = new CountDownLatch(1);
        CountDownLatch releaseFind = new CountDownLatch(1);
        AtomicBoolean pauseNextFind = new AtomicBoolean(true);
        AgentStore pausingStore = (AgentStore) Proxy.newProxyInstance(
                AgentStore.class.getClassLoader(),
                new Class<?>[] { AgentStore.class },
                (proxy, method, args) -> {
                    Object result;
                    try {
                        result = method.invoke(baseStore, args);
                    } catch (InvocationTargetException wrapped) {
                        throw wrapped.getCause();
                    }
                    if ("findRun".equals(method.getName())
                            && args != null
                            && args.length == 1
                            && rk.equals(args[0])
                            && pauseNextFind.compareAndSet(true, false)) {
                        enteredFind.countDown();
                        assertTrue(releaseFind.await(5, TimeUnit.SECONDS));
                    }
                    return result;
                });
        try (AgentRuntime rt1 = AgentRuntime.builder()
                .model(model)
                .profile(profile)
                .defaultProfile(profile.id())
                .providerRegistry(new ProviderRegistry().register(new ScriptedMockProvider()))
                .store(pausingStore)
                .clock(clock)
                .autoRecovery(false)
                .build()) {
            AgentSession session = rt1.getSession(sk);
            CompletableFuture<Optional<AgentRun<?>>> findFuture =
                    CompletableFuture.supplyAsync(() -> session.findRun(rk.runId()));
            assertTrue(enteredFind.await(5, TimeUnit.SECONDS));
            session.close(Duration.ofMillis(200));
            releaseFind.countDown();
            AgentRun<?> handle = findFuture.get(5, TimeUnit.SECONDS).orElseThrow();
            assertFailsWithCode(handle.result(), JaErrorCode.RUN_ADMISSION_OUTCOME_UNKNOWN);
        }

        // Case 2: duplicate start() paused before resolveReplayRun across runtime.close() -> settles with C0409.
        CountDownLatch enteredDupFind = new CountDownLatch(1);
        CountDownLatch releaseDupFind = new CountDownLatch(1);
        AtomicBoolean pauseDupFind = new AtomicBoolean(true);
        AgentStore pausingDupStore = (AgentStore) Proxy.newProxyInstance(
                AgentStore.class.getClassLoader(),
                new Class<?>[] { AgentStore.class },
                (proxy, method, args) -> {
                    Object result;
                    try {
                        result = method.invoke(baseStore, args);
                    } catch (InvocationTargetException wrapped) {
                        throw wrapped.getCause();
                    }
                    if ("findRun".equals(method.getName())
                            && args != null
                            && args.length == 1
                            && rk.equals(args[0])
                            && pauseDupFind.compareAndSet(true, false)) {
                        enteredDupFind.countDown();
                        assertTrue(releaseDupFind.await(5, TimeUnit.SECONDS));
                    }
                    return result;
                });
        AgentRuntime rt2 = AgentRuntime.builder()
                .model(model)
                .profile(profile)
                .defaultProfile(profile.id())
                .providerRegistry(new ProviderRegistry().register(new ScriptedMockProvider()))
                .store(pausingDupStore)
                .clock(clock)
                .autoRecovery(false)
                .build();
        try {
            AgentSession session2 = rt2.getSession(sk);
            CompletableFuture<AgentRun<String>> dupFuture = CompletableFuture.supplyAsync(
                    () -> session2.start(RunRequest.<String>builder()
                            .message(reqMsg)
                            .operationKey(opKey)
                            .build()));
            assertTrue(enteredDupFind.await(5, TimeUnit.SECONDS));
            rt2.close(Duration.ofMillis(200));
            releaseDupFind.countDown();
            AgentRun<String> handle = dupFuture.get(5, TimeUnit.SECONDS);
            assertFailsWithCode(handle.result(), JaErrorCode.RUN_ADMISSION_OUTCOME_UNKNOWN);
        } finally {
            rt2.close(Duration.ofMillis(100));
        }
    }

    @Test
    void p1iForcedShutdownDuringAdmittedChildHandoff() throws Exception {
        ModelRef model = ModelRef.mock("m-p1i");
        RunProfile profile = RunProfile.builder("parent-p1i", model)
                .subRunPolicy(new SubRunPolicy(2, 2, false, java.util.Set.of()))
                .build();
        AtomicReference<Instant> nowRef = new AtomicReference<>(T0);
        Clock clock = mutableClock(nowRef);
        InMemoryAgentStore baseStore = new InMemoryAgentStore(clock);
        SessionKey parentSessionKey = new SessionKey("t1", "u1", "s-p1i-parent");
        SessionSnapshot parentHeader = baseStore.create(parentSessionKey, "parent", Map.of());
        RunKey parentRunKey = RunKey.of(parentSessionKey, "r-p1i-parent");
        RunProfileSnapshot parentSnapshot = RunProfileSnapshot.fromProfile(
                profile, "1.0", RunFingerprints.profile(profile), parentSessionKey);
        ExecutionFence parentFence = new ExecutionFence("rt-1", 0L, T0.plus(Duration.ofMinutes(5)));
        StoredRun parentRun = new StoredRun(
                parentRunKey, RunState.RUNNING, ExecutionPhase.EXECUTE_TOOLS, 0L, parentFence,
                null, null, parentSnapshot, RunAccounting.ZERO, null, null, null, null, 0,
                null, null, null, T0, T0, null);
        RunCheckpoint parentCp = new RunCheckpoint(
                parentRunKey, 0L, ExecutionPhase.EXECUTE_TOOLS, 0, parentHeader.tipEntryId(),
                null, null, parentSnapshot, TurnSnapshot.initial(0), RunAccounting.ZERO,
                OutputProgress.none(), PendingQueues.empty());
        baseStore.start(new StartRunCommand(
                parentSessionKey, parentHeader.version(), parentHeader.tipEntryId(),
                EntryBatch.of(List.of()), parentRun, parentCp,
                "op-p1i-parent", "fp-p1i-parent", parentFence, List.of()));

        CountDownLatch admittedLatch = new CountDownLatch(1);
        CountDownLatch releaseLatch = new CountDownLatch(1);
        AtomicReference<RunKey> admittedChildKey = new AtomicReference<>();
        AgentStore pausingStore = (AgentStore) Proxy.newProxyInstance(
                AgentStore.class.getClassLoader(),
                new Class<?>[] { AgentStore.class },
                (proxy, method, args) -> {
                    Object result;
                    try {
                        result = method.invoke(baseStore, args);
                    } catch (InvocationTargetException wrapped) {
                        throw wrapped.getCause();
                    }
                    if ("admitChildRun".equals(method.getName())
                            && result instanceof Optional<?> opt
                            && opt.isPresent()
                            && opt.get() instanceof CommitResult commit) {
                        admittedChildKey.set(commit.run().key());
                        admittedLatch.countDown();
                        assertTrue(releaseLatch.await(5, TimeUnit.SECONDS));
                    }
                    return result;
                });

        AgentRuntime rt1 = AgentRuntime.builder()
                .model(model)
                .profile(profile)
                .defaultProfile(profile.id())
                .providerRegistry(new ProviderRegistry().register(new ScriptedMockProvider().enqueueText("unused")))
                .store(pausingStore)
                .clock(clock)
                .executingClaimLease(Duration.ofSeconds(30))
                .autoRecovery(false)
                .build();
        try {
            CompletableFuture<Throwable> spawnError = CompletableFuture.supplyAsync(() -> {
                try {
                    rt1.subRunExecutor().spawn(
                            parentRunKey, parentSnapshot, 0,
                            ChildRunRequest.isolated("child-p1i"), CancellationToken.none());
                    return null;
                } catch (Throwable error) {
                    return error;
                }
            });
            assertTrue(admittedLatch.await(5, TimeUnit.SECONDS));
            RunKey childKey = admittedChildKey.get();
            assertNotNull(childKey);
            assertEquals(RunState.ACCEPTED, baseStore.findRun(childKey).orElseThrow().state());

            CompletableFuture<Void> closeFuture =
                    CompletableFuture.runAsync(() -> rt1.close(Duration.ZERO));
            long deadline = System.currentTimeMillis() + 5_000L;
            while (rt1.state() == RuntimeState.RUNNING && System.currentTimeMillis() < deadline) {
                Thread.sleep(5);
            }
            assertTrue(rt1.state() == RuntimeState.CLOSING || rt1.state() == RuntimeState.CLOSED);

            releaseLatch.countDown();
            Throwable thrown = spawnError.get(5, TimeUnit.SECONDS);
            JaException ja = assertInstanceOf(JaException.class, thrown);
            assertEquals(JaErrorCode.RUN_ADMISSION_OUTCOME_UNKNOWN, ja.errorCode());
            closeFuture.get(5, TimeUnit.SECONDS);
            assertEquals(RunState.ACCEPTED, baseStore.findRun(childKey).orElseThrow().state());

            // Advance past lease expiry and recover in a second runtime.
            nowRef.set(T0.plus(Duration.ofMinutes(2)));
            try (AgentRuntime rt2 = AgentRuntime.builder()
                    .model(model)
                    .profile(profile)
                    .defaultProfile(profile.id())
                    .providerRegistry(new ProviderRegistry()
                            .register(new ScriptedMockProvider().enqueueText("child-recovered")))
                    .store(baseStore)
                    .clock(clock)
                    .executingClaimLease(Duration.ofSeconds(30))
                    .autoRecovery(false)
                    .build()) {
                rt2.recoveryScanner().scanOnce();
                waitForState(baseStore, childKey, RunState.COMPLETED);
            }
        } finally {
            releaseLatch.countDown();
            rt1.close(Duration.ofMillis(100));
        }
    }

    @Test
    void wave9P101ManualCompactionAbsoluteDeadlineAndFreshLeaseFence() {
        ModelRef model = ModelRef.mock("m-w9-p101");
        ContextPolicy policy = new ContextPolicy(
                new ContextBudget(2_000, 200, 0.80, 1),
                true, 100, 100, 0.55, 100, 128, 4, true, true, 1);

        // Case A: delayed preparation pushes clock past absolute deadline before StartRunCommand (0 DB rows, 0 calls).
        AtomicReference<Instant> nowA = new AtomicReference<>(T0);
        Clock clockA = mutableClock(nowA);
        InMemoryAgentStore baseStoreA = new InMemoryAgentStore(clockA);
        SessionKey skA = new SessionKey("t1", "u1", "s-w9-p101-prep");
        seedCompactionHistory(baseStoreA, skA);
        AgentStore slowPrepStore = (AgentStore) Proxy.newProxyInstance(
                AgentStore.class.getClassLoader(),
                new Class<?>[] { AgentStore.class },
                (proxy, method, args) -> {
                    Object res = invokeStore(baseStoreA, method, args);
                    if ("readTree".equals(method.getName())) {
                        nowA.set(nowA.get().plusSeconds(10));
                    }
                    return res;
                });
        AtomicInteger strategyCallsA = new AtomicInteger();
        RunProfile profileA = RunProfile.builder("p-a", model)
                .defaultBudget(RunBudget.builder().maxActiveDuration(Duration.ofSeconds(5)).build())
                .build();
        try (AgentRuntime rtA = AgentRuntime.builder()
                .model(model)
                .profile(profileA)
                .defaultProfile(profileA.id())
                .providerRegistry(new ProviderRegistry().register(new ScriptedMockProvider()))
                .store(slowPrepStore)
                .clock(clockA)
                .compaction(policy, (tree, p, req, fixed, cur, src, cancel) -> {
                    strategyCallsA.incrementAndGet();
                    return CompactionOutcome.skipped("unused");
                })
                .autoRecovery(false)
                .build()) {
            AgentSession session = rtA.openSession(skA);
            JaException err = assertThrows(
                    JaException.class,
                    () -> session.compact(new CompactionRequest(
                            CompactionTrigger.MANUAL, null, "op-w9-p101-prep")));
            assertEquals(JaErrorCode.BUDGET_EXCEEDED, err.errorCode());
            assertEquals(0, strategyCallsA.get());
            assertTrue(baseStoreA.listRuns(skA).isEmpty());
        }

        // Case B: reservation lease already expired immediately after StartRunCommand -> C0409, 0 strategy calls.
        AtomicReference<Instant> nowB = new AtomicReference<>(T0);
        Clock clockB = mutableClock(nowB);
        InMemoryAgentStore baseStoreB = new InMemoryAgentStore(clockB);
        SessionKey skB = new SessionKey("t1", "u1", "s-w9-p101-lease");
        seedCompactionHistory(baseStoreB, skB);
        AgentStore slowStartLeaseStore = (AgentStore) Proxy.newProxyInstance(
                AgentStore.class.getClassLoader(),
                new Class<?>[] { AgentStore.class },
                (proxy, method, args) -> {
                    Object res = invokeStore(baseStoreB, method, args);
                    if ("start".equals(method.getName())) {
                        nowB.set(nowB.get().plusSeconds(90));
                    }
                    return res;
                });
        AtomicInteger strategyCallsB = new AtomicInteger();
        try (AgentRuntime rtB = AgentRuntime.builder()
                .model(model)
                .providerRegistry(new ProviderRegistry().register(new ScriptedMockProvider()))
                .store(slowStartLeaseStore)
                .clock(clockB)
                .executingClaimLease(Duration.ofSeconds(30))
                .compaction(policy, (tree, p, req, fixed, cur, src, cancel) -> {
                    strategyCallsB.incrementAndGet();
                    return CompactionOutcome.skipped("unused");
                })
                .autoRecovery(false)
                .build()) {
            AgentSession session = rtB.openSession(skB);
            JaException err = assertThrows(
                    JaException.class,
                    () -> session.compact(new CompactionRequest(
                            CompactionTrigger.MANUAL, null, "op-w9-p101-lease")));
            assertEquals(JaErrorCode.RUN_ADMISSION_OUTCOME_UNKNOWN, err.errorCode());
            assertEquals(0, strategyCallsB.get());
            StoredRun persisted = baseStoreB.listRuns(skB).getFirst();
            assertEquals(RunState.RUNNING, persisted.state());
            assertEquals(JaErrorCode.RUN_ADMISSION_OUTCOME_UNKNOWN.code(), persisted.errorCode());
        }

        // Case C: StartRunCommand pushes past absolute deadline while lease remains valid -> BUDGET_EXCEEDED, 0 calls.
        AtomicReference<Instant> nowC = new AtomicReference<>(T0);
        Clock clockC = mutableClock(nowC);
        InMemoryAgentStore baseStoreC = new InMemoryAgentStore(clockC);
        SessionKey skC = new SessionKey("t1", "u1", "s-w9-p101-post-start");
        seedCompactionHistory(baseStoreC, skC);
        AgentStore slowStartBudgetStore = (AgentStore) Proxy.newProxyInstance(
                AgentStore.class.getClassLoader(),
                new Class<?>[] { AgentStore.class },
                (proxy, method, args) -> {
                    Object res = invokeStore(baseStoreC, method, args);
                    if ("start".equals(method.getName())) {
                        nowC.set(nowC.get().plusSeconds(6));
                    }
                    return res;
                });
        AtomicInteger strategyCallsC = new AtomicInteger();
        RunProfile profileC = RunProfile.builder("p-c", model)
                .defaultBudget(RunBudget.builder().maxActiveDuration(Duration.ofSeconds(5)).build())
                .build();
        try (AgentRuntime rtC = AgentRuntime.builder()
                .model(model)
                .profile(profileC)
                .defaultProfile(profileC.id())
                .providerRegistry(new ProviderRegistry().register(new ScriptedMockProvider()))
                .store(slowStartBudgetStore)
                .clock(clockC)
                .executingClaimLease(Duration.ofSeconds(60))
                .compaction(policy, (tree, p, req, fixed, cur, src, cancel) -> {
                    strategyCallsC.incrementAndGet();
                    return CompactionOutcome.skipped("unused");
                })
                .autoRecovery(false)
                .build()) {
            AgentSession session = rtC.openSession(skC);
            JaException err = assertThrows(
                    JaException.class,
                    () -> session.compact(new CompactionRequest(
                            CompactionTrigger.MANUAL, null, "op-w9-p101-post-start")));
            assertEquals(JaErrorCode.BUDGET_EXCEEDED, err.errorCode());
            assertEquals(0, strategyCallsC.get());
            StoredRun persisted = baseStoreC.listRuns(skC).getFirst();
            assertEquals(RunState.FAILED, persisted.state());
            assertEquals(JaErrorCode.BUDGET_EXCEEDED.code(), persisted.errorCode());
            assertEquals(0, persisted.accounting().modelCalls());
            assertEquals(
                    new io.github.kongweiguang.ja.ai.json.JsonBoolean(true),
                    persisted.terminalResultJson().get("deadlineExceeded"));
        }

        // Case D: preparation shrinks deadline; strategy receives original single absoluteDeadline.
        AtomicReference<Instant> nowD = new AtomicReference<>(T0);
        Clock clockD = mutableClock(nowD);
        InMemoryAgentStore baseStoreD = new InMemoryAgentStore(clockD);
        SessionKey skD = new SessionKey("t1", "u1", "s-w9-p101-deadline");
        seedCompactionHistory(baseStoreD, skD);
        AgentStore shrinkPrepStore = (AgentStore) Proxy.newProxyInstance(
                AgentStore.class.getClassLoader(),
                new Class<?>[] { AgentStore.class },
                (proxy, method, args) -> {
                    Object res = invokeStore(baseStoreD, method, args);
                    if ("readTree".equals(method.getName())) {
                        nowD.set(nowD.get().plusSeconds(3));
                    }
                    return res;
                });
        AtomicReference<Instant> observedDeadline = new AtomicReference<>();
        RunProfile profileD = RunProfile.builder("p-d", model)
                .defaultBudget(RunBudget.builder().maxActiveDuration(Duration.ofSeconds(5)).build())
                .build();
        io.github.kongweiguang.ja.agent.context.CompactionStrategy deadlineCapturingStrategy =
                new io.github.kongweiguang.ja.agent.context.CompactionStrategy() {
                    @Override
                    public CompactionOutcome compact(
                            io.github.kongweiguang.ja.agent.session.SessionTree tree,
                            ContextPolicy p,
                            CompactionRequest req,
                            long fixed,
                            long cur,
                            io.github.kongweiguang.ja.agent.context.EstimateSource src,
                            CancellationToken cancel) {
                        throw new AssertionError("10-arg overload expected");
                    }

                    @Override
                    public CompactionOutcome compact(
                            io.github.kongweiguang.ja.agent.session.SessionTree tree,
                            ContextPolicy p,
                            CompactionRequest req,
                            long fixed,
                            long cur,
                            io.github.kongweiguang.ja.agent.context.EstimateSource src,
                            io.github.kongweiguang.ja.agent.profile.BudgetReserver budget,
                            Instant deadline,
                            Duration ttftTimeout,
                            CancellationToken cancel) {
                        observedDeadline.set(deadline);
                        return CompactionOutcome.skipped("done", Usage.ZERO, Duration.ofMillis(25));
                    }
                };
        try (AgentRuntime rtD = AgentRuntime.builder()
                .model(model)
                .profile(profileD)
                .defaultProfile(profileD.id())
                .providerRegistry(new ProviderRegistry().register(new ScriptedMockProvider()))
                .store(shrinkPrepStore)
                .clock(clockD)
                .executingClaimLease(Duration.ofSeconds(60))
                .compaction(policy, deadlineCapturingStrategy)
                .autoRecovery(false)
                .build()) {
            AgentSession session = rtD.openSession(skD);
            CompactionRequest req = new CompactionRequest(
                    CompactionTrigger.MANUAL, null, "op-w9-p101-deadline");
            CompactionOutcome outcome = session.compact(req);
            assertEquals(CompactionStatus.SKIPPED, outcome.status());
            assertEquals(T0.plusSeconds(5), observedDeadline.get());
        }
    }

    @Test
    void wave9P102ManualCompactionDrainAdmissionShutdownAndReplayDuration() throws Exception {
        ModelRef model = ModelRef.mock("m-w9-p102");
        ContextPolicy policy = new ContextPolicy(
                new ContextBudget(2_000, 200, 0.80, 1),
                true, 100, 100, 0.55, 100, 128, 4, true, true, 1);

        // Part A: replay restores persisted activeDuration (P2-02) and succeeds during DRAINING.
        InMemoryAgentStore replayStore = new InMemoryAgentStore(Clock.fixed(T0, ZoneOffset.UTC));
        SessionKey skReplay = new SessionKey("t1", "u1", "s-w9-p102-replay");
        seedCompactionHistory(replayStore, skReplay);
        AtomicInteger replayCalls = new AtomicInteger();
        AgentRuntime rtReplay = AgentRuntime.builder()
                .model(model)
                .providerRegistry(new ProviderRegistry().register(new ScriptedMockProvider()))
                .store(replayStore)
                .clock(Clock.fixed(T0, ZoneOffset.UTC))
                .compaction(policy, (tree, p, req, fixed, cur, src, cancel) -> {
                    replayCalls.incrementAndGet();
                    return CompactionOutcome.skipped("nothing", Usage.ZERO, Duration.ofMillis(12));
                })
                .autoRecovery(false)
                .build();
        try {
            AgentSession session = rtReplay.openSession(skReplay);
            CompactionRequest replayReq = new CompactionRequest(
                    CompactionTrigger.MANUAL, null, "op-w9-p102-replay");
            CompactionOutcome first = session.compact(replayReq);
            assertEquals(CompactionStatus.SKIPPED, first.status());
            StoredRun stored = replayStore.listRuns(skReplay).getFirst();
            Duration storedActive = stored.accounting().activeDuration();

            assertTrue(rtReplay.drain(Duration.ofSeconds(1)).drained());
            // New compaction is rejected during DRAINING with zero DB rows and zero strategy calls.
            JaException rejected = assertThrows(
                    JaException.class,
                    () -> session.compact(new CompactionRequest(
                            CompactionTrigger.MANUAL, null, "op-w9-p102-new-drain")));
            assertEquals(JaErrorCode.EXECUTION_REJECTED, rejected.errorCode());
            assertEquals(1, replayCalls.get());
            assertEquals(1, replayStore.listRuns(skReplay).size());

            // Replay of already-committed operation still works during DRAINING and preserves activeDuration.
            CompactionOutcome replayed = session.compact(replayReq);
            assertEquals(CompactionStatus.SKIPPED, replayed.status());
            assertEquals(storedActive, replayed.duration());
            assertEquals(1, replayCalls.get());
        } finally {
            rtReplay.close(Duration.ofSeconds(1));
        }

        // Part B: active compaction blocks drain() until settled; shutdown during active compact throws C0409.
        InMemoryAgentStore activeStore = new InMemoryAgentStore(Clock.fixed(T0, ZoneOffset.UTC));
        SessionKey skActive = new SessionKey("t1", "u1", "s-w9-p102-active");
        seedCompactionHistory(activeStore, skActive);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AgentRuntime rtActive = AgentRuntime.builder()
                .model(model)
                .providerRegistry(new ProviderRegistry().register(new ScriptedMockProvider()))
                .store(activeStore)
                .clock(Clock.fixed(T0, ZoneOffset.UTC))
                .compaction(policy, (tree, p, req, fixed, cur, src, cancel) -> {
                    entered.countDown();
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw JaException.cancelled("interrupted", interrupted);
                    }
                    if (cancel.isCancelled()) {
                        throw JaException.cancelled(cancel.reason());
                    }
                    return CompactionOutcome.skipped("completed");
                })
                .autoRecovery(false)
                .build();
        try {
            AgentSession session = rtActive.openSession(skActive);
            CompletableFuture<Throwable> compactErr = CompletableFuture.supplyAsync(() -> {
                try {
                    session.compact(new CompactionRequest(
                            CompactionTrigger.MANUAL, null, "op-w9-p102-shutdown"));
                    return null;
                } catch (Throwable error) {
                    return error;
                }
            });
            assertTrue(entered.await(5, TimeUnit.SECONDS));

            DrainResult shortDrain = rtActive.drain(Duration.ofMillis(80));
            assertFalse(shortDrain.drained(), "Active manual compaction must hold drain() open");
            assertEquals(1, shortDrain.activeRuns());

            CompletableFuture<Void> closeFuture =
                    CompletableFuture.runAsync(() -> rtActive.close(Duration.ZERO));
            long waitDeadline = System.currentTimeMillis() + 5_000L;
            while (rtActive.state() != RuntimeState.CLOSING
                    && rtActive.state() != RuntimeState.CLOSED
                    && System.currentTimeMillis() < waitDeadline) {
                Thread.sleep(5);
            }
            release.countDown();

            Throwable thrown = compactErr.get(5, TimeUnit.SECONDS);
            JaException ja = assertInstanceOf(JaException.class, thrown);
            assertEquals(JaErrorCode.RUN_ADMISSION_OUTCOME_UNKNOWN, ja.errorCode());
            closeFuture.get(5, TimeUnit.SECONDS);

            StoredRun durable = activeStore.listRuns(skActive).getFirst();
            assertEquals(RunState.RUNNING, durable.state());
            assertEquals(JaErrorCode.RUN_ADMISSION_OUTCOME_UNKNOWN.code(), durable.errorCode());
            assertTrue(durable.accounting().unknownUsagePresent());
        } finally {
            release.countDown();
            rtActive.close(Duration.ofMillis(100));
        }
    }

    @Test
    void wave9P103AndP203RecoveryRejectionPreservesManualCompactionMetadataAndErrorCode()
            throws Exception {
        ModelRef model = ModelRef.mock("m-w9-p103");
        InMemoryAgentStore store = new InMemoryAgentStore(Clock.fixed(T0, ZoneOffset.UTC));
        SessionKey sk = new SessionKey("t1", "u1", "s-w9-p103");
        SessionSnapshot header = store.create(sk, "p103", Map.of());
        RunKey rk = RunKey.of(sk, "r-w9-p103");
        RunProfile profile = RunProfile.defaults("p", model);
        RunProfileSnapshot snap = RunProfileSnapshot.fromProfile(
                profile, "1.0", RunFingerprints.profile(profile), sk);
        ExecutionFence fence = new ExecutionFence("node-a", 0L, T0.plusSeconds(60));
        JsonObject inProgressMeta = JsonObject.builder()
                .put("kind", "manual_compaction")
                .put("trigger", "MANUAL")
                .put("status", "IN_PROGRESS")
                .putNull("reason")
                .put("deadlineExceeded", false)
                .build();
        StoredRun initial = new StoredRun(
                rk, RunState.RUNNING, ExecutionPhase.FINALIZE_RUN, 0L, fence,
                null, null, snap, RunAccounting.ZERO.withUnknownUsage(), null, null,
                null, null, 0, JaErrorCode.RUN_ADMISSION_OUTCOME_UNKNOWN.code(),
                "Manual compaction interrupted", inProgressMeta, T0, T0, null);
        RunCheckpoint cp = new RunCheckpoint(
                rk, 0L, ExecutionPhase.FINALIZE_RUN, 0, header.tipEntryId(), null, null, snap,
                TurnSnapshot.initial(0), RunAccounting.ZERO.withUnknownUsage(),
                OutputProgress.none(), PendingQueues.empty());
        String opKey = "op-w9-p103";
        String fp = sha256Hex("MANUAL|");
        store.start(new StartRunCommand(
                sk, header.version(), header.tipEntryId(), EntryBatch.of(List.of()),
                initial, cp, opKey, fp, fence, List.of()));

        ExecutorService rejectingExecutor = new AbstractExecutorService() {
            @Override
            public void shutdown() {
            }

            @Override
            public List<Runnable> shutdownNow() {
                return List.of();
            }

            @Override
            public boolean isShutdown() {
                return false;
            }

            @Override
            public boolean isTerminated() {
                return false;
            }

            @Override
            public boolean awaitTermination(long timeout, TimeUnit unit) {
                return true;
            }

            @Override
            public void execute(Runnable command) {
                throw new RejectedExecutionException("executor saturated");
            }
        };

        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(model)
                .providerRegistry(new ProviderRegistry().register(new ScriptedMockProvider()))
                .store(store)
                .clock(Clock.fixed(T0, ZoneOffset.UTC))
                .autoRecovery(false)
                .build()) {
            ExecutionAdmissionController admission = new ExecutionAdmissionController(
                    ExecutionAdmissionPolicy.defaults());
            RunDispatcher dispatcher = new RunDispatcher(
                    store,
                    store,
                    runtime.runEngine(),
                    admission,
                    null,
                    rejectingExecutor,
                    Clock.fixed(T0, ZoneOffset.UTC),
                    () -> {});
            AgentSession session = runtime.openSession(sk);
            SessionLifecycle.SessionPermit sessionPermit =
                    session.lifecycle().acquire(SessionLifecycle.Operation.RUN);
            ExecutionAdmissionController.AdmissionPermit runPermit =
                    admission.tryAcquireRun(sk.tenantId()).orElseThrow();
            DefaultAgentRun<String> handle = new DefaultAgentRun<>(
                    rk, RunState.RUNNING, null, Clock.fixed(T0, ZoneOffset.UTC),
                    null, null, io.github.kongweiguang.ja.agent.tool.ToolCatalog::new,
                    "", List::of, null, null, null, null,
                    mode -> List.of(), mode -> List.of(), null, null, null, List.of());
            ExecutionSegment segment = new ExecutionSegment(
                    handle, fence, sessionPermit, runPermit, TraceContext.empty());
            AtomicReference<CommitResult> compensationRef = new AtomicReference<>();
            assertThrows(
                    java.util.concurrent.RejectedExecutionException.class,
                    () -> dispatcher.dispatch(
                            segment,
                            s -> {},
                            (s, e) -> {
                                throw new AssertionError("unexpected execution error");
                            },
                            (s, e, report) -> compensationRef.set(report.compensationCommit()),
                            s -> {}));
            CommitResult committed = compensationRef.get();
            assertNotNull(committed);
            assertEquals(RunState.FAILED, committed.run().state());
            assertEquals(JaErrorCode.EXECUTION_REJECTED.code(), committed.run().errorCode());
            assertEquals(
                    new io.github.kongweiguang.ja.ai.json.JsonString("manual_compaction"),
                    committed.run().terminalResultJson().get("kind"));

            // Replay must return FAILED (not SessionConflictException).
            CompactionOutcome replay = session.compact(
                    new CompactionRequest(CompactionTrigger.MANUAL, null, opKey));
            assertEquals(CompactionStatus.FAILED, replay.status());

            // Verify P2-03: completeFromCompensationCommit preserves EXECUTION_REJECTED code.
            DefaultAgentRun<String> obs = new DefaultAgentRun<>(
                    rk, RunState.RUNNING, null, Clock.fixed(T0, ZoneOffset.UTC),
                    null, null, io.github.kongweiguang.ja.agent.tool.ToolCatalog::new,
                    "", List::of, null, null, null, null,
                    mode -> List.of(), mode -> List.of(), null, null, null, List.of());
            java.lang.reflect.Method method = AgentSession.class.getDeclaredMethod(
                    "completeFromCompensationCommit",
                    DefaultAgentRun.class,
                    CommitResult.class,
                    Throwable.class);
            method.setAccessible(true);
            method.invoke(session, obs, committed, new RejectedExecutionException("executor saturated"));
            AgentResult<String> obsResult =
                    obs.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(RunState.FAILED, obsResult.state());
            assertEquals(JaErrorCode.EXECUTION_REJECTED, obsResult.failure().errorCode());
        }
    }

    @Test
    void wave9P106OwnerTerminalPublicationProtectedFromConcurrentReconcile() throws Exception {
        ModelRef model = ModelRef.mock("m-w9-p106");
        InMemoryAgentStore baseStore = new InMemoryAgentStore(Clock.fixed(T0, ZoneOffset.UTC));
        CountDownLatch finishCommitted = new CountDownLatch(1);
        CountDownLatch releaseFinish = new CountDownLatch(1);
        AgentStore pausingStore = (AgentStore) Proxy.newProxyInstance(
                AgentStore.class.getClassLoader(),
                new Class<?>[] { AgentStore.class },
                (proxy, method, args) -> {
                    Object res = invokeStore(baseStore, method, args);
                    if ("commit".equals(method.getName())
                            && args != null
                            && args.length == 1
                            && args[0] instanceof RunCommit.FinishRun) {
                        finishCommitted.countDown();
                        try {
                            releaseFinish.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    return res;
                });

        List<LiveRunEvent> liveEvents = new CopyOnWriteArrayList<>();
        CountDownLatch terminalPublished = new CountDownLatch(1);
        LiveEventChannel capturingChannel = new LiveEventChannel() {
            @Override
            public void publish(RunKey key, LiveRunEvent event) {
                liveEvents.add(event);
                if (event.event() instanceof AgentEvent.RunCompleted
                        || event.event() instanceof AgentEvent.RunFailed) {
                    terminalPublished.countDown();
                }
            }

            @Override
            public AutoCloseable subscribe(RunKey key, EventSubscriber<LiveRunEvent> subscriber) {
                return () -> {
                    // No-op test stub.
                };
            }
        };

        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(model)
                .providerRegistry(new ProviderRegistry()
                        .register(new ScriptedMockProvider().enqueueText("owner-done")))
                .store(pausingStore)
                .liveEventChannel(capturingChannel)
                .clock(Clock.fixed(T0, ZoneOffset.UTC))
                .autoRecovery(false)
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun<String> run = session.prompt("hello");
            assertTrue(finishCommitted.await(5, TimeUnit.SECONDS));

            // Concurrent reconcile on the owning runtime must NOT steal/silently complete the active segment.
            assertEquals(0, session.reconcileLocalHandles());

            releaseFinish.countDown();
            AgentResult<String> result = run.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(RunState.COMPLETED, result.state());
            assertTrue(terminalPublished.await(5, TimeUnit.SECONDS));

            List<LiveRunEvent> terminals = liveEvents.stream()
                    .filter(ev -> ev.runKey().equals(run.runKey()))
                    .filter(ev -> ev.event() instanceof AgentEvent.RunCompleted
                            || ev.event() instanceof AgentEvent.RunFailed)
                    .toList();
            assertEquals(1, terminals.size());
            assertTrue(terminals.getFirst().hasJournalCursor());
        } finally {
            releaseFinish.countDown();
        }
    }

    @Test
    void wave9P107ThrowingResolveTerminalRunAndExplicitChildContractRestoration() throws Exception {
        ModelRef model = ModelRef.mock("m-w9-p107");
        RunProfile profile = RunProfile.builder("p-w9-p107", model)
                .subRunPolicy(new SubRunPolicy(2, 4, false, java.util.Set.of()))
                .build();
        InMemoryAgentStore store = new InMemoryAgentStore(Clock.fixed(T0, ZoneOffset.UTC));
        SessionKey parentSk = new SessionKey("t1", "u1", "parent-w9-p107");
        SessionSnapshot parentHeader = store.create(parentSk, "parent", Map.of());
        RunKey parentRunKey = RunKey.of(parentSk, "r-parent-w9-p107");
        RunProfileSnapshot parentSnap = RunProfileSnapshot.fromProfile(
                profile, "1.0", RunFingerprints.profile(profile), parentSk);
        ExecutionFence parentFence = new ExecutionFence("rt-1", 0L, T0.plus(Duration.ofMinutes(5)));
        store.start(new StartRunCommand(
                parentSk, parentHeader.version(), parentHeader.tipEntryId(),
                EntryBatch.of(List.of()),
                new StoredRun(
                        parentRunKey, RunState.RUNNING, ExecutionPhase.PREPARE_TURN, 0L,
                        parentFence, null, null, parentSnap, RunAccounting.ZERO,
                        null, null, null, null, 0, null, null, null, T0, T0, null),
                new RunCheckpoint(
                        parentRunKey, 0L, ExecutionPhase.PREPARE_TURN, 0,
                        parentHeader.tipEntryId(), null, null, parentSnap,
                        TurnSnapshot.initial(0), RunAccounting.ZERO,
                        OutputProgress.none(), PendingQueues.empty()),
                "op-parent-w9-p107", "fp-parent-w9-p107", parentFence, List.of()));

        // Part A: throwing resolveTerminalRun settles managedStage exceptionally and cleans up activeChildren.
        DefaultSubRunExecutor.SubRunRuntimeAdapter throwingAdapter =
                new DefaultSubRunExecutor.SubRunRuntimeAdapter() {
                    @Override
                    public Optional<RunProfile> resolveProfile(String profileId) {
                        return Optional.of(profile);
                    }

                    @Override
                    public <T> CompletionStage<ChildRunResult<T>> startChildSessionRun(
                            ChildRunAdmission admission,
                            UserMessage taskMessage,
                            RunProfileSnapshot effectiveProfile,
                            OutputContract<T> output,
                            CancellationTokenSource childCancellation) {
                        StoredRun child = admission.initialRun();
                        SessionSnapshot ch = store.find(child.sessionKey()).orElseThrow();
                        StoredRun running = store.commit(new RunCommit.AdvancePhase(
                                child.key(), child.revision(), ch.tipEntryId(), admission.fence(),
                                ExecutionPhase.FINALIZE_RUN, RunState.RUNNING,
                                new RunCheckpoint(
                                        child.key(), child.revision() + 1L,
                                        ExecutionPhase.FINALIZE_RUN, 0, ch.tipEntryId(),
                                        null, null, child.profile(), TurnSnapshot.initial(0),
                                        RunAccounting.ZERO, OutputProgress.none(),
                                        PendingQueues.empty()),
                                List.of())).run();
                        StoredRun completed = new StoredRun(
                                child.key(), RunState.COMPLETED, ExecutionPhase.FINALIZE_RUN,
                                running.revision() + 1L, null, null, null, running.profile(),
                                running.accounting(), null, null, running.parentSessionId(),
                                running.parentRunId(), running.subrunDepth(), null, null, null,
                                running.createdAt(), T0, T0);
                        store.commit(new RunCommit.FinishRun(
                                child.key(), running.revision(), ch.tipEntryId(),
                                admission.fence(), EntryBatch.of(List.of()), completed,
                                null, null, null, List.of()));
                        return CompletableFuture.failedFuture(new RuntimeException("ack lost"));
                    }

                    @Override
                    public Optional<StoredRun> findRun(RunKey runKey) {
                        return store.findRun(runKey);
                    }

                    @Override
                    public <T> AgentResult<T> resolveTerminalRun(
                            StoredRun stored, OutputContract<T> output) {
                        throw new IllegalStateException("resolver exploded");
                    }

                    @Override
                    public void abortRun(RunKey runKey, String reason) {
                    }
                };
        DefaultSubRunExecutor throwingExecutor = new DefaultSubRunExecutor(
                store, store, throwingAdapter, Clock.fixed(T0, ZoneOffset.UTC),
                "rt-1", Duration.ofMinutes(1));
        ChildRunHandle<String> handle = throwingExecutor.spawn(
                parentRunKey, parentSnap, 0, ChildRunRequest.isolated("boom"),
                CancellationToken.none());
        ExecutionException thrown = assertThrows(
                ExecutionException.class,
                () -> handle.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        assertInstanceOf(IllegalStateException.class, thrown.getCause());
        assertEquals("resolver exploded", thrown.getCause().getMessage());
        java.lang.reflect.Field activeField =
                DefaultSubRunExecutor.class.getDeclaredField("activeChildren");
        activeField.setAccessible(true);
        assertTrue(((Map<?, ?>) activeField.get(throwingExecutor)).isEmpty());

        // Part B: unclaimed-child & queued-shutdown recovery restore explicit unregistered OutputContract<OrderSummary>.
        OutputContract<OrderSummary> orderContract = new OutputContract<>(
                "unregistered-order-contract",
                OrderSummary.class,
                JsonObject.builder()
                        .put("type", "object")
                        .put("properties", JsonObject.builder()
                                .put("orderId", JsonObject.builder().put("type", "string").build())
                                .put("totalCents", JsonObject.builder().put("type", "integer").build())
                                .build())
                        .put("required", io.github.kongweiguang.ja.ai.json.JsonArray.of(
                                new io.github.kongweiguang.ja.ai.json.JsonString("orderId"),
                                new io.github.kongweiguang.ja.ai.json.JsonString("totalCents")))
                        .put("additionalProperties", false)
                        .build(),
                OutputStrategyMode.TOOL_FALLBACK,
                1);
        JsonObject terminalJson = JsonObject.builder()
                .put("orderId", "ORD-77")
                .put("totalCents", 1234L)
                .build();
        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(model)
                .profile(profile)
                .defaultProfile(profile.id())
                .providerRegistry(new ProviderRegistry().register(new ScriptedMockProvider()))
                .store(store)
                .admissionPolicy(new ExecutionAdmissionPolicy(1, 1, 2, 2, Duration.ofSeconds(1)))
                .clock(Clock.fixed(T0, ZoneOffset.UTC))
                .autoRecovery(false)
                .build()) {
            SessionKey childSk = new SessionKey("t1", "u1", "child-w9-p107-unclaimed");
            store.create(childSk, "child", Map.of());
            RunKey childRk = RunKey.of(childSk, "r-child-w9-p107-unclaimed");
            RunProfileSnapshot childSnap = RunProfileSnapshot.fromProfile(
                    profile, "1.0", RunFingerprints.profile(profile), childSk);
            ExecutionFence validSetupFence = new ExecutionFence("peer", 0L, T0.plusSeconds(60));
            ExecutionFence expiredFence = new ExecutionFence("peer", 0L, T0.minusSeconds(10));
            StoredRun acceptedChild = new StoredRun(
                    childRk, RunState.RUNNING, ExecutionPhase.PREPARE_TURN, 0L,
                    validSetupFence, null, null, childSnap, RunAccounting.ZERO,
                    orderContract.id(), orderContract.fingerprint(),
                    parentSk.sessionId(), parentRunKey.runId(), 1,
                    null, null, null, T0, T0, null);
            StoredRun completed = new StoredRun(
                    childRk, RunState.COMPLETED, ExecutionPhase.FINALIZE_RUN, 1L, null,
                    null, null, childSnap, RunAccounting.ZERO,
                    orderContract.id(), orderContract.fingerprint(),
                    parentSk.sessionId(), parentRunKey.runId(), 1, null, null, terminalJson,
                    T0, T0, T0);
            SessionSnapshot ch = store.find(childSk).orElseThrow();
            store.start(new StartRunCommand(
                    childSk, ch.version(), ch.tipEntryId(), EntryBatch.of(List.of()),
                    acceptedChild,
                    new RunCheckpoint(
                            childRk, 0L, ExecutionPhase.PREPARE_TURN, 0, ch.tipEntryId(),
                            null, null, childSnap, TurnSnapshot.initial(0), RunAccounting.ZERO,
                            OutputProgress.none(), PendingQueues.empty()),
                    "op-child-w9-p107", "fp-child-w9-p107", validSetupFence, List.of()));
            store.commit(new RunCommit.FinishRun(
                    childRk, 0L, ch.tipEntryId(), validSetupFence, EntryBatch.of(List.of()),
                    completed, null, null, terminalJson, List.of()));

            StoredRun acceptedChildExpired = new StoredRun(
                    childRk, RunState.ACCEPTED, ExecutionPhase.PREPARE_TURN, 0L,
                    expiredFence, null, null, childSnap, RunAccounting.ZERO,
                    orderContract.id(), orderContract.fingerprint(),
                    parentSk.sessionId(), parentRunKey.runId(), 1,
                    null, null, null, T0, T0, null);
            ChildRunAdmission admission = ChildRunAdmission.prepare(
                    parentRunKey, 4, childSk, "child", Map.of(),
                    new InitialContextSeed(parentSk, parentRunKey.runId(), 0L, null,
                            List.of(), null, 1, T0),
                    List.of(), List.of(UserMessage.text("order")), acceptedChildExpired,
                    tip -> new RunCheckpoint(
                            childRk, 0L, ExecutionPhase.PREPARE_TURN, 0, tip,
                            null, null, childSnap, TurnSnapshot.initial(0), RunAccounting.ZERO,
                            OutputProgress.none(), PendingQueues.empty()),
                    "op-child-w9-p107-adm", "fp-adm", expiredFence, List.of(), T0,
                    ChildRunAdmission::decodeBase64);
            AgentSession childSession = runtime.getSession(childSk);
            ExecutionAdmissionController.AdmissionPermit permit =
                    runtime.admissionController().tryAcquireRun("t1").orElseThrow();
            ChildRunResult<OrderSummary> unclaimedResult = childSession
                    .startChildRunWithPermit(
                            admission, childSnap, orderContract, new CancellationTokenSource(), permit)
                    .toCompletableFuture()
                    .get(5, TimeUnit.SECONDS);
            assertEquals(RunState.COMPLETED, unclaimedResult.terminalState());
            assertEquals(new OrderSummary("ORD-77", 1234), unclaimedResult.value());

            // Queued-shutdown recovery via AgentRuntime.completePendingChildOnShutdown.
            java.lang.reflect.Method enqueueMethod = AgentRuntime.class.getDeclaredMethod(
                    "enqueuePendingChild",
                    ChildRunAdmission.class,
                    RunProfileSnapshot.class,
                    OutputContract.class,
                    CancellationTokenSource.class);
            enqueueMethod.setAccessible(true);
            try (ExecutionAdmissionController.AdmissionPermit blocker =
                    runtime.admissionController().tryAcquireRun("t1").orElseThrow()) {
                // Close runtime while child is queued and already COMPLETED in store.
                @SuppressWarnings("unchecked")
                CompletionStage<ChildRunResult<OrderSummary>> queuedStage =
                        (CompletionStage<ChildRunResult<OrderSummary>>) enqueueMethod.invoke(
                                runtime, admission, childSnap, orderContract, new CancellationTokenSource());
                runtime.close(Duration.ZERO);
                ChildRunResult<OrderSummary> shutdownResult =
                        queuedStage.toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertEquals(RunState.COMPLETED, shutdownResult.terminalState());
                assertEquals(new OrderSummary("ORD-77", 1234), shutdownResult.value());
            }
        }
    }

    @Test
    void wave9P108aParentCancelAfterAdmissionPersistsDurableRequestCancel() {
        ModelRef model = ModelRef.mock("m-w9-p108a");
        RunProfile profile = RunProfile.builder("p-w9-p108a", model)
                .subRunPolicy(new SubRunPolicy(2, 4, false, java.util.Set.of()))
                .build();
        InMemoryAgentStore baseStore = new InMemoryAgentStore(Clock.fixed(T0, ZoneOffset.UTC));
        SessionKey parentSk = new SessionKey("t1", "u1", "parent-w9-p108a");
        SessionSnapshot parentHeader = baseStore.create(parentSk, "parent", Map.of());
        RunKey parentRunKey = RunKey.of(parentSk, "r-parent-w9-p108a");
        RunProfileSnapshot parentSnap = RunProfileSnapshot.fromProfile(
                profile, "1.0", RunFingerprints.profile(profile), parentSk);
        ExecutionFence parentFence = new ExecutionFence("rt-1", 0L, T0.plus(Duration.ofMinutes(5)));
        baseStore.start(new StartRunCommand(
                parentSk, parentHeader.version(), parentHeader.tipEntryId(),
                EntryBatch.of(List.of()),
                new StoredRun(
                        parentRunKey, RunState.RUNNING, ExecutionPhase.PREPARE_TURN, 0L,
                        parentFence, null, null, parentSnap, RunAccounting.ZERO,
                        null, null, null, null, 0, null, null, null, T0, T0, null),
                new RunCheckpoint(
                        parentRunKey, 0L, ExecutionPhase.PREPARE_TURN, 0,
                        parentHeader.tipEntryId(), null, null, parentSnap,
                        TurnSnapshot.initial(0), RunAccounting.ZERO,
                        OutputProgress.none(), PendingQueues.empty()),
                "op-parent-w9-p108a", "fp-parent-w9-p108a", parentFence, List.of()));

        CancellationTokenSource parentCancel = new CancellationTokenSource();
        AtomicReference<RunKey> admittedChild = new AtomicReference<>();
        AgentStore cancelOnAdmitStore = (AgentStore) Proxy.newProxyInstance(
                AgentStore.class.getClassLoader(),
                new Class<?>[] { AgentStore.class },
                (proxy, method, args) -> {
                    Object res = invokeStore(baseStore, method, args);
                    if ("admitChildRun".equals(method.getName())
                            && res instanceof Optional<?> opt
                            && opt.isPresent()
                            && opt.get() instanceof CommitResult cr) {
                        admittedChild.set(cr.run().key());
                        parentCancel.cancel("parent aborted");
                    }
                    return res;
                });

        DefaultSubRunExecutor.SubRunRuntimeAdapter adapter =
                new DefaultSubRunExecutor.SubRunRuntimeAdapter() {
                    @Override
                    public Optional<RunProfile> resolveProfile(String profileId) {
                        return Optional.of(profile);
                    }

                    @Override
                    public <T> CompletionStage<ChildRunResult<T>> startChildSessionRun(
                            ChildRunAdmission admission,
                            UserMessage taskMessage,
                            RunProfileSnapshot effectiveProfile,
                            OutputContract<T> output,
                            CancellationTokenSource childCancellation) {
                        throw new AssertionError("should not dispatch cancelled child");
                    }

                    @Override
                    public Optional<StoredRun> findRun(RunKey runKey) {
                        return baseStore.findRun(runKey);
                    }

                    @Override
                    public <T> AgentResult<T> resolveTerminalRun(
                            StoredRun stored, OutputContract<T> output) {
                        return new StoredRunResultResolver(baseStore, id -> Optional.empty())
                                .resolve(stored, output);
                    }

                    @Override
                    public void abortRun(RunKey runKey, String reason) {
                        // Simulate uncached child session where abortRun is a no-op.
                    }
                };
        DefaultSubRunExecutor executor = new DefaultSubRunExecutor(
                cancelOnAdmitStore, cancelOnAdmitStore, adapter,
                Clock.fixed(T0, ZoneOffset.UTC), "rt-1", Duration.ofMinutes(1));
        JaException err = assertThrows(
                JaException.class,
                () -> executor.spawn(
                        parentRunKey, parentSnap, 0,
                        ChildRunRequest.isolated("child"), parentCancel));
        assertEquals(JaErrorCode.RUN_ADMISSION_OUTCOME_UNKNOWN, err.errorCode());
        StoredRun storedChild = baseStore.findRun(admittedChild.get()).orElseThrow();
        assertTrue(storedChild.isCancelRequested() || storedChild.state() == RunState.CANCEL_REQUESTED);
        parentCancel.close();
    }

    @Test
    void wave9P108bDrainingHandoffAndDelegateSubtaskOutcomeUnknown() throws Exception {
        ModelRef model = ModelRef.mock("m-w9-p108b");
        RunProfile profile = RunProfile.builder("p-w9-p108b", model)
                .subRunPolicy(new SubRunPolicy(2, 4, false, java.util.Set.of()))
                .build();
        InMemoryAgentStore baseStore = new InMemoryAgentStore(Clock.fixed(T0, ZoneOffset.UTC));
        SessionKey parentSk = new SessionKey("t1", "u1", "parent-w9-p108b");
        SessionSnapshot parentHeader = baseStore.create(parentSk, "parent", Map.of());
        RunKey parentRunKey = RunKey.of(parentSk, "r-parent-w9-p108b");
        RunProfileSnapshot parentSnap = RunProfileSnapshot.fromProfile(
                profile, "1.0", RunFingerprints.profile(profile), parentSk);
        ExecutionFence parentFence = new ExecutionFence("rt-1", 0L, T0.plus(Duration.ofMinutes(5)));
        baseStore.start(new StartRunCommand(
                parentSk, parentHeader.version(), parentHeader.tipEntryId(),
                EntryBatch.of(List.of()),
                new StoredRun(
                        parentRunKey, RunState.RUNNING, ExecutionPhase.PREPARE_TURN, 0L,
                        parentFence, null, null, parentSnap, RunAccounting.ZERO,
                        null, null, null, null, 0, null, null, null, T0, T0, null),
                new RunCheckpoint(
                        parentRunKey, 0L, ExecutionPhase.PREPARE_TURN, 0,
                        parentHeader.tipEntryId(), null, null, parentSnap,
                        TurnSnapshot.initial(0), RunAccounting.ZERO,
                        OutputProgress.none(), PendingQueues.empty()),
                "op-parent-w9-p108b", "fp-parent-w9-p108b", parentFence, List.of()));

        // Part A: DelegateSubtaskTool converts C0409 into ToolOutcomeUnknownException.
        SubRunExecutor unknownExecutor = new SubRunExecutor() {
            @Override
            public <T> ChildRunHandle<T> spawn(
                    RunKey p, RunProfileSnapshot pp, int d,
                    ChildRunRequest<T> r, CancellationToken c) {
                throw JaException.runAdmissionOutcomeUnknown("forced shutdown after admit");
            }

            @Override
            public ChildWaitResult waitForChildren(
                    RunKey p, List<RunKey> c, boolean all, Duration t, CancellationToken ct) {
                throw new AssertionError("unused");
            }

            @Override
            public CancelResult cancelChild(RunKey p, CancelRequest r) {
                throw new AssertionError("unused");
            }

            @Override
            public Optional<ChildRunResult<?>> getChildResult(RunKey p, RunKey c) {
                return Optional.empty();
            }
        };
        DelegateSubtaskTool tool = new DelegateSubtaskTool(
                unknownExecutor,
                rk -> Optional.of(new io.github.kongweiguang.ja.agent.subrun.SubRunParentScope(parentSnap, 0)));
        ToolCallContext ctx = new ToolCallContext(
                parentSk, parentRunKey, "call-1", "exec-1", 0,
                CancellationToken.none(), ToolUpdateSink.noop());
        assertThrows(
                io.github.kongweiguang.ja.agent.tool.ToolOutcomeUnknownException.class,
                () -> tool.execute(
                        ctx,
                        JsonObject.builder().put("task", "run subtask").build(),
                        CancellationToken.none(),
                        ToolUpdateSink.noop()));

        // Part B: graceful DRAINING starting right after admitChildRun allows child handoff to finish cleanly.
        CountDownLatch admittedLatch = new CountDownLatch(1);
        CountDownLatch releaseLatch = new CountDownLatch(1);
        AgentStore drainPauseStore = (AgentStore) Proxy.newProxyInstance(
                AgentStore.class.getClassLoader(),
                new Class<?>[] { AgentStore.class },
                (proxy, method, args) -> {
                    Object res = invokeStore(baseStore, method, args);
                    if ("admitChildRun".equals(method.getName())
                            && res instanceof Optional<?> opt
                            && opt.isPresent()) {
                        admittedLatch.countDown();
                        try {
                            releaseLatch.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    return res;
                });
        try (AgentRuntime rt = AgentRuntime.builder()
                .model(model)
                .profile(profile)
                .defaultProfile(profile.id())
                .providerRegistry(new ProviderRegistry()
                        .register(new ScriptedMockProvider().enqueueText("drained-child-ok")))
                .store(drainPauseStore)
                .clock(Clock.fixed(T0, ZoneOffset.UTC))
                .autoRecovery(false)
                .build()) {
            CompletableFuture<ChildRunHandle<String>> spawnFuture = CompletableFuture.supplyAsync(
                    () -> rt.subRunExecutor().spawn(
                            parentRunKey, parentSnap, 0,
                            ChildRunRequest.isolated("child-drain-handoff"),
                            CancellationToken.none()));
            assertTrue(admittedLatch.await(5, TimeUnit.SECONDS));

            CompletableFuture<DrainResult> drainFuture =
                    CompletableFuture.supplyAsync(() -> rt.drain(Duration.ofSeconds(5)));
            long waitDeadline = System.currentTimeMillis() + 5_000L;
            while (rt.state() == RuntimeState.RUNNING && System.currentTimeMillis() < waitDeadline) {
                Thread.sleep(5);
            }
            assertEquals(RuntimeState.DRAINING, rt.state());
            releaseLatch.countDown();

            ChildRunHandle<String> childHandle = spawnFuture.get(5, TimeUnit.SECONDS);
            ChildRunResult<String> childResult =
                    childHandle.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(RunState.COMPLETED, childResult.terminalState());
            assertTrue(drainFuture.get(5, TimeUnit.SECONDS).drained());
        } finally {
            releaseLatch.countDown();
        }
    }

    @Test
    void wave9P108cQueuedChildRequeueRacingCloseSettlesWithoutStranding() throws Exception {
        ModelRef model = ModelRef.mock("m-w9-p108c");
        RunProfile profile = RunProfile.builder("p-w9-p108c", model)
                .subRunPolicy(new SubRunPolicy(2, 4, false, java.util.Set.of()))
                .build();
        InMemoryAgentStore store = new InMemoryAgentStore(Clock.fixed(T0, ZoneOffset.UTC));
        SessionKey parentSk = new SessionKey("t1", "u1", "parent-w9-p108c");
        SessionSnapshot parentHeader = store.create(parentSk, "parent", Map.of());
        RunKey parentRunKey = RunKey.of(parentSk, "r-parent-w9-p108c");
        RunProfileSnapshot parentSnap = RunProfileSnapshot.fromProfile(
                profile, "1.0", RunFingerprints.profile(profile), parentSk);
        ExecutionFence fence = new ExecutionFence("rt-1", 0L, T0.plus(Duration.ofMinutes(5)));
        store.start(new StartRunCommand(
                parentSk, parentHeader.version(), parentHeader.tipEntryId(),
                EntryBatch.of(List.of()),
                new StoredRun(
                        parentRunKey, RunState.RUNNING, ExecutionPhase.PREPARE_TURN, 0L,
                        fence, null, null, parentSnap, RunAccounting.ZERO,
                        null, null, null, null, 0, null, null, null, T0, T0, null),
                new RunCheckpoint(
                        parentRunKey, 0L, ExecutionPhase.PREPARE_TURN, 0,
                        parentHeader.tipEntryId(), null, null, parentSnap,
                        TurnSnapshot.initial(0), RunAccounting.ZERO,
                        OutputProgress.none(), PendingQueues.empty()),
                "op-parent-w9-p108c", "fp-parent-w9-p108c", fence, List.of()));

        try (AgentRuntime rt = AgentRuntime.builder()
                .model(model)
                .profile(profile)
                .defaultProfile(profile.id())
                .providerRegistry(new ProviderRegistry().register(new ScriptedMockProvider()))
                .store(store)
                .admissionPolicy(new ExecutionAdmissionPolicy(1, 1, 2, 2, Duration.ofSeconds(1)))
                .clock(Clock.fixed(T0, ZoneOffset.UTC))
                .autoRecovery(false)
                .build()) {
            SessionKey childSk = new SessionKey("t1", "u1", "child-w9-p108c");
            RunKey childRk = RunKey.of(childSk, "r-child-w9-p108c");
            RunProfileSnapshot childSnap = RunProfileSnapshot.fromProfile(
                    profile, "1.0", RunFingerprints.profile(profile), childSk);
            StoredRun childRun = new StoredRun(
                    childRk, RunState.ACCEPTED, ExecutionPhase.PREPARE_TURN, 0L,
                    fence, null, null, childSnap, RunAccounting.ZERO,
                    null, null, parentSk.sessionId(), parentRunKey.runId(), 1,
                    null, null, null, T0, T0, null);
            ChildRunAdmission admission = ChildRunAdmission.prepare(
                    parentRunKey, 4, childSk, "child", Map.of(),
                    new InitialContextSeed(parentSk, parentRunKey.runId(), 0L, null,
                            List.of(), null, 1, T0),
                    List.of(), List.of(UserMessage.text("queued")), childRun,
                    tip -> new RunCheckpoint(
                            childRk, 0L, ExecutionPhase.PREPARE_TURN, 0, tip,
                            null, null, childSnap, TurnSnapshot.initial(0), RunAccounting.ZERO,
                            OutputProgress.none(), PendingQueues.empty()),
                    "op-child-w9-p108c", "fp-child-w9-p108c", fence, List.of(), T0,
                    ChildRunAdmission::decodeBase64);
            store.admitChildRun(admission);

            java.lang.reflect.Method enqueueMethod = AgentRuntime.class.getDeclaredMethod(
                    "enqueuePendingChild",
                    ChildRunAdmission.class,
                    RunProfileSnapshot.class,
                    OutputContract.class,
                    CancellationTokenSource.class);
            enqueueMethod.setAccessible(true);
            java.lang.reflect.Method drainMethod =
                    AgentRuntime.class.getDeclaredMethod("drainPendingChildDispatchesOnce");
            drainMethod.setAccessible(true);

            try (ExecutionAdmissionController.AdmissionPermit blocker =
                    rt.admissionController().tryAcquireRun("t1").orElseThrow()) {
                @SuppressWarnings("unchecked")
                CompletionStage<ChildRunResult<String>> stage =
                        (CompletionStage<ChildRunResult<String>>) enqueueMethod.invoke(
                                rt, admission, childSnap, null, new CancellationTokenSource());
                // Close runtime immediately while child has no free permit; drain must settle with C0409.
                rt.close(Duration.ZERO);
                drainMethod.invoke(rt);
                assertFailsWithCode(stage, JaErrorCode.RUN_ADMISSION_OUTCOME_UNKNOWN);
            }
        }
    }

    @Test
    void wave10P1W901PartiallyConsumedInitialLeaseRenewsSynchronouslyBeforeSummary() {
        ModelRef model = ModelRef.mock("m-w10-p1w901");
        ContextPolicy policy = new ContextPolicy(
                new ContextBudget(2_000, 200, 0.80, 1),
                true, 100, 100, 0.55, 100, 128, 4, true, true, 1);
        AtomicReference<Instant> nowRef = new AtomicReference<>(T0);
        Clock clock = mutableClock(nowRef);
        InMemoryAgentStore baseStore = new InMemoryAgentStore(clock);
        SessionKey sk = new SessionKey("t1", "u1", "s-w10-p1w901");
        seedCompactionHistory(baseStore, sk);

        AtomicInteger renewCalls = new AtomicInteger();
        AgentStore delayedReserveStore = (AgentStore) Proxy.newProxyInstance(
                AgentStore.class.getClassLoader(),
                new Class<?>[] { AgentStore.class },
                (proxy, method, args) -> {
                    if ("renew".equals(method.getName())
                            && args != null
                            && args.length == 3
                            && args[1] instanceof ExecutionFence fence) {
                        assertFalse(
                                fence.isExpiredAt(nowRef.get()),
                                "Synchronous renewal must run before initial lease expires");
                        renewCalls.incrementAndGet();
                    }
                    Object res = invokeStore(baseStore, method, args);
                    if ("start".equals(method.getName())) {
                        // Consume 25s of a 30s lease so remaining 5s <= 10s renewInterval.
                        nowRef.set(nowRef.get().plusSeconds(25));
                    }
                    return res;
                });

        AtomicBoolean strategySawRenewedFence = new AtomicBoolean();
        try (AgentRuntime rt = AgentRuntime.builder()
                .model(model)
                .providerRegistry(new ProviderRegistry().register(new ScriptedMockProvider()))
                .store(delayedReserveStore)
                .clock(clock)
                .executingClaimLease(Duration.ofSeconds(30))
                .compaction(policy, (tree, p, req, fixed, cur, src, cancel) -> {
                    assertTrue(
                            renewCalls.get() >= 1,
                            "Compaction lease must renew synchronously before entering summary");
                    strategySawRenewedFence.set(true);
                    // Advance past the original T0+30s lease expiry; renewed lease keeps ownership valid.
                    nowRef.set(T0.plusSeconds(35));
                    assertFalse(cancel.isCancelled());
                    return CompactionOutcome.skipped("renewed-ok");
                })
                .autoRecovery(false)
                .build()) {
            AgentSession session = rt.openSession(sk);
            CompactionOutcome outcome = session.compact(
                    new CompactionRequest(CompactionTrigger.MANUAL, null, "op-w10-p1w901"));
            assertEquals(CompactionStatus.SKIPPED, outcome.status());
            assertTrue(strategySawRenewedFence.get());
            assertTrue(renewCalls.get() >= 1);
            StoredRun persisted = baseStore.listRuns(sk).getFirst();
            assertEquals(RunState.COMPLETED, persisted.state());
            assertNull(persisted.errorCode());
        }
    }

    @Test
    void wave10P1W902CrossNodeReconciliationRestoresExplicitUnregisteredChildContract()
            throws Exception {
        ModelRef model = ModelRef.mock("m-w10-p1w902");
        RunProfile profile = RunProfile.builder("p-w10-p1w902", model)
                .subRunPolicy(new SubRunPolicy(2, 4, false, java.util.Set.of()))
                .build();
        InMemoryAgentStore store = new InMemoryAgentStore(Clock.fixed(T0, ZoneOffset.UTC));
        SessionKey parentSk = new SessionKey("t1", "u1", "parent-w10-p1w902");
        SessionSnapshot parentHeader = store.create(parentSk, "parent", Map.of());
        RunKey parentRunKey = RunKey.of(parentSk, "r-parent-w10-p1w902");
        RunProfileSnapshot parentSnap = RunProfileSnapshot.fromProfile(
                profile, "1.0", RunFingerprints.profile(profile), parentSk);
        ExecutionFence parentFence = new ExecutionFence("rt-a", 0L, T0.plus(Duration.ofMinutes(5)));
        store.start(new StartRunCommand(
                parentSk, parentHeader.version(), parentHeader.tipEntryId(),
                EntryBatch.of(List.of()),
                new StoredRun(
                        parentRunKey, RunState.RUNNING, ExecutionPhase.PREPARE_TURN, 0L,
                        parentFence, null, null, parentSnap, RunAccounting.ZERO,
                        null, null, null, null, 0, null, null, null, T0, T0, null),
                new RunCheckpoint(
                        parentRunKey, 0L, ExecutionPhase.PREPARE_TURN, 0,
                        parentHeader.tipEntryId(), null, null, parentSnap,
                        TurnSnapshot.initial(0), RunAccounting.ZERO,
                        OutputProgress.none(), PendingQueues.empty()),
                "op-parent-w10-p1w902", "fp-parent-w10-p1w902", parentFence, List.of()));

        OutputContract<OrderSummary> orderContract = new OutputContract<>(
                "unregistered-order-w10-p1w902",
                OrderSummary.class,
                JsonObject.builder()
                        .put("type", "object")
                        .put("properties", JsonObject.builder()
                                .put("orderId", JsonObject.builder().put("type", "string").build())
                                .put("totalCents", JsonObject.builder().put("type", "integer").build())
                                .build())
                        .put("required", io.github.kongweiguang.ja.ai.json.JsonArray.of(
                                new io.github.kongweiguang.ja.ai.json.JsonString("orderId"),
                                new io.github.kongweiguang.ja.ai.json.JsonString("totalCents")))
                        .put("additionalProperties", false)
                        .build(),
                OutputStrategyMode.TOOL_FALLBACK,
                1);
        AgentTool approveTool = new AgentTool() {
            @Override
            public ToolDefinition definition() {
                return new ToolDefinition(
                        "approve_w10_p1w902",
                        "Approval",
                        JsonObject.builder().put("type", "object").build());
            }

            @Override
            public CompletionStage<ToolResult> execute(
                    ToolCallContext context,
                    JsonObject args,
                    CancellationToken cancellation,
                    ToolUpdateSink updates) {
                return CompletableFuture.completedFuture(ToolResult.text("approved"));
            }

            @Override
            public ToolFlags flags() {
                return ToolFlags.builder()
                        .readOnly(true)
                        .concurrencySafe(true)
                        .requiresApproval(true)
                        .replayPolicy(ReplayPolicy.SAFE)
                        .build();
            }
        };
        ScriptedMockProvider providerA = new ScriptedMockProvider()
                .enqueueToolCall("tc-w10-p1w902", "approve_w10_p1w902", JsonObject.empty());
        ScriptedMockProvider providerB = new ScriptedMockProvider()
                .enqueueToolCall(
                        "call-order-w10-p1w902",
                        ToolFallbackStrategy.STRUCTURED_OUTPUT_TOOL,
                        JsonObject.builder()
                                .put("orderId", "ORD-W10")
                                .put("totalCents", 4567L)
                                .build())
                .enqueueText("order-done");

        // Runtime A intentionally does NOT register orderContract globally; Runtime B does.
        try (AgentRuntime rtA = AgentRuntime.builder()
                .model(model)
                .profile(profile)
                .defaultProfile(profile.id())
                .providerRegistry(new ProviderRegistry().register(providerA))
                .store(store)
                .tool(approveTool)
                .approvalPolicy(ApprovalPolicy.defaults())
                .clock(Clock.fixed(T0, ZoneOffset.UTC))
                .autoRecovery(false)
                .build();
                AgentRuntime rtB = AgentRuntime.builder()
                        .model(model)
                        .profile(profile)
                        .defaultProfile(profile.id())
                        .outputContract(orderContract)
                        .providerRegistry(new ProviderRegistry().register(providerB))
                        .store(store)
                        .tool(approveTool)
                        .approvalPolicy(ApprovalPolicy.defaults())
                        .clock(Clock.fixed(T0, ZoneOffset.UTC))
                        .autoRecovery(false)
                        .build()) {
            ChildRunRequest<OrderSummary> request = new ChildRunRequest<>(
                    null,
                    UserMessage.text("summarize order"),
                    null,
                    false,
                    orderContract);
            ChildRunHandle<OrderSummary> handle = rtA.subRunExecutor().spawn(
                    parentRunKey, parentSnap, 0, request, CancellationToken.none());
            RunKey childKey = handle.childRunKey();
            waitForState(store, childKey, RunState.SUSPENDED);

            SuspensionBatch batch = store.findOpen(childKey).orElseThrow();
            AgentSession sessionB = rtB.openSession(childKey.sessionKey());
            sessionB.submitSuspension(
                    childKey.runId(),
                    batch.batchId(),
                    new SuspensionSubmission(
                            batch.items().getFirst().itemId(),
                            batch.revision(),
                            "op-ans-w10-p1w902",
                            "user-1",
                            new ApprovalAnswer(true, "approved")));
            waitForState(store, childKey, RunState.COMPLETED);

            AgentSession childSessionA = rtA.getSession(childKey.sessionKey());
            assertTrue(childSessionA.reconcileLocalHandles() >= 1);

            ChildRunResult<OrderSummary> childResult =
                    handle.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(RunState.COMPLETED, childResult.terminalState());
            assertNull(childResult.failure());
            OrderSummary summary = assertInstanceOf(OrderSummary.class, childResult.value());
            assertEquals("ORD-W10", summary.orderId());
            assertEquals(4567, summary.totalCents());
        }
    }

    @Test
    void wave10P1W903AmbiguousChildAdmissionReconcilesOrSignalsOutcomeUnknown() throws Exception {
        ModelRef model = ModelRef.mock("m-w10-p1w903");
        RunProfile profile = RunProfile.builder("p-w10-p1w903", model)
                .subRunPolicy(new SubRunPolicy(2, 4, false, java.util.Set.of()))
                .build();
        InMemoryAgentStore baseStore = new InMemoryAgentStore(Clock.fixed(T0, ZoneOffset.UTC));
        SessionKey parentSk = new SessionKey("t1", "u1", "parent-w10-p1w903");
        SessionSnapshot parentHeader = baseStore.create(parentSk, "parent", Map.of());
        RunKey parentRunKey = RunKey.of(parentSk, "r-parent-w10-p1w903");
        RunProfileSnapshot parentSnap = RunProfileSnapshot.fromProfile(
                profile, "1.0", RunFingerprints.profile(profile), parentSk);
        ExecutionFence parentFence = new ExecutionFence("rt-1", 0L, T0.plus(Duration.ofMinutes(5)));
        baseStore.start(new StartRunCommand(
                parentSk, parentHeader.version(), parentHeader.tipEntryId(),
                EntryBatch.of(List.of()),
                new StoredRun(
                        parentRunKey, RunState.RUNNING, ExecutionPhase.PREPARE_TURN, 0L,
                        parentFence, null, null, parentSnap, RunAccounting.ZERO,
                        null, null, null, null, 0, null, null, null, T0, T0, null),
                new RunCheckpoint(
                        parentRunKey, 0L, ExecutionPhase.PREPARE_TURN, 0,
                        parentHeader.tipEntryId(), null, null, parentSnap,
                        TurnSnapshot.initial(0), RunAccounting.ZERO,
                        OutputProgress.none(), PendingQueues.empty()),
                "op-parent-w10-p1w903", "fp-parent-w10-p1w903", parentFence, List.of()));

        // Part A: admitChildRun commits then throws SessionStorageException while ownership stays valid.
        AtomicBoolean throwOnceOnAdmitA = new AtomicBoolean(true);
        AgentStore ackLostStoreA = (AgentStore) Proxy.newProxyInstance(
                AgentStore.class.getClassLoader(),
                new Class<?>[] { AgentStore.class },
                (proxy, method, args) -> {
                    Object res = invokeStore(baseStore, method, args);
                    if ("admitChildRun".equals(method.getName())
                            && throwOnceOnAdmitA.compareAndSet(true, false)) {
                        throw new io.github.kongweiguang.ja.agent.session.SessionStorageException(
                                "simulated ack loss after admit commit", null);
                    }
                    return res;
                });
        try (AgentRuntime rtA = AgentRuntime.builder()
                .model(model)
                .profile(profile)
                .defaultProfile(profile.id())
                .providerRegistry(new ProviderRegistry()
                        .register(new ScriptedMockProvider().enqueueText("recovered-child-ok")))
                .store(ackLostStoreA)
                .clock(Clock.fixed(T0, ZoneOffset.UTC))
                .autoRecovery(false)
                .build()) {
            ChildRunHandle<String> handle = rtA.subRunExecutor().spawn(
                    parentRunKey,
                    parentSnap,
                    0,
                    ChildRunRequest.isolated("recover-after-ambiguous-admit"),
                    CancellationToken.none());
            ChildRunResult<String> result =
                    handle.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(RunState.COMPLETED, result.terminalState());
            assertNull(result.failure());
        }

        // Part B: admitChildRun commits then throws SessionStorageException and findRun fails ->
        // DefaultSubRunExecutor throws C0409 carrying child id; DelegateSubtaskTool throws ToolOutcomeUnknownException.
        AtomicReference<String> admittedChildId = new AtomicReference<>();
        AgentStore unconfirmableStoreB = (AgentStore) Proxy.newProxyInstance(
                AgentStore.class.getClassLoader(),
                new Class<?>[] { AgentStore.class },
                (proxy, method, args) -> {
                    if ("admitChildRun".equals(method.getName())
                            && args != null
                            && args.length == 1
                            && args[0] instanceof ChildRunAdmission admission) {
                        admittedChildId.set(admission.initialRun().runId());
                        invokeStore(baseStore, method, args);
                        throw new io.github.kongweiguang.ja.agent.session.SessionStorageException(
                                "simulated ack loss after admit commit", null);
                    }
                    if ("findRun".equals(method.getName())
                            && args != null
                            && args.length == 1
                            && args[0] instanceof RunKey rk
                            && rk.runId().equals(admittedChildId.get())) {
                        throw new io.github.kongweiguang.ja.agent.session.SessionStorageException(
                                "simulated lookup outage", null);
                    }
                    return invokeStore(baseStore, method, args);
                });
        try (AgentRuntime rtB = AgentRuntime.builder()
                .model(model)
                .profile(profile)
                .defaultProfile(profile.id())
                .providerRegistry(new ProviderRegistry().register(new ScriptedMockProvider()))
                .store(unconfirmableStoreB)
                .clock(Clock.fixed(T0, ZoneOffset.UTC))
                .autoRecovery(false)
                .build()) {
            JaException spawnErr = assertThrows(
                    JaException.class,
                    () -> rtB.subRunExecutor().spawn(
                            parentRunKey,
                            parentSnap,
                            0,
                            ChildRunRequest.isolated("unconfirmable-admit"),
                            CancellationToken.none()));
            assertEquals(JaErrorCode.RUN_ADMISSION_OUTCOME_UNKNOWN, spawnErr.errorCode());
            assertNotNull(admittedChildId.get());
            assertTrue(
                    spawnErr.getMessage().contains(admittedChildId.get()),
                    "C0409 message must include child run id");

            DelegateSubtaskTool tool = new DelegateSubtaskTool(
                    rtB.subRunExecutor(),
                    rk -> Optional.of(
                            new io.github.kongweiguang.ja.agent.subrun.SubRunParentScope(
                                    parentSnap, 0)));
            ToolCallContext ctx = new ToolCallContext(
                    parentSk, parentRunKey, "call-w10-p1w903", "exec-w10-p1w903", 0,
                    CancellationToken.none(), ToolUpdateSink.noop());
            assertThrows(
                    io.github.kongweiguang.ja.agent.tool.ToolOutcomeUnknownException.class,
                    () -> tool.execute(
                            ctx,
                            JsonObject.builder().put("task", "ambiguous subtask").build(),
                            CancellationToken.none(),
                            ToolUpdateSink.noop()));
        }
    }

    @Test
    void wave10P1W904DrainWaitsWhileQueuedChildIsBetweenDequeueAndPermitAcquisition()
            throws Exception {
        ModelRef model = ModelRef.mock("m-w10-p1w904");
        RunProfile profile = RunProfile.builder("p-w10-p1w904", model)
                .subRunPolicy(new SubRunPolicy(2, 4, false, java.util.Set.of()))
                .build();
        InMemoryAgentStore store = new InMemoryAgentStore(Clock.fixed(T0, ZoneOffset.UTC));
        SessionKey parentSk = new SessionKey("t1", "u1", "parent-w10-p1w904");
        SessionSnapshot parentHeader = store.create(parentSk, "parent", Map.of());
        RunKey parentRunKey = RunKey.of(parentSk, "r-parent-w10-p1w904");
        RunProfileSnapshot parentSnap = RunProfileSnapshot.fromProfile(
                profile, "1.0", RunFingerprints.profile(profile), parentSk);
        ExecutionFence parentFence = new ExecutionFence("rt-1", 0L, T0.plus(Duration.ofMinutes(5)));
        store.start(new StartRunCommand(
                parentSk, parentHeader.version(), parentHeader.tipEntryId(),
                EntryBatch.of(List.of()),
                new StoredRun(
                        parentRunKey, RunState.RUNNING, ExecutionPhase.PREPARE_TURN, 0L,
                        parentFence, null, null, parentSnap, RunAccounting.ZERO,
                        null, null, null, null, 0, null, null, null, T0, T0, null),
                new RunCheckpoint(
                        parentRunKey, 0L, ExecutionPhase.PREPARE_TURN, 0,
                        parentHeader.tipEntryId(), null, null, parentSnap,
                        TurnSnapshot.initial(0), RunAccounting.ZERO,
                        OutputProgress.none(), PendingQueues.empty()),
                "op-parent-w10-p1w904", "fp-parent-w10-p1w904", parentFence, List.of()));

        try (AgentRuntime rt = AgentRuntime.builder()
                .model(model)
                .profile(profile)
                .defaultProfile(profile.id())
                .providerRegistry(new ProviderRegistry()
                        .register(new ScriptedMockProvider().enqueueText("after-drain-hook")))
                .store(store)
                .admissionPolicy(new ExecutionAdmissionPolicy(1, 1, 2, 2, Duration.ofSeconds(1)))
                .clock(Clock.fixed(T0, ZoneOffset.UTC))
                .autoRecovery(false)
                .build()) {
            SessionKey childSk = new SessionKey("t1", "u1", "child-w10-p1w904");
            RunKey childRk = RunKey.of(childSk, "r-child-w10-p1w904");
            RunProfileSnapshot childSnap = RunProfileSnapshot.fromProfile(
                    profile, "1.0", RunFingerprints.profile(profile), childSk);
            ExecutionFence childFence =
                    new ExecutionFence(rt.instanceId(), 0L, T0.plus(Duration.ofMinutes(5)));
            StoredRun childRun = new StoredRun(
                    childRk, RunState.ACCEPTED, ExecutionPhase.PREPARE_TURN, 0L,
                    childFence, null, null, childSnap, RunAccounting.ZERO,
                    null, null, parentSk.sessionId(), parentRunKey.runId(), 1,
                    null, null, null, T0, T0, null);
            ChildRunAdmission admission = ChildRunAdmission.prepare(
                    parentRunKey, 4, childSk, "child", Map.of(),
                    new InitialContextSeed(parentSk, parentRunKey.runId(), 0L, null,
                            List.of(), null, 1, T0),
                    List.of(), List.of(UserMessage.text("queued-between-dequeue-and-permit")),
                    childRun,
                    tip -> new RunCheckpoint(
                            childRk, 0L, ExecutionPhase.PREPARE_TURN, 0, tip,
                            null, null, childSnap, TurnSnapshot.initial(0), RunAccounting.ZERO,
                            OutputProgress.none(), PendingQueues.empty()),
                    "op-child-w10-p1w904", "fp-child-w10-p1w904", childFence, List.of(), T0,
                    ChildRunAdmission::decodeBase64);
            store.admitChildRun(admission);

            java.lang.reflect.Method enqueueMethod = AgentRuntime.class.getDeclaredMethod(
                    "enqueuePendingChild",
                    ChildRunAdmission.class,
                    RunProfileSnapshot.class,
                    OutputContract.class,
                    CancellationTokenSource.class);
            enqueueMethod.setAccessible(true);

            AtomicBoolean hookFired = new AtomicBoolean();
            CountDownLatch enteredHook = new CountDownLatch(1);
            CountDownLatch releaseHook = new CountDownLatch(1);
            rt.pendingChildPollHook = () -> {
                if (hookFired.compareAndSet(false, true)) {
                    enteredHook.countDown();
                    try {
                        releaseHook.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                }
            };
            ExecutionAdmissionController.AdmissionPermit blocker =
                    rt.admissionController().tryAcquireRun("t1").orElseThrow();
            try {
                CompletableFuture<CompletionStage<ChildRunResult<String>>> enqueueFuture =
                        CompletableFuture.supplyAsync(() -> {
                            try {
                                @SuppressWarnings("unchecked")
                                CompletionStage<ChildRunResult<String>> stage =
                                        (CompletionStage<ChildRunResult<String>>)
                                                enqueueMethod.invoke(
                                                        rt,
                                                        admission,
                                                        childSnap,
                                                        null,
                                                        new CancellationTokenSource());
                                return stage;
                            } catch (Exception error) {
                                throw new RuntimeException(error);
                            }
                        });
                assertTrue(enteredHook.await(5, TimeUnit.SECONDS));
                // Release blocker while the dequeued child is paused before permit acquisition:
                // queue is empty and activeGlobalRuns is 0, yet drain() MUST NOT report drained=true.
                blocker.close();
                blocker = null;

                DrainResult midDrain = rt.drain(Duration.ofMillis(80));
                assertFalse(midDrain.drained());

                releaseHook.countDown();
                CompletionStage<ChildRunResult<String>> stage =
                        enqueueFuture.get(5, TimeUnit.SECONDS);
                ChildRunResult<String> childResult =
                        stage.toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertEquals(RunState.COMPLETED, childResult.terminalState());
                assertTrue(rt.drain(Duration.ofSeconds(5)).drained());
            } finally {
                rt.pendingChildPollHook = null;
                releaseHook.countDown();
                if (blocker != null) {
                    blocker.close();
                }
            }
        }
    }

    private static Object invokeStore(
            AgentStore target, java.lang.reflect.Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException error) {
            throw error.getCause();
        }
    }

    private static String sha256Hex(String input) throws Exception {
        java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
        return java.util.HexFormat.of().formatHex(
                digest.digest(input.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    /** Returns whether a model request contains the expected user-visible text. */
    private static boolean containsUserText(CompletionRequest request, String needle) {
        return request.messages().stream()
                .filter(UserMessage.class::isInstance)
                .map(UserMessage.class::cast)
                .anyMatch(message -> containsUserTextInMessage(message, needle));
    }

    /** Returns whether one user message contains the expected text in any text block. */
    private static boolean containsUserTextInMessage(UserMessage message, String needle) {
        return message.content().stream()
                .filter(TextContent.class::isInstance)
                .map(TextContent.class::cast)
                .anyMatch(text -> text.text().contains(needle));
    }

    private static void waitForState(InMemoryAgentStore store, RunKey runKey, RunState expected)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000L;
        while (System.currentTimeMillis() < deadline) {
            StoredRun stored = store.findRun(runKey).orElse(null);
            if (stored != null && stored.state() == expected) {
                return;
            }
            Thread.sleep(10);
        }
        assertEquals(expected, store.findRun(runKey).map(StoredRun::state).orElse(null));
    }

    private static void assertFailsWithCode(
            CompletionStage<?> stage, JaErrorCode expectedCode) {
        ExecutionException error = assertThrows(
                ExecutionException.class,
                () -> stage.toCompletableFuture().get(5, TimeUnit.SECONDS));
        JaException cause = assertInstanceOf(JaException.class, error.getCause());
        assertEquals(expectedCode, cause.errorCode());
    }

    private static void seedCompactionHistory(InMemoryAgentStore store, SessionKey sk) {
        String longText = "Long conversation message content used to guarantee net token reduction. ".repeat(6);
        List<io.github.kongweiguang.ja.ai.model.Message> messages = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            messages.add(UserMessage.text(longText + i));
        }
        SessionKey sourceKey = new SessionKey(sk.tenantId(), sk.userId(), sk.sessionId() + "-src");
        InitialContextSeed seed = new InitialContextSeed(
                sourceKey, "seed-parent", 0L, null, messages, null, 1, T0);
        store.createSeededSession(sk, "compact", Map.of(), seed, List.of());
    }

    @Test
    void wave11P1W1001DelayedSuccessfulRenewalRejectsExpiredOrStaleFenceBeforeProvider() {
        ModelRef model = ModelRef.mock("m-w11-p1w1001");
        ContextPolicy policy = new ContextPolicy(
                new ContextBudget(2_000, 200, 0.80, 1),
                true, 100, 100, 0.55, 100, 128, 4, true, true, 1);
        long[] renewDelays = { 31L, 25L }; // T+25+31=T+56 (expired > T+55), T+25+25=T+50 (5s <= 10s interval)
        for (int i = 0; i < renewDelays.length; i++) {
            int caseIdx = i;
            long renewDelaySeconds = renewDelays[i];
            AtomicReference<Instant> nowRef = new AtomicReference<>(T0);
            Clock clock = mutableClock(nowRef);
            InMemoryAgentStore baseStore = new InMemoryAgentStore(clock);
            SessionKey sk = new SessionKey("t1", "u1", "s-w11-p1w1001-" + i);
            seedCompactionHistory(baseStore, sk);

            AtomicInteger renewCalls = new AtomicInteger();
            AgentStore delayedRenewStore = (AgentStore) Proxy.newProxyInstance(
                    AgentStore.class.getClassLoader(),
                    new Class<?>[] { AgentStore.class },
                    (proxy, method, args) -> {
                        if ("renew".equals(method.getName())) {
                            renewCalls.incrementAndGet();
                        }
                        Object res = invokeStore(baseStore, method, args);
                        if ("start".equals(method.getName())) {
                            // Consume 25s of a 30s lease so remaining 5s <= 10s renewInterval.
                            nowRef.set(nowRef.get().plusSeconds(25));
                        } else if ("renew".equals(method.getName())) {
                            // Store persists renewed lease expiring at T+55s, then ack arrives late.
                            nowRef.set(nowRef.get().plusSeconds(renewDelaySeconds));
                        }
                        return res;
                    });

            AtomicInteger strategyCalls = new AtomicInteger();
            try (AgentRuntime rt = AgentRuntime.builder()
                    .model(model)
                    .providerRegistry(new ProviderRegistry().register(new ScriptedMockProvider()))
                    .store(delayedRenewStore)
                    .clock(clock)
                    .executingClaimLease(Duration.ofSeconds(30))
                    .compaction(policy, (tree, p, req, fixed, cur, src, cancel) -> {
                        strategyCalls.incrementAndGet();
                        return CompactionOutcome.skipped("should-not-run");
                    })
                    .autoRecovery(false)
                    .build()) {
                AgentSession session = rt.openSession(sk);
                JaException thrown = assertThrows(
                        JaException.class,
                        () -> session.compact(new CompactionRequest(
                                CompactionTrigger.MANUAL, null, "op-w11-p1w1001-" + caseIdx)));
                assertEquals(JaErrorCode.RUN_ADMISSION_OUTCOME_UNKNOWN, thrown.errorCode());
                assertEquals(1, renewCalls.get());
                assertEquals(0, strategyCalls.get());
                StoredRun persisted = baseStore.listRuns(sk).getFirst();
                assertEquals(RunState.RUNNING, persisted.state());
                assertEquals(JaErrorCode.RUN_ADMISSION_OUTCOME_UNKNOWN.code(), persisted.errorCode());
            }
        }
    }

    @Test
    void wave11P1W1002UndecodableStructuredChildFailsPublicHandleAndCleansActiveChildren()
            throws Exception {
        ModelRef model = ModelRef.mock("m-w11-p1w1002");
        RunProfile profile = RunProfile.builder("p-w11-p1w1002", model)
                .subRunPolicy(new SubRunPolicy(2, 4, false, java.util.Set.of()))
                .build();
        InMemoryAgentStore baseStore = new InMemoryAgentStore(Clock.fixed(T0, ZoneOffset.UTC));
        SessionKey parentSk = new SessionKey("t1", "u1", "parent-w11-p1w1002");
        SessionSnapshot parentHeader = baseStore.create(parentSk, "parent", Map.of());
        RunKey parentRunKey = RunKey.of(parentSk, "r-parent-w11-p1w1002");
        RunProfileSnapshot parentSnap = RunProfileSnapshot.fromProfile(
                profile, "1.0", RunFingerprints.profile(profile), parentSk);
        ExecutionFence parentFence = new ExecutionFence("rt-1", 0L, T0.plus(Duration.ofMinutes(5)));
        baseStore.start(new StartRunCommand(
                parentSk, parentHeader.version(), parentHeader.tipEntryId(),
                EntryBatch.of(List.of()),
                new StoredRun(
                        parentRunKey, RunState.RUNNING, ExecutionPhase.PREPARE_TURN, 0L,
                        parentFence, null, null, parentSnap, RunAccounting.ZERO,
                        null, null, null, null, 0, null, null, null, T0, T0, null),
                new RunCheckpoint(
                        parentRunKey, 0L, ExecutionPhase.PREPARE_TURN, 0,
                        parentHeader.tipEntryId(), null, null, parentSnap,
                        TurnSnapshot.initial(0), RunAccounting.ZERO,
                        OutputProgress.none(), PendingQueues.empty()),
                "op-parent-w11-p1w1002", "fp-parent-w11-p1w1002", parentFence, List.of()));

        OutputContract<OrderSummary> orderContract = new OutputContract<>(
                "unregistered-order-w11-p1w1002",
                OrderSummary.class,
                JsonObject.builder()
                        .put("type", "object")
                        .put("properties", JsonObject.builder()
                                .put("orderId", JsonObject.builder().put("type", "string").build())
                                .put("totalCents", JsonObject.builder().put("type", "integer").build())
                                .build())
                        .put("required", io.github.kongweiguang.ja.ai.json.JsonArray.of(
                                new io.github.kongweiguang.ja.ai.json.JsonString("orderId"),
                                new io.github.kongweiguang.ja.ai.json.JsonString("totalCents")))
                        .put("additionalProperties", false)
                        .build(),
                OutputStrategyMode.TOOL_FALLBACK,
                1);
        JsonObject corruptPayload = JsonObject.builder()
                .put("orderId", 12345)
                .put("totalCents", "not-an-int")
                .build();
        AgentTool approveTool = new AgentTool() {
            @Override
            public ToolDefinition definition() {
                return new ToolDefinition(
                        "approve_w11_p1w1002",
                        "Approval",
                        JsonObject.builder().put("type", "object").build());
            }

            @Override
            public CompletionStage<ToolResult> execute(
                    ToolCallContext context,
                    JsonObject args,
                    CancellationToken cancellation,
                    ToolUpdateSink updates) {
                return CompletableFuture.completedFuture(ToolResult.text("approved"));
            }

            @Override
            public ToolFlags flags() {
                return ToolFlags.builder()
                        .readOnly(true)
                        .concurrencySafe(true)
                        .requiresApproval(true)
                        .replayPolicy(ReplayPolicy.SAFE)
                        .build();
            }
        };
        ScriptedMockProvider providerA = new ScriptedMockProvider()
                .enqueueToolCall("tc-w11-p1w1002", "approve_w11_p1w1002", JsonObject.empty());
        ScriptedMockProvider providerB = new ScriptedMockProvider()
                .enqueueToolCall(
                        "call-order-w11-p1w1002",
                        ToolFallbackStrategy.STRUCTURED_OUTPUT_TOOL,
                        JsonObject.builder()
                                .put("orderId", "ORD-W11")
                                .put("totalCents", 999L)
                                .build())
                .enqueueText("order-done");

        AtomicBoolean corruptCompletedRead = new AtomicBoolean();
        AgentStore corruptReadStore = (AgentStore) Proxy.newProxyInstance(
                AgentStore.class.getClassLoader(),
                new Class<?>[] { AgentStore.class },
                (proxy, method, args) -> {
                    Object res = invokeStore(baseStore, method, args);
                    if (corruptCompletedRead.get()
                            && "findRun".equals(method.getName())
                            && res instanceof Optional<?> opt
                            && opt.isPresent()
                            && opt.get() instanceof StoredRun sr
                            && sr.state() == RunState.COMPLETED
                            && orderContract.id().equals(sr.outputContractId())) {
                        return Optional.of(new StoredRun(
                                sr.key(), sr.state(), sr.phase(), sr.revision(), sr.fence(),
                                sr.firstEntryId(), sr.finalEntryId(), sr.profile(), sr.accounting(),
                                sr.outputContractId(), sr.outputContractFingerprint(),
                                sr.parentSessionId(), sr.parentRunId(), sr.subrunDepth(),
                                sr.errorCode(), sr.errorMessage(), corruptPayload,
                                sr.createdAt(), sr.updatedAt(), sr.completedAt(), sr.cancellation()));
                    }
                    return res;
                });

        try (AgentRuntime rtA = AgentRuntime.builder()
                .model(model)
                .profile(profile)
                .defaultProfile(profile.id())
                .providerRegistry(new ProviderRegistry().register(providerA))
                .store(corruptReadStore)
                .tool(approveTool)
                .approvalPolicy(ApprovalPolicy.defaults())
                .clock(Clock.fixed(T0, ZoneOffset.UTC))
                .autoRecovery(false)
                .build();
                AgentRuntime rtB = AgentRuntime.builder()
                        .model(model)
                        .profile(profile)
                        .defaultProfile(profile.id())
                        .outputContract(orderContract)
                        .providerRegistry(new ProviderRegistry().register(providerB))
                        .store(baseStore)
                        .tool(approveTool)
                        .approvalPolicy(ApprovalPolicy.defaults())
                        .clock(Clock.fixed(T0, ZoneOffset.UTC))
                        .autoRecovery(false)
                        .build()) {
            ChildRunRequest<OrderSummary> request = new ChildRunRequest<>(
                    null, UserMessage.text("summarize order"), null, false, orderContract);
            ChildRunHandle<OrderSummary> handle = rtA.subRunExecutor().spawn(
                    parentRunKey, parentSnap, 0, request, CancellationToken.none());
            RunKey childKey = handle.childRunKey();
            waitForState(baseStore, childKey, RunState.SUSPENDED);

            SuspensionBatch batch = baseStore.findOpen(childKey).orElseThrow();
            AgentSession sessionB = rtB.openSession(childKey.sessionKey());
            sessionB.submitSuspension(
                    childKey.runId(),
                    batch.batchId(),
                    new SuspensionSubmission(
                            batch.items().getFirst().itemId(),
                            batch.revision(),
                            "op-ans-w11-p1w1002",
                            "user-1",
                            new ApprovalAnswer(true, "approved")));
            waitForState(baseStore, childKey, RunState.COMPLETED);

            // Simulate an undecodable persisted structured payload matching contract ID/fingerprint.
            corruptCompletedRead.set(true);
            AgentSession childSessionA = rtA.getSession(childKey.sessionKey());
            childSessionA.reconcileLocalHandles();

            ExecutionException error = assertThrows(
                    ExecutionException.class,
                    () -> handle.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
            JaException cause = assertInstanceOf(JaException.class, error.getCause());
            assertEquals(JaErrorCode.INTERNAL_ERROR, cause.errorCode());
            assertEquals(RunState.COMPLETED, baseStore.findRun(childKey).orElseThrow().state());

            java.lang.reflect.Field activeField =
                    DefaultSubRunExecutor.class.getDeclaredField("activeChildren");
            activeField.setAccessible(true);
            @SuppressWarnings("unchecked")
            Map<RunKey, ?> activeChildren = (Map<RunKey, ?>) activeField.get(rtA.subRunExecutor());
            assertFalse(activeChildren.containsKey(childKey));
        }
    }

    @Test
    void wave12P1W1101TypedReturnDirectFailsConsistentlyLocallyAndAcrossPeerApproval()
            throws Exception {
        ModelRef model = ModelRef.mock("m-w12-p1w1101");
        RunProfile profile = RunProfile.builder("p-w12-p1w1101", model)
                .subRunPolicy(new SubRunPolicy(2, 4, false, java.util.Set.of()))
                .build();
        InMemoryAgentStore store = new InMemoryAgentStore(Clock.fixed(T0, ZoneOffset.UTC));
        SessionKey parentSk = new SessionKey("t1", "u1", "parent-w12-p1w1101");
        SessionSnapshot parentHeader = store.create(parentSk, "parent", Map.of());
        RunKey parentRunKey = RunKey.of(parentSk, "r-parent-w12-p1w1101");
        RunProfileSnapshot parentSnap = RunProfileSnapshot.fromProfile(
                profile, "1.0", RunFingerprints.profile(profile), parentSk);
        ExecutionFence parentFence = new ExecutionFence("rt-1", 0L, T0.plus(Duration.ofMinutes(5)));
        store.start(new StartRunCommand(
                parentSk, parentHeader.version(), parentHeader.tipEntryId(),
                EntryBatch.of(List.of()),
                new StoredRun(
                        parentRunKey, RunState.RUNNING, ExecutionPhase.PREPARE_TURN, 0L,
                        parentFence, null, null, parentSnap, RunAccounting.ZERO,
                        null, null, null, null, 0, null, null, null, T0, T0, null),
                new RunCheckpoint(
                        parentRunKey, 0L, ExecutionPhase.PREPARE_TURN, 0,
                        parentHeader.tipEntryId(), null, null, parentSnap,
                        TurnSnapshot.initial(0), RunAccounting.ZERO,
                        OutputProgress.none(), PendingQueues.empty()),
                "op-parent-w12-p1w1101", "fp-parent-w12-p1w1101", parentFence, List.of()));

        OutputContract<OrderSummary> orderContract = new OutputContract<>(
                "unregistered-order-w12-p1w1101",
                OrderSummary.class,
                JsonObject.builder()
                        .put("type", "object")
                        .put("properties", JsonObject.builder()
                                .put("orderId", JsonObject.builder().put("type", "string").build())
                                .put("totalCents", JsonObject.builder().put("type", "integer").build())
                                .build())
                        .put("required", io.github.kongweiguang.ja.ai.json.JsonArray.of(
                                new io.github.kongweiguang.ja.ai.json.JsonString("orderId"),
                                new io.github.kongweiguang.ja.ai.json.JsonString("totalCents")))
                        .put("additionalProperties", false)
                        .build(),
                OutputStrategyMode.TOOL_FALLBACK,
                1);

        AgentTool approveReturnDirectTool = new AgentTool() {
            @Override
            public ToolDefinition definition() {
                return new ToolDefinition(
                        "approve_direct_w12_p1w1101",
                        "Approval direct return",
                        JsonObject.builder().put("type", "object").build());
            }

            @Override
            public CompletionStage<ToolResult> execute(
                    ToolCallContext context,
                    JsonObject args,
                    CancellationToken cancellation,
                    ToolUpdateSink updates) {
                return CompletableFuture.completedFuture(ToolResult.text("approved"));
            }

            @Override
            public ToolFlags flags() {
                return ToolFlags.builder()
                        .readOnly(true)
                        .concurrencySafe(true)
                        .requiresApproval(true)
                        .returnDirect(true)
                        .replayPolicy(ReplayPolicy.SAFE)
                        .build();
            }
        };
        AgentTool terminateResultTool = new AgentTool() {
            @Override
            public ToolDefinition definition() {
                return new ToolDefinition(
                        "terminate_result_w12_p1w1101",
                        "Terminate result without returnDirect flag",
                        JsonObject.builder().put("type", "object").build());
            }

            @Override
            public CompletionStage<ToolResult> execute(
                    ToolCallContext context,
                    JsonObject args,
                    CancellationToken cancellation,
                    ToolUpdateSink updates) {
                return CompletableFuture.completedFuture(
                        ToolResult.text("terminated").withTerminate(true));
            }

            @Override
            public ToolFlags flags() {
                return ToolFlags.builder()
                        .readOnly(true)
                        .concurrencySafe(true)
                        .replayPolicy(ReplayPolicy.SAFE)
                        .build();
            }
        };
        AgentTool plainReturnDirectTool = new AgentTool() {
            @Override
            public ToolDefinition definition() {
                return new ToolDefinition(
                        "plain_direct_w12_p1w1101",
                        "Unstructured direct return",
                        JsonObject.builder().put("type", "object").build());
            }

            @Override
            public CompletionStage<ToolResult> execute(
                    ToolCallContext context,
                    JsonObject args,
                    CancellationToken cancellation,
                    ToolUpdateSink updates) {
                return CompletableFuture.completedFuture(ToolResult.text("direct-ok"));
            }

            @Override
            public ToolFlags flags() {
                return ToolFlags.builder()
                        .readOnly(true)
                        .concurrencySafe(true)
                        .returnDirect(true)
                        .replayPolicy(ReplayPolicy.SAFE)
                        .build();
            }
        };

        // Case 1: local approval on rtB (contract registered) fails with OUTPUT_VALIDATION_FAILED.
        // Case 2: spawn on rtA (contract unregistered) + peer approval on rtB produces identical FAILED semantics.
        // Case 3: typed ToolResult.withTerminate(true) fails identically.
        // Case 4: unstructured returnDirect child still completes cleanly in one model call.
        ScriptedMockProvider localScript = new ScriptedMockProvider()
                .enqueueToolCall("tc-peer-w12", "approve_direct_w12_p1w1101", JsonObject.empty());
        AtomicInteger localModelCalls = new AtomicInteger();
        ModelProvider providerLocal = new ModelProvider() {
            @Override
            public String api() {
                return localScript.api();
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                localModelCalls.incrementAndGet();
                return localScript.stream(request, cancellation, sink);
            }
        };
        ScriptedMockProvider peerScript = new ScriptedMockProvider()
                .enqueueToolCall("tc-local-w12", "approve_direct_w12_p1w1101", JsonObject.empty())
                .enqueueToolCall("tc-term-w12", "terminate_result_w12_p1w1101", JsonObject.empty())
                .enqueueToolCall("tc-plain-w12", "plain_direct_w12_p1w1101", JsonObject.empty());
        AtomicInteger peerModelCalls = new AtomicInteger();
        ModelProvider providerPeer = new ModelProvider() {
            @Override
            public String api() {
                return peerScript.api();
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                peerModelCalls.incrementAndGet();
                return peerScript.stream(request, cancellation, sink);
            }
        };

        try (AgentRuntime rtA = AgentRuntime.builder()
                .model(model)
                .profile(profile)
                .defaultProfile(profile.id())
                .providerRegistry(new ProviderRegistry().register(providerLocal))
                .store(store)
                .tool(approveReturnDirectTool)
                .tool(terminateResultTool)
                .tool(plainReturnDirectTool)
                .approvalPolicy(ApprovalPolicy.defaults())
                .clock(Clock.fixed(T0, ZoneOffset.UTC))
                .autoRecovery(false)
                .build();
                AgentRuntime rtB = AgentRuntime.builder()
                        .model(model)
                        .profile(profile)
                        .defaultProfile(profile.id())
                        .outputContract(orderContract)
                        .providerRegistry(new ProviderRegistry().register(providerPeer))
                        .store(store)
                        .tool(approveReturnDirectTool)
                        .tool(terminateResultTool)
                        .tool(plainReturnDirectTool)
                        .approvalPolicy(ApprovalPolicy.defaults())
                        .clock(Clock.fixed(T0, ZoneOffset.UTC))
                        .autoRecovery(false)
                        .build()) {
            ChildRunRequest<OrderSummary> typedReq = new ChildRunRequest<>(
                    null, UserMessage.text("summarize order"), null, false, orderContract);

            // 1. Local approval of typed returnDirect child on rtB
            ChildRunHandle<OrderSummary> localHandle = rtB.subRunExecutor().spawn(
                    parentRunKey, parentSnap, 0, typedReq, CancellationToken.none());
            RunKey localKey = localHandle.childRunKey();
            waitForState(store, localKey, RunState.SUSPENDED);
            SuspensionBatch localBatch = store.findOpen(localKey).orElseThrow();
            rtB.getSession(localKey.sessionKey()).submitSuspension(
                    localKey.runId(),
                    localBatch.batchId(),
                    new SuspensionSubmission(
                            localBatch.items().getFirst().itemId(),
                            localBatch.revision(),
                            "op-ans-local-w12",
                            "user-1",
                            new ApprovalAnswer(true, "approved")));
            ChildRunResult<OrderSummary> localResult =
                    localHandle.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(RunState.FAILED, localResult.terminalState());
            assertNull(localResult.value());
            assertNotNull(localResult.failure());
            assertEquals(JaErrorCode.OUTPUT_VALIDATION_FAILED, localResult.failure().errorCode());
            StoredRun localStored = store.findRun(localKey).orElseThrow();
            assertEquals(RunState.FAILED, localStored.state());
            assertEquals(JaErrorCode.OUTPUT_VALIDATION_FAILED.code(), localStored.errorCode());
            assertNull(localStored.terminalResultJson());

            // 2. Peer approval of the exact same typed returnDirect child (spawned on rtA, approved on rtB)
            ChildRunHandle<OrderSummary> peerHandle = rtA.subRunExecutor().spawn(
                    parentRunKey, parentSnap, 0, typedReq, CancellationToken.none());
            RunKey peerKey = peerHandle.childRunKey();
            waitForState(store, peerKey, RunState.SUSPENDED);
            SuspensionBatch peerBatch = store.findOpen(peerKey).orElseThrow();
            rtB.openSession(peerKey.sessionKey()).submitSuspension(
                    peerKey.runId(),
                    peerBatch.batchId(),
                    new SuspensionSubmission(
                            peerBatch.items().getFirst().itemId(),
                            peerBatch.revision(),
                            "op-ans-peer-w12",
                            "user-1",
                            new ApprovalAnswer(true, "approved")));
            waitForState(store, peerKey, RunState.FAILED);
            assertTrue(rtA.getSession(peerKey.sessionKey()).reconcileLocalHandles() >= 1);
            ChildRunResult<OrderSummary> peerResult =
                    peerHandle.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(RunState.FAILED, peerResult.terminalState());
            assertNull(peerResult.value());
            assertNotNull(peerResult.failure());
            assertEquals(JaErrorCode.OUTPUT_VALIDATION_FAILED, peerResult.failure().errorCode());
            StoredRun peerStored = store.findRun(peerKey).orElseThrow();
            assertEquals(RunState.FAILED, peerStored.state());
            assertEquals(JaErrorCode.OUTPUT_VALIDATION_FAILED.code(), peerStored.errorCode());
            assertNull(peerStored.terminalResultJson());

            // 3. Typed ToolResult.withTerminate(true) fails identically
            ChildRunHandle<OrderSummary> termHandle = rtB.subRunExecutor().spawn(
                    parentRunKey, parentSnap, 0, typedReq, CancellationToken.none());
            ChildRunResult<OrderSummary> termResult =
                    termHandle.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(RunState.FAILED, termResult.terminalState());
            assertNull(termResult.value());
            assertNotNull(termResult.failure());
            assertEquals(JaErrorCode.OUTPUT_VALIDATION_FAILED, termResult.failure().errorCode());

            // 4. Unstructured returnDirect child still completes cleanly in one model call
            ChildRunRequest<Object> plainReq = new ChildRunRequest<>(
                    null, UserMessage.text("plain direct"), null, false, null);
            ChildRunHandle<Object> plainHandle = rtB.subRunExecutor().spawn(
                    parentRunKey, parentSnap, 0, plainReq, CancellationToken.none());
            ChildRunResult<Object> plainResult =
                    plainHandle.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(RunState.COMPLETED, plainResult.terminalState());
            assertNull(plainResult.failure());
            assertEquals(1, localModelCalls.get());
            assertEquals(3, peerModelCalls.get());
        }
    }

    @Test
    void wave13P1W1201StaleStructuredOutputDoesNotSurviveContinuationOrSteering()
            throws Exception {
        ModelRef model = ModelRef.mock("m-w13-p1w1201");
        RunProfile profile = RunProfile.builder("p-w13-p1w1201", model)
                .subRunPolicy(new SubRunPolicy(2, 4, false, java.util.Set.of()))
                .build();
        InMemoryAgentStore store = new InMemoryAgentStore(Clock.fixed(T0, ZoneOffset.UTC));
        SessionKey parentSk = new SessionKey("t1", "u1", "parent-w13-p1w1201");
        SessionSnapshot parentHeader = store.create(parentSk, "parent", Map.of());
        RunKey parentRunKey = RunKey.of(parentSk, "r-parent-w13-p1w1201");
        RunProfileSnapshot parentSnap = RunProfileSnapshot.fromProfile(
                profile, "1.0", RunFingerprints.profile(profile), parentSk);
        ExecutionFence parentFence = new ExecutionFence("rt-1", 0L, T0.plus(Duration.ofMinutes(5)));
        store.start(new StartRunCommand(
                parentSk, parentHeader.version(), parentHeader.tipEntryId(),
                EntryBatch.of(List.of()),
                new StoredRun(
                        parentRunKey, RunState.RUNNING, ExecutionPhase.PREPARE_TURN, 0L,
                        parentFence, null, null, parentSnap, RunAccounting.ZERO,
                        null, null, null, null, 0, null, null, null, T0, T0, null),
                new RunCheckpoint(
                        parentRunKey, 0L, ExecutionPhase.PREPARE_TURN, 0,
                        parentHeader.tipEntryId(), null, null, parentSnap,
                        TurnSnapshot.initial(0), RunAccounting.ZERO,
                        OutputProgress.none(), PendingQueues.empty()),
                "op-parent-w13-p1w1201", "fp-parent-w13-p1w1201", parentFence, List.of()));

        OutputContract<OrderSummary> orderContract = new OutputContract<>(
                "order-w13-p1w1201",
                OrderSummary.class,
                JsonObject.builder()
                        .put("type", "object")
                        .put("properties", JsonObject.builder()
                                .put("orderId", JsonObject.builder().put("type", "string").build())
                                .put("totalCents", JsonObject.builder().put("type", "integer").build())
                                .build())
                        .put("required", io.github.kongweiguang.ja.ai.json.JsonArray.of(
                                new io.github.kongweiguang.ja.ai.json.JsonString("orderId"),
                                new io.github.kongweiguang.ja.ai.json.JsonString("totalCents")))
                        .put("additionalProperties", false)
                        .build(),
                OutputStrategyMode.TOOL_FALLBACK,
                1);

        AgentTool plainDirectTool = new AgentTool() {
            @Override
            public ToolDefinition definition() {
                return new ToolDefinition(
                        "plain_direct_w13",
                        "Unstructured direct return",
                        JsonObject.builder().put("type", "object").build());
            }

            @Override
            public CompletionStage<ToolResult> execute(
                    ToolCallContext context,
                    JsonObject args,
                    CancellationToken cancellation,
                    ToolUpdateSink updates) {
                return CompletableFuture.completedFuture(ToolResult.text("direct-ok"));
            }

            @Override
            public ToolFlags flags() {
                return ToolFlags.builder()
                        .readOnly(true)
                        .concurrencySafe(true)
                        .returnDirect(true)
                        .replayPolicy(ReplayPolicy.SAFE)
                        .build();
            }
        };
        AgentTool terminateTool = new AgentTool() {
            @Override
            public ToolDefinition definition() {
                return new ToolDefinition(
                        "terminate_result_w13",
                        "Terminate result",
                        JsonObject.builder().put("type", "object").build());
            }

            @Override
            public CompletionStage<ToolResult> execute(
                    ToolCallContext context,
                    JsonObject args,
                    CancellationToken cancellation,
                    ToolUpdateSink updates) {
                return CompletableFuture.completedFuture(
                        ToolResult.text("terminated").withTerminate(true));
            }

            @Override
            public ToolFlags flags() {
                return ToolFlags.builder()
                        .readOnly(true)
                        .concurrencySafe(true)
                        .replayPolicy(ReplayPolicy.SAFE)
                        .build();
            }
        };

        // Case 1: valid ORD-A -> TurnDecision.Continue -> returnDirect => FAILED / OUTPUT_VALIDATION_FAILED.
        // Case 2: valid ORD-STEER-A -> steering -> withTerminate(true) => FAILED / OUTPUT_VALIDATION_FAILED.
        // Case 3: valid ORD-A -> TurnDecision.Continue -> valid ORD-B => COMPLETED with ORD-B.
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueueToolCall(
                        "w13-c1-t0",
                        ToolFallbackStrategy.STRUCTURED_OUTPUT_TOOL,
                        JsonObject.builder().put("orderId", "ORD-A").put("totalCents", 1000L).build())
                .enqueueToolCall("w13-c1-t1", "plain_direct_w13", JsonObject.empty())
                .enqueueToolCall(
                        "w13-c2-t0",
                        ToolFallbackStrategy.STRUCTURED_OUTPUT_TOOL,
                        JsonObject.builder().put("orderId", "ORD-STEER-A").put("totalCents", 2000L).build())
                .enqueueToolCall("w13-c2-t1", "terminate_result_w13", JsonObject.empty())
                .enqueueToolCall(
                        "w13-c3-t0",
                        ToolFallbackStrategy.STRUCTURED_OUTPUT_TOOL,
                        JsonObject.builder().put("orderId", "ORD-A").put("totalCents", 1000L).build())
                .enqueueToolCall(
                        "w13-c3-t1",
                        ToolFallbackStrategy.STRUCTURED_OUTPUT_TOOL,
                        JsonObject.builder().put("orderId", "ORD-B").put("totalCents", 2500L).build());

        AtomicReference<AgentRuntime> runtimeRef = new AtomicReference<>();
        AtomicInteger scenarioMode = new AtomicInteger(0);
        AgentMiddleware middleware = new AgentMiddleware() {
            @Override
            public Optional<io.github.kongweiguang.ja.agent.middleware.TurnDecision> afterTurn(
                    io.github.kongweiguang.ja.agent.run.TurnContext context) {
                if (context.turnIndex() != 0) {
                    return Optional.empty();
                }
                int mode = scenarioMode.get();
                if (mode == 0 || mode == 2) {
                    return Optional.of(new io.github.kongweiguang.ja.agent.middleware.TurnDecision.Continue());
                }
                if (mode == 1) {
                    runtimeRef.get().getSession(context.sessionKey())
                            .steer(UserMessage.text("switch order"));
                }
                return Optional.empty();
            }
        };

        try (AgentRuntime rt = AgentRuntime.builder()
                .model(model)
                .profile(profile)
                .defaultProfile(profile.id())
                .outputContract(orderContract)
                .providerRegistry(new ProviderRegistry().register(provider))
                .store(store)
                .tool(plainDirectTool)
                .tool(terminateTool)
                .middleware(middleware)
                .clock(Clock.fixed(T0, ZoneOffset.UTC))
                .autoRecovery(false)
                .build()) {
            runtimeRef.set(rt);
            ChildRunRequest<OrderSummary> req = new ChildRunRequest<>(
                    null, UserMessage.text("summarize order"), null, false, orderContract);

            // 1. Middleware continuation followed by returnDirect must fail without stale ORD-A.
            scenarioMode.set(0);
            ChildRunHandle<OrderSummary> c1 = rt.subRunExecutor().spawn(
                    parentRunKey, parentSnap, 0, req, CancellationToken.none());
            ChildRunResult<OrderSummary> r1 =
                    c1.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(RunState.FAILED, r1.terminalState());
            assertNull(r1.value());
            assertNotNull(r1.failure());
            assertEquals(JaErrorCode.OUTPUT_VALIDATION_FAILED, r1.failure().errorCode());
            StoredRun s1 = store.findRun(c1.childRunKey()).orElseThrow();
            assertEquals(RunState.FAILED, s1.state());
            assertEquals(JaErrorCode.OUTPUT_VALIDATION_FAILED.code(), s1.errorCode());
            assertNull(s1.terminalResultJson());

            // 2. Steering message followed by ToolResult.withTerminate(true) must fail without stale payload.
            scenarioMode.set(1);
            ChildRunHandle<OrderSummary> c2 = rt.subRunExecutor().spawn(
                    parentRunKey, parentSnap, 0, req, CancellationToken.none());
            ChildRunResult<OrderSummary> r2 =
                    c2.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(RunState.FAILED, r2.terminalState());
            assertNull(r2.value());
            assertNotNull(r2.failure());
            assertEquals(JaErrorCode.OUTPUT_VALIDATION_FAILED, r2.failure().errorCode());
            StoredRun s2 = store.findRun(c2.childRunKey()).orElseThrow();
            assertEquals(RunState.FAILED, s2.state());
            assertEquals(JaErrorCode.OUTPUT_VALIDATION_FAILED.code(), s2.errorCode());
            assertNull(s2.terminalResultJson());

            // 3. Middleware continuation followed by fresh valid ORD-B must return and persist ORD-B.
            scenarioMode.set(2);
            ChildRunHandle<OrderSummary> c3 = rt.subRunExecutor().spawn(
                    parentRunKey, parentSnap, 0, req, CancellationToken.none());
            ChildRunResult<OrderSummary> r3 =
                    c3.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(RunState.COMPLETED, r3.terminalState());
            assertNull(r3.failure());
            OrderSummary summary = assertInstanceOf(OrderSummary.class, r3.value());
            assertEquals("ORD-B", summary.orderId());
            assertEquals(2500, summary.totalCents());
            StoredRun s3 = store.findRun(c3.childRunKey()).orElseThrow();
            assertEquals(RunState.COMPLETED, s3.state());
            assertNotNull(s3.terminalResultJson());
            assertEquals("ORD-B", s3.terminalResultJson().getString("orderId"));
            assertEquals(2500, s3.terminalResultJson().getInt("totalCents"));
        }
    }

    @Test
    void runtimeSettingsAssignsDefaultCredentialsOnlyForOfficialOrigins() {
        // Custom origins without an explicit API key must never inherit vendor env credentials.
        assertSettingsCredential(ModelApi.OPENAI_COMPLETIONS, "https://proxy.example.com/v1", null, null);
        assertSettingsCredential(ModelApi.OPENAI_COMPLETIONS, "http://api.openai.com/v1", null, null);
        JaException userInfoRejected = assertThrows(
                JaException.class,
                () -> resolveModelFromSettings(
                        ModelApi.OPENAI_COMPLETIONS,
                        "test-model",
                        "https://user@api.openai.com/v1",
                        null));
        assertEquals(JaErrorCode.INVALID_ARGUMENT, userInfoRejected.errorCode());
        assertSettingsCredential(
                ModelApi.OPENAI_COMPLETIONS,
                "https://api.openai.com/v1",
                null,
                ModelRouteSupport.OPENAI_CREDENTIAL_ID);
        assertSettingsCredential(
                ModelApi.OPENAI_COMPLETIONS,
                "https://proxy.example.com/v1",
                "sk-custom",
                ModelRouteResolver.EXPLICIT_API_KEY_CREDENTIAL_ID);
        assertSettingsCredential(
                ModelApi.OPENAI_COMPLETIONS,
                null,
                null,
                ModelRouteSupport.OPENAI_CREDENTIAL_ID);

        assertSettingsCredential(ModelApi.OPENAI_RESPONSES, "https://proxy.example.com/v1/responses", null, null);
        assertSettingsCredential(
                ModelApi.OPENAI_RESPONSES,
                "https://api.openai.com/v1/responses",
                null,
                ModelRouteSupport.OPENAI_CREDENTIAL_ID);

        assertSettingsCredential(ModelApi.ANTHROPIC_MESSAGES, "https://proxy.example.com/v1/messages", null, null);
        assertSettingsCredential(
                ModelApi.ANTHROPIC_MESSAGES,
                "https://api.anthropic.com/v1/messages",
                null,
                ModelRouteSupport.ANTHROPIC_CREDENTIAL_ID);

        ModelRef customGemini = resolveModelFromSettings(
                ModelApi.GOOGLE_GEMINI, "gemini-2.5-flash", "https://proxy.example.com/v1beta", null);
        assertNull(customGemini.credentialId());
        assertEquals(
                "https://proxy.example.com/v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=sse",
                customGemini.endpoint().toString());
        assertSettingsCredential(
                ModelApi.GOOGLE_GEMINI,
                "https://generativelanguage.googleapis.com/v1beta",
                null,
                ModelRouteSupport.GEMINI_CREDENTIAL_ID);
        assertSettingsCredential(
                ModelApi.GOOGLE_GEMINI,
                null,
                null,
                ModelRouteSupport.GEMINI_CREDENTIAL_ID);

        RuntimeSettings conflictingGemini = RuntimeSettings.builder()
                .apiProtocol(ModelApi.GOOGLE_GEMINI)
                .model("gemini-2.5-flash")
                .baseUrl("https://proxy.example.com/v1beta/models/other-model:streamGenerateContent")
                .build();
        JaException conflict = assertThrows(
                JaException.class,
                () -> AgentRuntime.builder().settings(conflictingGemini).autoRecovery(false).build());
        assertEquals(JaErrorCode.INVALID_ARGUMENT, conflict.errorCode());
    }

    @Test
    void runEngineRejectsCheckpointAndLiveMergeExceedingPendingQueuePolicy() {
        Clock clock = Clock.fixed(T0, ZoneOffset.UTC);
        InMemoryAgentStore store = new InMemoryAgentStore(clock);
        PendingQueuePolicy queuePolicy = new PendingQueuePolicy(2, 1024L);
        ModelRef model = ModelRef.mock("m-queue-bounds");
        RunProfile profile = RunProfile.builder("queue-bounds", model).build();
        ProviderRegistry registry = new ProviderRegistry().register(new ScriptedMockProvider());
        DefaultTokenEstimator estimator = new DefaultTokenEstimator();
        ContextManager contextManager = new ContextManager(estimator);
        ContextPolicy contextPolicy = ContextPolicy.defaults();
        RequestPlanner planner = new RequestPlanner(
                registry,
                AttachmentPolicy.withDefaults(),
                estimator,
                contextManager,
                contextPolicy,
                null,
                null,
                List.of(),
                List.of(),
                FallbackModelRouter.defaults(),
                null,
                null);
        RunEngine engine = new RunEngine(
                new RunEngine.Dependencies(
                        store,
                        store,
                        store,
                        registry,
                        FallbackModelRouter.defaults(),
                        planner,
                        contextManager,
                        (tree, policy, req, fixed, current, src, cancel) ->
                                CompactionOutcome.skipped("not needed", Usage.ZERO, Duration.ZERO),
                        contextPolicy,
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
                        QueueDrainMode.ONE_AT_A_TIME,
                        queuePolicy),
                null,
                OperationalMetrics.noop());

        // Case A (P1-06): checkpoint-selected steering owns this turn, so live steering is not drained again.
        SessionKey mergeKey = new SessionKey("t1", "u1", "s-queue-merge");
        SessionSnapshot mergeSnap = store.create(mergeKey, "merge", Map.of());
        RunKey mergeRunKey = RunKey.of(mergeKey, "r-queue-merge");
        RunProfileSnapshot profileSnap = RunProfileSnapshot.fromProfile(
                profile, "1.0", RunFingerprints.profile(profile), mergeKey, null, null);
        ExecutionFence mergeFence = new ExecutionFence("owner-a", 1L, T0.plus(Duration.ofMinutes(5)));
        StoredRun mergeRun = new StoredRun(
                mergeRunKey,
                RunState.RUNNING,
                ExecutionPhase.FINALIZE_TURN,
                0L,
                mergeFence,
                null,
                null,
                profileSnap,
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
        RunCheckpoint mergeCheckpoint = new RunCheckpoint(
                mergeRunKey,
                0L,
                ExecutionPhase.FINALIZE_TURN,
                0,
                mergeSnap.tipEntryId(),
                null,
                null,
                profileSnap,
                TurnSnapshot.initial(0),
                RunAccounting.ZERO,
                OutputProgress.none(),
                new PendingQueues(
                        List.of(UserMessage.text("one"), UserMessage.text("two")),
                        List.of()));
        store.start(new StartRunCommand(
                mergeKey,
                mergeSnap.version(),
                mergeSnap.tipEntryId(),
                EntryBatch.of(List.of()),
                mergeRun,
                mergeCheckpoint,
                "op-queue-merge",
                "fp-queue-merge",
                mergeFence,
                List.of()));
        AtomicReference<AgentResult<?>> mergeResult = new AtomicReference<>();
        AtomicBoolean liveDrained = new AtomicBoolean();
        engine.advance(
                queueTestHandle(
                        mergeRunKey,
                        mergeResult,
                        () -> liveDrained.compareAndSet(false, true)
                                ? List.of(UserMessage.text("three"))
                                : List.of()),
                mergeFence);
        StoredRun finishedMerge = store.findRun(mergeRunKey).orElseThrow();
        assertEquals(RunState.COMPLETED, finishedMerge.state());
        assertTrue(liveDrained.get(), "live steering should drain only after the checkpoint turn clears");
        assertNotNull(mergeResult.get());
        assertEquals(RunState.COMPLETED, mergeResult.get().state());

        // Case B: checkpoint restoration alone exceeds maxItems -> rejected cleanly before turn work.
        SessionKey restoreKey = new SessionKey("t1", "u1", "s-queue-restore");
        SessionSnapshot restoreSnap = store.create(restoreKey, "restore", Map.of());
        RunKey restoreRunKey = RunKey.of(restoreKey, "r-queue-restore");
        RunProfileSnapshot restoreProfileSnap = RunProfileSnapshot.fromProfile(
                profile, "1.0", RunFingerprints.profile(profile), restoreKey, null, null);
        ExecutionFence restoreFence = new ExecutionFence("owner-a", 1L, T0.plus(Duration.ofMinutes(5)));
        StoredRun restoreRun = new StoredRun(
                restoreRunKey,
                RunState.RUNNING,
                ExecutionPhase.PREPARE_TURN,
                0L,
                restoreFence,
                null,
                null,
                restoreProfileSnap,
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
        RunCheckpoint restoreCheckpoint = new RunCheckpoint(
                restoreRunKey,
                0L,
                ExecutionPhase.PREPARE_TURN,
                0,
                restoreSnap.tipEntryId(),
                null,
                null,
                restoreProfileSnap,
                TurnSnapshot.initial(0),
                RunAccounting.ZERO,
                OutputProgress.none(),
                new PendingQueues(
                        List.of(
                                UserMessage.text("one"),
                                UserMessage.text("two"),
                                UserMessage.text("three")),
                        List.of()));
        store.start(new StartRunCommand(
                restoreKey,
                restoreSnap.version(),
                restoreSnap.tipEntryId(),
                EntryBatch.of(List.of()),
                restoreRun,
                restoreCheckpoint,
                "op-queue-restore",
                "fp-queue-restore",
                restoreFence,
                List.of()));
        AtomicReference<AgentResult<?>> restoreResult = new AtomicReference<>();
        engine.advance(queueTestHandle(restoreRunKey, restoreResult, List::of), restoreFence);
        StoredRun finishedRestore = store.findRun(restoreRunKey).orElseThrow();
        assertEquals(RunState.FAILED, finishedRestore.state());
        assertEquals(JaErrorCode.EXECUTION_REJECTED.code(), finishedRestore.errorCode());
        assertNotNull(restoreResult.get());
        assertEquals(RunState.FAILED, restoreResult.get().state());
    }

    @Test
    void compactionReplayWaitRecomputesRemainingDeadlineAndReturnsTerminalImmediately()
            throws Exception {
        ModelRef mainModel = ModelRef.mock("m-replay-dl-main");
        ModelRef summaryModel = ModelRef.mock("m-replay-dl-sum");
        ContextPolicy policy = new ContextPolicy(
                new ContextBudget(2_000, 200, 0.80, 1),
                true, 100, 100, 0.55, 100, 128, 4, true, true, 1);
        InMemoryAgentStore sharedStore = new InMemoryAgentStore(Clock.fixed(T0, ZoneOffset.UTC));
        SessionKey sk = new SessionKey("t1", "u1", "s-replay-deadline");
        seedCompactionHistory(sharedStore, sk);

        CountDownLatch summaryEntered = new CountDownLatch(1);
        CountDownLatch releaseSummary = new CountDownLatch(1);
        ModelProvider gatedSummary = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                summaryEntered.countDown();
                try {
                    assertTrue(releaseSummary.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                return new MockModelProvider()
                        .enqueueText("Much longer summary than removed messages. ".repeat(40))
                        .enqueueUsage(new Usage(90L, 60L, 0L, 0L, 0L, 150L))
                        .stream(request, cancellation, sink);
            }
        };

        CompactionRequest req = new CompactionRequest(
                CompactionTrigger.MANUAL, null, "op-replay-deadline");
        AtomicReference<Instant> clockNow = new AtomicReference<>(T0);
        AtomicBoolean advanceOnFindOperation = new AtomicBoolean();
        AgentStore wrappedStore = (AgentStore) Proxy.newProxyInstance(
                AgentStore.class.getClassLoader(),
                new Class<?>[] { AgentStore.class },
                (proxy, method, args) -> {
                    try {
                        Object result = method.invoke(sharedStore, args);
                        if ("findOperation".equals(method.getName())
                                && advanceOnFindOperation.getAndSet(false)) {
                            // Simulate time spent before entering resolveReplayedManualCompaction.
                            clockNow.set(T0.plusMillis(200));
                        }
                        return result;
                    } catch (InvocationTargetException ex) {
                        throw ex.getTargetException();
                    }
                });

        RunProfile replayProfile = RunProfile.builder("replay-dl", mainModel)
                .defaultBudget(RunBudget.builder().deadline(T0.plusMillis(120)).build())
                .build();
        try (AgentRuntime rt1 = AgentRuntime.builder()
                .model(mainModel)
                .providerRegistry(new ProviderRegistry().register(new ScriptedMockProvider()))
                .store(sharedStore)
                .compaction(policy, new DefaultCompactionStrategy(
                        new DefaultTokenEstimator(),
                        new ModelSummaryGenerator(gatedSummary, summaryModel, ThinkingLevel.OFF)))
                .clock(Clock.fixed(T0, ZoneOffset.UTC))
                .autoRecovery(false)
                .build();
                AgentRuntime rt2 = AgentRuntime.builder()
                        .model(mainModel)
                        .profile(replayProfile)
                        .defaultProfile(replayProfile.id())
                        .providerRegistry(new ProviderRegistry().register(new ScriptedMockProvider()))
                        .store(wrappedStore)
                        .compaction(policy, new DefaultCompactionStrategy(
                                new DefaultTokenEstimator(),
                                new ModelSummaryGenerator(
                                        new ScriptedMockProvider(), summaryModel, ThinkingLevel.OFF)))
                        .clock(mutableClock(clockNow))
                        .autoRecovery(false)
                        .build()) {
            CompletableFuture<CompactionOutcome> firstFuture = CompletableFuture.supplyAsync(
                    () -> rt1.getSession(sk).compact(req));
            assertTrue(summaryEntered.await(5, TimeUnit.SECONDS));

            // Non-terminal replay with remaining budget exhausted during lookup fails fast.
            advanceOnFindOperation.set(true);
            long waitStartNanos = System.nanoTime();
            JaException unknown = assertThrows(
                    JaException.class, () -> rt2.getSession(sk).compact(req));
            long waitElapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - waitStartNanos);
            assertEquals(JaErrorCode.RUN_ADMISSION_OUTCOME_UNKNOWN, unknown.errorCode());
            assertTrue(waitElapsedMillis < 1_000L, "replay wait took " + waitElapsedMillis + "ms");

            // Once terminal, replay returns immediately even when absoluteDeadline has already passed.
            releaseSummary.countDown();
            CompactionOutcome first = firstFuture.get(5, TimeUnit.SECONDS);
            assertEquals(CompactionStatus.SKIPPED, first.status());
            clockNow.set(T0.plusSeconds(60));
            CompactionOutcome replay = rt2.getSession(sk).compact(req);
            assertEquals(CompactionStatus.SKIPPED, replay.status());
        } finally {
            releaseSummary.countDown();
        }
    }

    @Test
    void compactionAdmissionWaitHonorsTighterCallerDeadline() {
        ModelRef mainModel = ModelRef.mock("m-admit-dl-main");
        ContextPolicy policy = new ContextPolicy(
                new ContextBudget(2_000, 200, 0.80, 1),
                true, 100, 100, 0.55, 100, 128, 4, true, true, 1);
        InMemoryAgentStore store = new InMemoryAgentStore(Clock.fixed(T0, ZoneOffset.UTC));
        SessionKey sk = new SessionKey("t1", "u1", "s-admit-deadline");
        seedCompactionHistory(store, sk);
        AtomicInteger rejectedAdmissionWaits = new AtomicInteger();
        OperationalMetrics metrics = new OperationalMetrics() {
            @Override
            public void recordAdmissionWait(Duration waitDuration, boolean admitted) {
                if (!admitted) {
                    rejectedAdmissionWaits.incrementAndGet();
                }
            }
        };
        RunProfile profile = RunProfile.builder("admit-dl", mainModel)
                .defaultBudget(RunBudget.builder().maxActiveDuration(Duration.ofMillis(120)).build())
                .build();
        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(mainModel)
                .profile(profile)
                .defaultProfile(profile.id())
                .providerRegistry(new ProviderRegistry().register(new ScriptedMockProvider()))
                .store(store)
                .compaction(policy, new DefaultCompactionStrategy(
                        new DefaultTokenEstimator(),
                        new ModelSummaryGenerator(
                                new ScriptedMockProvider(), mainModel, ThinkingLevel.OFF)))
                .admissionPolicy(new ExecutionAdmissionPolicy(1, 1, 2, 2, Duration.ofSeconds(10)))
                .operationalMetrics(metrics)
                .autoRecovery(false)
                .build();
                ExecutionAdmissionController.AdmissionPermit heldPermit =
                        runtime.admissionController().acquireRun("other-tenant", null)) {
            AgentSession session = runtime.getSession(sk);
            long startNanos = System.nanoTime();
            JaException exceeded = assertThrows(
                    JaException.class, () -> session.compact(CompactionRequest.manual()));
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            assertEquals(JaErrorCode.BUDGET_EXCEEDED, exceeded.errorCode());
            assertTrue(elapsedMillis < 2_000L, "admission wait took " + elapsedMillis + "ms");
            assertEquals(1, rejectedAdmissionWaits.get());
        }
    }

    /** P1-04: a later sequential tool is never dispatched after an earlier call consumes the deadline. */
    @Test
    void sequentialToolBatchStopsBeforeSecondToolWhenRunDeadlineExpires() throws Exception {
        AtomicReference<Instant> nowRef = new AtomicReference<>(T0);
        Instant deadline = T0.plusMillis(200);
        AtomicInteger firstCalls = new AtomicInteger();
        AtomicInteger secondCalls = new AtomicInteger();
        AgentTool firstTool = new AgentTool() {
            @Override
            public ToolDefinition definition() {
                return new ToolDefinition(
                        "deadline_first", "Runs past the run deadline", JsonObject.empty());
            }

            @Override
            public ToolFlags flags() {
                return ToolFlags.builder().readOnly(false).replayPolicy(ReplayPolicy.SAFE).build();
            }

            @Override
            public CompletionStage<ToolResult> execute(
                    ToolCallContext context,
                    JsonObject arguments,
                    CancellationToken cancellation,
                    ToolUpdateSink updates) {
                firstCalls.incrementAndGet();
                nowRef.set(deadline);
                CompletableFuture<ToolResult> delayed = new CompletableFuture<>();
                CompletableFuture.delayedExecutor(400, TimeUnit.MILLISECONDS)
                        .execute(() -> delayed.complete(ToolResult.text("late result")));
                return delayed;
            }
        };
        AgentTool secondTool = new AgentTool() {
            @Override
            public ToolDefinition definition() {
                return new ToolDefinition(
                        "deadline_second", "Must remain undispatched", JsonObject.empty());
            }

            @Override
            public ToolFlags flags() {
                return ToolFlags.builder().readOnly(false).replayPolicy(ReplayPolicy.SAFE).build();
            }

            @Override
            public CompletionStage<ToolResult> execute(
                    ToolCallContext context,
                    JsonObject arguments,
                    CancellationToken cancellation,
                    ToolUpdateSink updates) {
                secondCalls.incrementAndGet();
                return CompletableFuture.completedFuture(ToolResult.text("unexpected"));
            }
        };
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueueToolCall("tc-deadline-first", "deadline_first", JsonObject.empty())
                .enqueueToolCall("tc-deadline-second", "deadline_second", JsonObject.empty());

        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(ModelRef.mock("m-p1-04-sequential-deadline"))
                .providerRegistry(new ProviderRegistry().register(provider))
                .tool(firstTool)
                .tool(secondTool)
                .budget(RunBudget.builder().deadline(deadline).build())
                .toolExecutionPolicy(new ToolExecutionPolicy(
                        Duration.ofSeconds(10), ToolExecutionMode.SEQUENTIAL, 1, 1))
                .clock(mutableClock(nowRef))
                .autoRecovery(false)
                .build()) {
            AgentRun<String> run = runtime.openSession().prompt("run two sequential tools");
            AgentResult<String> result = run.result().toCompletableFuture().get(5, TimeUnit.SECONDS);

            assertEquals(RunState.FAILED, result.state());
            assertEquals(JaErrorCode.BUDGET_EXCEEDED, result.failure().errorCode());
            assertEquals(1, firstCalls.get());
            assertEquals(0, secondCalls.get());
        }
    }

    /** P1-04: a slow SAFE invocation uses the remaining run deadline as its effective timeout. */
    @Test
    void safeToolInvocationTimeoutIsBoundedByRunDeadline() throws Exception {
        AtomicReference<Instant> nowRef = new AtomicReference<>(T0);
        Instant deadline = T0.plusMillis(200);
        AtomicInteger toolCalls = new AtomicInteger();
        AgentTool slowTool = new AgentTool() {
            @Override
            public ToolDefinition definition() {
                return new ToolDefinition(
                        "deadline_slow", "Never completes within the run deadline", JsonObject.empty());
            }

            @Override
            public ToolFlags flags() {
                return ToolFlags.builder().readOnly(false).replayPolicy(ReplayPolicy.SAFE).build();
            }

            @Override
            public CompletionStage<ToolResult> execute(
                    ToolCallContext context,
                    JsonObject arguments,
                    CancellationToken cancellation,
                    ToolUpdateSink updates) {
                toolCalls.incrementAndGet();
                nowRef.set(deadline);
                return new CompletableFuture<>();
            }
        };
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueueToolCall("tc-deadline-slow", "deadline_slow", JsonObject.empty());

        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(ModelRef.mock("m-p1-04-safe-deadline-timeout"))
                .providerRegistry(new ProviderRegistry().register(provider))
                .tool(slowTool)
                .budget(RunBudget.builder().deadline(deadline).build())
                .toolExecutionPolicy(new ToolExecutionPolicy(
                        Duration.ofSeconds(10), ToolExecutionMode.SEQUENTIAL, 1, 1))
                .clock(mutableClock(nowRef))
                .autoRecovery(false)
                .build()) {
            AgentRun<String> run = runtime.openSession().prompt("run a slow safe tool");
            long startedAt = System.nanoTime();
            AgentResult<String> result = run.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);

            assertEquals(RunState.FAILED, result.state());
            assertEquals(JaErrorCode.BUDGET_EXCEEDED, result.failure().errorCode());
            assertEquals(1, toolCalls.get());
            assertTrue(
                    elapsedMillis < 2_000L,
                    "tool wait exceeded the remaining run deadline: " + elapsedMillis + "ms");
        }
    }

    private static void assertSettingsCredential(
            String apiProtocol, String baseUrl, String apiKey, String expectedCredentialId) {
        ModelRef resolved = resolveModelFromSettings(apiProtocol, "test-model", baseUrl, apiKey);
        assertEquals(expectedCredentialId, resolved.credentialId());
    }

    private static ModelRef resolveModelFromSettings(
            String apiProtocol, String model, String baseUrl, String apiKey) {
        RuntimeSettings settings = RuntimeSettings.builder()
                .apiProtocol(apiProtocol)
                .model(model)
                .baseUrl(baseUrl)
                .apiKey(apiKey)
                .build();
        try (AgentRuntime runtime = AgentRuntime.builder()
                .settings(settings)
                .autoRecovery(false)
                .build()) {
            return runtime.model();
        }
    }

    private static RunEngine.RunHandle queueTestHandle(
            RunKey runKey,
            AtomicReference<AgentResult<?>> terminal,
            java.util.function.Supplier<List<UserMessage>> steeringSupplier) {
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
                // Ignored in focused queue-bounds unit test.
            }

            @Override
            public void emit(AgentEvent event) {
                // Ignored in focused queue-bounds unit test.
            }

            @Override
            public void complete(AgentResult<?> result) {
                terminal.set(result);
            }

            @Override
            public List<UserMessage> drainSteering(QueueDrainMode mode) {
                return steeringSupplier.get();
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
                return new ToolCatalog();
            }
        };
    }

    @Test
    void outputCorrectionRequestedPersistsDurableJournalEventAndLiveCursor() throws Exception {
        OutputContract<SummaryDto> contract = new OutputContract<>(
                "order_summary",
                SummaryDto.class,
                JsonObject.builder()
                        .put("type", "object")
                        .put("properties", JsonObject.builder()
                                .put("answer", JsonObject.builder().put("type", "string").build())
                                .build())
                        .put("required", io.github.kongweiguang.ja.ai.json.JsonArray.of(
                                new io.github.kongweiguang.ja.ai.json.JsonString("answer")))
                        .put("additionalProperties", false)
                        .build(),
                OutputStrategyMode.TOOL_FALLBACK,
                2);
        ModelRef model = ModelRef.mock("mock-correction-journal");
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueueToolCall(
                        "call-bad",
                        ToolFallbackStrategy.STRUCTURED_OUTPUT_TOOL,
                        JsonObject.builder().build())
                .enqueueToolCall(
                        "call-ok",
                        ToolFallbackStrategy.STRUCTURED_OUTPUT_TOOL,
                        JsonObject.builder().put("answer", "fixed").build());
        ProviderRegistry registry = new ProviderRegistry().register(provider);
        List<LiveRunEvent> liveEvents = new CopyOnWriteArrayList<>();
        LiveEventChannel recordingChannel = new LiveEventChannel() {
            @Override
            public void publish(RunKey key, LiveRunEvent event) {
                liveEvents.add(event);
            }

            @Override
            public AutoCloseable subscribe(RunKey key, EventSubscriber<LiveRunEvent> subscriber) {
                return () -> {};
            }
        };
        InMemoryAgentStore store = new InMemoryAgentStore();

        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(model)
                .store(store)
                .outputContract(contract)
                .providerRegistry(registry)
                .liveEventChannel(recordingChannel)
                .autoRecovery(false)
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun<SummaryDto> run = session.start(new RunRequest<>(
                    UserMessage.text("summarize"),
                    "op-corr-journal",
                    null,
                    RunOptions.empty(),
                    contract));
            AgentResult<SummaryDto> result =
                    run.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(RunState.COMPLETED, result.state());
            assertEquals("fixed", result.value().answer());

            List<JournalEvent> allJournal = store.readAfter(run.runKey(), 0L, 200);
            List<JournalEvent> journalCorrections = allJournal.stream()
                    .filter(event -> "output.correction_requested".equals(event.eventType()))
                    .toList();
            assertEquals(1, journalCorrections.size());
            JournalEvent persisted = journalCorrections.get(0);
            assertEquals(1, persisted.payload().getInt("attempt"));
            assertEquals(2, persisted.payload().getInt("maxAttempts"));
            assertEquals(0, persisted.payload().getInt("turnIndex"));
            assertEquals("order_summary", persisted.payload().getString("contractId"));
            assertEquals("TOOL_FALLBACK", persisted.payload().getString("strategyUsed"));

            List<JournalEvent> journalCompleted = allJournal.stream()
                    .filter(event -> "run.completed".equals(event.eventType()))
                    .toList();
            assertEquals(1, journalCompleted.size());
            assertEquals("TOOL_FALLBACK", journalCompleted.get(0).payload().getString("strategyUsed"));

            List<LiveRunEvent> liveCorrections = liveEvents.stream()
                    .filter(live -> live.event() instanceof AgentEvent.OutputCorrectionRequested)
                    .toList();
            assertEquals(1, liveCorrections.size());
            AgentEvent.OutputCorrectionRequested liveEvent =
                    (AgentEvent.OutputCorrectionRequested) liveCorrections.get(0).event();
            assertEquals(1, liveEvent.attempt());
            assertEquals(persisted.cursor(), liveCorrections.get(0).journalCursor());
        }
    }

    @Test
    void zeroCorrectionStructuredRunPersistsStrategyUsedOnCompleted() throws Exception {
        OutputContract<SummaryDto> contract = new OutputContract<>(
                "order_summary_direct",
                SummaryDto.class,
                JsonObject.builder()
                        .put("type", "object")
                        .put("properties", JsonObject.builder()
                                .put("answer", JsonObject.builder().put("type", "string").build())
                                .build())
                        .put("required", io.github.kongweiguang.ja.ai.json.JsonArray.of(
                                new io.github.kongweiguang.ja.ai.json.JsonString("answer")))
                        .put("additionalProperties", false)
                        .build(),
                OutputStrategyMode.TOOL_FALLBACK,
                2);
        ModelRef model = ModelRef.mock("mock-direct-strategy");
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueueToolCall(
                        "call-ok",
                        ToolFallbackStrategy.STRUCTURED_OUTPUT_TOOL,
                        JsonObject.builder().put("answer", "clean").build());
        ProviderRegistry registry = new ProviderRegistry().register(provider);
        InMemoryAgentStore store = new InMemoryAgentStore();

        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(model)
                .store(store)
                .outputContract(contract)
                .providerRegistry(registry)
                .autoRecovery(false)
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun<SummaryDto> run = session.start(new RunRequest<>(
                    UserMessage.text("summarize"),
                    "op-direct-strategy",
                    null,
                    RunOptions.empty(),
                    contract));
            AgentResult<SummaryDto> result =
                    run.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(RunState.COMPLETED, result.state());
            assertEquals("clean", result.value().answer());

            List<JournalEvent> allJournal = store.readAfter(run.runKey(), 0L, 200);
            assertTrue(allJournal.stream()
                    .noneMatch(event -> "output.correction_requested".equals(event.eventType())));
            List<JournalEvent> journalCompleted = allJournal.stream()
                    .filter(event -> "run.completed".equals(event.eventType()))
                    .toList();
            assertEquals(1, journalCompleted.size());
            assertEquals("TOOL_FALLBACK", journalCompleted.get(0).payload().getString("strategyUsed"));
        }
    }

    @Test
    void autoStructuredOutputUsesVisibleFilteredToolsForValidationAndJournalStrategy() throws Exception {
        ModelCapabilities noSchemaWithTools = new ModelCapabilities(
                true,
                true,
                false,
                true,
                Set.of(MediaModality.TEXT),
                Set.of(),
                AttachmentLimits.defaults());
        ModelRef model = ModelRef.mock("mock-auto-filtered-tools").withCapabilities(noSchemaWithTools);
        AgentTool hiddenTool = new AgentTool() {
            @Override
            public ToolDefinition definition() {
                return new ToolDefinition(
                        "hidden_tool",
                        "Hidden by profile allowlist",
                        JsonObject.builder().put("type", "object").build());
            }

            @Override
            public CompletionStage<ToolResult> execute(
                    ToolCallContext context,
                    JsonObject arguments,
                    CancellationToken cancellation,
                    ToolUpdateSink updates) {
                return CompletableFuture.completedFuture(ToolResult.text("should not execute"));
            }
        };
        OutputContract<SummaryDto> contract = new OutputContract<>(
                "auto_summary_filtered",
                SummaryDto.class,
                JsonObject.builder()
                        .put("type", "object")
                        .put("properties", JsonObject.builder()
                                .put("answer", JsonObject.builder().put("type", "string").build())
                                .build())
                        .put("required", io.github.kongweiguang.ja.ai.json.JsonArray.of(
                                new io.github.kongweiguang.ja.ai.json.JsonString("answer")))
                        .put("additionalProperties", false)
                        .build(),
                OutputStrategyMode.AUTO,
                2);
        // Hide the registered business tool via a non-empty allowlist containing only an unrelated name.
        RunProfile profile = RunProfile.builder("filtered-auto-profile", model)
                .allowedTools(Set.of("unrelated_tool_only"))
                .build();
        AtomicReference<CompletionRequest> capturedRequest = new AtomicReference<>();
        ModelProvider provider = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                capturedRequest.set(request);
                return new MockModelProvider()
                        .enqueueText("{\"answer\":\"native-ok\"}")
                        .stream(request, cancellation, sink);
            }
        };
        ProviderRegistry registry = new ProviderRegistry().register(provider);
        InMemoryAgentStore store = new InMemoryAgentStore();

        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(model)
                .profile(profile)
                .defaultProfile(profile.id())
                .tool(hiddenTool)
                .store(store)
                .outputContract(contract)
                .providerRegistry(registry)
                .autoRecovery(false)
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun<SummaryDto> run = session.start(new RunRequest<>(
                    UserMessage.text("summarize"),
                    "op-auto-filtered",
                    null,
                    RunOptions.empty(),
                    contract));
            AgentResult<SummaryDto> result =
                    run.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(RunState.COMPLETED, result.state());
            assertEquals("native-ok", result.value().answer());

            CompletionRequest outbound = capturedRequest.get();
            assertNotNull(outbound);
            assertNotNull(outbound.responseFormat());
            assertTrue(outbound.tools().isEmpty());

            List<JournalEvent> journalCompleted = store.readAfter(run.runKey(), 0L, 200).stream()
                    .filter(event -> "run.completed".equals(event.eventType()))
                    .toList();
            assertEquals(1, journalCompleted.size());
            assertEquals(
                    "NATIVE_JSON_SCHEMA",
                    journalCompleted.get(0).payload().getString("strategyUsed"));
        }
    }

    /** P1-02: a committed native rejection fallback must finish without another model response after recovery. */
    @Test
    void autoNativeFallbackStrategySurvivesFinalizeCrashAndRecoversTypedOutput() throws Exception {
        AtomicReference<Instant> nowRef = new AtomicReference<>(T0);
        Clock clock = mutableClock(nowRef);
        InMemoryAgentStore backing = new InMemoryAgentStore(clock);
        CountDownLatch crashInjected = new CountDownLatch(1);
        AgentStore crashStore = crashAfterFinalizationResponse(backing, crashInjected);
        AtomicInteger modelCalls = new AtomicInteger();
        ScriptedMockProvider fallbackResponse = new ScriptedMockProvider().enqueueToolCall(
                "tc-auto-fallback",
                ToolFallbackStrategy.STRUCTURED_OUTPUT_TOOL,
                JsonObject.builder().put("answer", "fallback-recovered").build());
        ModelProvider provider = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                if (modelCalls.incrementAndGet() == 1) {
                    throw JaException.of(
                            JaErrorCode.UNSUPPORTED_RESPONSE_FORMAT,
                            false,
                            400,
                            null,
                            "native response format rejected",
                            null);
                }
                return fallbackResponse.stream(request, cancellation, sink);
            }
        };
        ModelRef model = ModelRef.mock("m-wave20b-native-fallback")
                .withCapabilities(ModelCapabilities.openAiOfficialDefaults());
        OutputContract<SummaryDto> contract = summaryContract(
                "wave20b_auto_fallback_recovery", OutputStrategyMode.AUTO, 2);
        AtomicReference<RunKey> runKeyRef = new AtomicReference<>();

        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(model)
                .providerRegistry(new ProviderRegistry().register(provider))
                .store(crashStore)
                .clock(clock)
                .outputContract(contract)
                .executingClaimLease(Duration.ofSeconds(30))
                .autoRecovery(false)
                .build()) {
            AgentRun<SummaryDto> run = runtime.openSession().promptStructured(
                    UserMessage.text("return the typed summary"), contract);
            runKeyRef.set(run.runKey());
            assertTrue(crashInjected.await(5, TimeUnit.SECONDS));
            RunCheckpoint checkpoint = backing.findCheckpoint(run.runKey()).orElseThrow();
            assertEquals(ExecutionPhase.FINALIZE_TURN, checkpoint.phase());
            assertEquals(OutputStrategyMode.TOOL_FALLBACK, checkpoint.output().effectiveStrategy());
            assertEquals(2, modelCalls.get());
        }

        RunKey runKey = runKeyRef.get();
        assertNotNull(runKey);
        nowRef.set(T0.plusSeconds(60));
        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(model)
                .providerRegistry(new ProviderRegistry().register(provider))
                .store(crashStore)
                .clock(clock)
                .outputContract(contract)
                .executingClaimLease(Duration.ofSeconds(30))
                .autoRecovery(false)
                .build()) {
            assertEquals(1, runtime.recoveryScanner().scanOnce().claimedRuns());
            AgentSession session = runtime.findSession(runKey.sessionKey()).orElseThrow();
            AgentRun<?> recoveredRun = session.findRun(runKey.runId()).orElseThrow();
            AgentResult<?> result = recoveredRun.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(RunState.COMPLETED, result.state());
            SummaryDto value = assertInstanceOf(SummaryDto.class, result.value());
            assertEquals("fallback-recovered", value.answer());
            assertEquals(2, modelCalls.get(), "Finalize recovery must not make another model request");

            JournalEvent completed = backing.readAfter(runKey, 0L, 200).stream()
                    .filter(event -> "run.completed".equals(event.eventType()))
                    .findFirst()
                    .orElseThrow();
            assertEquals("TOOL_FALLBACK", completed.payload().getString("strategyUsed"));
        }
    }

    /** P1-02: recovery uses TurnPlan's frozen empty tool set even while the live catalog has a tool. */
    @Test
    void frozenEmptyTurnPlanPreservesNativeStrategyAcrossFinalizeRecovery() throws Exception {
        AtomicReference<Instant> nowRef = new AtomicReference<>(T0);
        Clock clock = mutableClock(nowRef);
        InMemoryAgentStore backing = new InMemoryAgentStore(clock);
        CountDownLatch crashInjected = new CountDownLatch(1);
        AgentStore crashStore = crashAfterFinalizationResponse(backing, crashInjected);
        AtomicInteger modelCalls = new AtomicInteger();
        AtomicReference<CompletionRequest> capturedRequest = new AtomicReference<>();
        ScriptedMockProvider scripted = new ScriptedMockProvider().enqueueText("{\"answer\":\"native-recovered\"}");
        ModelProvider provider = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                modelCalls.incrementAndGet();
                capturedRequest.set(request);
                return scripted.stream(request, cancellation, sink);
            }
        };
        ModelCapabilities nativeWithoutTools = new ModelCapabilities(
                true,
                true,
                false,
                true,
                Set.of(MediaModality.TEXT),
                Set.of(),
                AttachmentLimits.defaults());
        ModelRef model = ModelRef.mock("m-wave20b-frozen-empty-tools").withCapabilities(nativeWithoutTools);
        OutputContract<SummaryDto> contract = summaryContract(
                "wave20b_frozen_empty_tools", OutputStrategyMode.AUTO, 2);
        AgentTool catalogTool = new AgentTool() {
            @Override
            public ToolDefinition definition() {
                return new ToolDefinition(
                        "catalog_business_tool", "Remains in the runtime catalog", JsonObject.empty());
            }

            @Override
            public CompletionStage<ToolResult> execute(
                    ToolCallContext context,
                    JsonObject arguments,
                    CancellationToken cancellation,
                    ToolUpdateSink updates) {
                return CompletableFuture.completedFuture(ToolResult.text("unused"));
            }
        };
        TurnPlanner narrowAllTools = (context, profile) -> new TurnPlan(
                context.model(),
                Set.of("not-in-the-catalog"),
                null,
                context.thinkingLevel(),
                PromptCachePolicy.off());
        AtomicReference<RunKey> runKeyRef = new AtomicReference<>();

        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(model)
                .providerRegistry(new ProviderRegistry().register(provider))
                .store(crashStore)
                .clock(clock)
                .outputContract(contract)
                .tool(catalogTool)
                .turnPlanner(narrowAllTools)
                .executingClaimLease(Duration.ofSeconds(30))
                .autoRecovery(false)
                .build()) {
            AgentRun<SummaryDto> run = runtime.openSession().promptStructured(
                    UserMessage.text("use the narrowed native response"), contract);
            runKeyRef.set(run.runKey());
            assertTrue(crashInjected.await(5, TimeUnit.SECONDS));
            RunCheckpoint checkpoint = backing.findCheckpoint(run.runKey()).orElseThrow();
            assertEquals(ExecutionPhase.FINALIZE_TURN, checkpoint.phase());
            assertNotNull(checkpoint.turn().executableTools());
            assertTrue(checkpoint.turn().executableTools().isEmpty());
            assertEquals(OutputStrategyMode.NATIVE_JSON_SCHEMA, checkpoint.output().effectiveStrategy());
            assertNotNull(capturedRequest.get().responseFormat());
            assertTrue(capturedRequest.get().tools().isEmpty());
            assertEquals(1, modelCalls.get());
        }

        RunKey runKey = runKeyRef.get();
        assertNotNull(runKey);
        nowRef.set(T0.plusSeconds(60));
        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(model)
                .providerRegistry(new ProviderRegistry().register(provider))
                .store(crashStore)
                .clock(clock)
                .outputContract(contract)
                .tool(catalogTool)
                .turnPlanner(narrowAllTools)
                .executingClaimLease(Duration.ofSeconds(30))
                .autoRecovery(false)
                .build()) {
            assertEquals(1, runtime.recoveryScanner().scanOnce().claimedRuns());
            AgentSession session = runtime.findSession(runKey.sessionKey()).orElseThrow();
            AgentResult<?> result = session.findRun(runKey.runId())
                    .orElseThrow()
                    .result()
                    .toCompletableFuture()
                    .get(5, TimeUnit.SECONDS);
            assertEquals(RunState.COMPLETED, result.state());
            assertEquals("native-recovered", assertInstanceOf(SummaryDto.class, result.value()).answer());
            assertEquals(1, modelCalls.get(), "Finalize recovery must not make another model request");

            JournalEvent completed = backing.readAfter(runKey, 0L, 200).stream()
                    .filter(event -> "run.completed".equals(event.eventType()))
                    .findFirst()
                    .orElseThrow();
            assertEquals("NATIVE_JSON_SCHEMA", completed.payload().getString("strategyUsed"));
        }
    }

    /** P1-03: an unregistered contract pinned by the live observer resumes after its approval is granted. */
    @Test
    void unregisteredStructuredContractResumesAfterApprovalInSameRuntime() throws Exception {
        ModelRef model = ModelRef.mock("m-wave20b-live-contract");
        OutputContract<SummaryDto> contract = summaryContract(
                "wave20b_live_contract", OutputStrategyMode.TOOL_FALLBACK, 1);
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueueToolCall("tc-wave20b-approval", "wave20b_approval_tool", JsonObject.empty())
                .enqueueToolCall(
                        "tc-wave20b-output",
                        ToolFallbackStrategy.STRUCTURED_OUTPUT_TOOL,
                        JsonObject.builder().put("answer", "approved-and-resumed").build());
        InMemoryAgentStore store = new InMemoryAgentStore();

        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(model)
                .providerRegistry(new ProviderRegistry().register(provider))
                .store(store)
                .tool(approvalRequiredTool("wave20b_approval_tool"))
                .approvalPolicy(ApprovalPolicy.defaults())
                .autoRecovery(false)
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun<SummaryDto> run = session.promptStructured(
                    UserMessage.text("request approval before returning the DTO"), contract);
            SuspensionBatch batch = awaitSuspension(session, run.runId());
            session.submitSuspension(
                    run.runId(),
                    batch.batchId(),
                    new SuspensionSubmission(
                            batch.items().getFirst().itemId(),
                            batch.revision(),
                            "wave20b-approve-live-contract",
                            "operator",
                            new ApprovalAnswer(true, "approved")));

            AgentResult<SummaryDto> result = run.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(RunState.COMPLETED, result.state());
            assertEquals("approved-and-resumed", result.value().answer());
        }
    }

    /** P1-03: a runtime without the unregistered contract rejects and fails its local observer without failing the shared row. */
    @Test
    void freshRuntimeRejectsUnregisteredStructuredContractWithoutStrandingObserver() throws Exception {
        ModelRef model = ModelRef.mock("m-wave20b-missing-contract");
        OutputContract<SummaryDto> contract = summaryContract(
                "wave20b_missing_contract", OutputStrategyMode.TOOL_FALLBACK, 1);
        AtomicInteger modelCalls = new AtomicInteger();
        ScriptedMockProvider scripted = new ScriptedMockProvider()
                .enqueueToolCall("tc-wave20b-peer-approval", "wave20b_peer_approval_tool", JsonObject.empty())
                .enqueueToolCall(
                        "tc-wave20b-peer-output",
                        ToolFallbackStrategy.STRUCTURED_OUTPUT_TOOL,
                        JsonObject.builder().put("answer", "should-not-run-here").build());
        ModelProvider provider = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                modelCalls.incrementAndGet();
                return scripted.stream(request, cancellation, sink);
            }
        };
        InMemoryAgentStore store = new InMemoryAgentStore();
        AgentStore originalStore = store;

        try (AgentRuntime ownerRuntime = AgentRuntime.builder()
                .model(model)
                .providerRegistry(new ProviderRegistry().register(provider))
                .store(originalStore)
                .tool(approvalRequiredTool("wave20b_peer_approval_tool"))
                .approvalPolicy(ApprovalPolicy.defaults())
                .autoRecovery(false)
                .build()) {
            AgentSession ownerSession = ownerRuntime.openSession();
            AgentRun<SummaryDto> ownerRun = ownerSession.promptStructured(
                    UserMessage.text("request approval before cross-runtime recovery"), contract);
            SuspensionBatch batch = awaitSuspension(ownerSession, ownerRun.runId());

            try (AgentRuntime peerRuntime = AgentRuntime.builder()
                    .model(model)
                    .providerRegistry(new ProviderRegistry().register(provider))
                    .store(store)
                    .tool(approvalRequiredTool("wave20b_peer_approval_tool"))
                    .approvalPolicy(ApprovalPolicy.defaults())
                    .autoRecovery(false)
                    .build()) {
                AgentSession peerSession = peerRuntime.findSession(ownerRun.runKey().sessionKey()).orElseThrow();
                AgentRun<?> peerObserver = peerSession.findRun(ownerRun.runId()).orElseThrow();
                peerSession.submitSuspension(
                        ownerRun.runId(),
                        batch.batchId(),
                        new SuspensionSubmission(
                                batch.items().getFirst().itemId(),
                                batch.revision(),
                                "wave20b-approve-missing-contract",
                                "operator",
                                new ApprovalAnswer(true, "approved")));

                ExecutionException observationFailure = assertThrows(
                        ExecutionException.class,
                        () -> peerObserver.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
                assertTrue(observationFailure.getCause().getMessage().contains("OUTPUT_CONTRACT_MISSING"));
                JaException resumeFailure = assertThrows(
                        JaException.class, () -> peerSession.resumeRun(ownerRun.runKey()));
                assertTrue(resumeFailure.getMessage().contains("OUTPUT_CONTRACT_MISSING"));
                assertEquals(RunState.SUSPENDED, store.findRun(ownerRun.runKey()).orElseThrow().state());
                assertEquals(1, modelCalls.get());
            }
        }
    }

    /** P1-06: session-level steer and follow-up accepted after the final empty drain transfer to the next run once. */
    @Test
    void postBoundaryDeferredCommandsTransferOnceToNextRun() throws Exception {
        ModelRef model = ModelRef.mock("m-wave25-deferred-transfer");
        InMemoryAgentStore baseStore = new InMemoryAgentStore();
        AtomicBoolean pauseOnce = new AtomicBoolean(true);
        CountDownLatch beforeFinish = new CountDownLatch(1);
        CountDownLatch releaseFinish = new CountDownLatch(1);
        AgentStore pausingStore = (AgentStore) Proxy.newProxyInstance(
                AgentStore.class.getClassLoader(),
                new Class<?>[] {AgentStore.class},
                (proxy, method, args) -> {
                    if ("commit".equals(method.getName())
                            && args != null
                            && args.length == 1
                            && args[0] instanceof RunCommit.FinishRun
                            && pauseOnce.compareAndSet(true, false)) {
                        beforeFinish.countDown();
                        try {
                            assertTrue(releaseFinish.await(5, TimeUnit.SECONDS), "releaseFinish timed out");
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException("Interrupted waiting to finish Run A", interrupted);
                        }
                    }
                    return invokeStore(baseStore, method, args);
                });

        AtomicReference<String> phase = new AtomicReference<>("A");
        List<String> runBUserTexts = new CopyOnWriteArrayList<>();
        List<String> runCUserTexts = new CopyOnWriteArrayList<>();
        ModelProvider provider = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                List<String> userTexts = request.messages().stream()
                        .filter(UserMessage.class::isInstance)
                        .map(Object::toString)
                        .toList();
                if ("B".equals(phase.get())) {
                    runBUserTexts.clear();
                    runBUserTexts.addAll(userTexts);
                } else if ("C".equals(phase.get())) {
                    runCUserTexts.clear();
                    runCUserTexts.addAll(userTexts);
                }
                return new ScriptedMockProvider().enqueueText("ok").stream(request, cancellation, sink);
            }
        };

        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(model)
                .providerRegistry(new ProviderRegistry().register(provider))
                .store(pausingStore)
                .autoRecovery(false)
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun<String> runA = session.prompt(UserMessage.text("run-a"));
            try {
                assertTrue(beforeFinish.await(5, TimeUnit.SECONDS), "Run A did not reach FinishRun");
                session.steer(UserMessage.text("deferred-steer"));
                session.followUp(UserMessage.text("deferred-follow-up"));
            } finally {
                releaseFinish.countDown();
            }
            assertEquals(RunState.COMPLETED, runA.result().toCompletableFuture().get(5, TimeUnit.SECONDS).state());

            phase.set("B");
            AgentRun<String> runB = session.prompt(UserMessage.text("run-b"));
            assertEquals(RunState.COMPLETED, runB.result().toCompletableFuture().get(5, TimeUnit.SECONDS).state());
            assertEquals(1, runBUserTexts.stream().filter(t -> t.contains("deferred-steer")).count());
            assertEquals(1, runBUserTexts.stream().filter(t -> t.contains("deferred-follow-up")).count());

            phase.set("C");
            AgentRun<String> runC = session.prompt(UserMessage.text("run-c"));
            assertEquals(RunState.COMPLETED, runC.result().toCompletableFuture().get(5, TimeUnit.SECONDS).state());
            assertEquals(1, runCUserTexts.stream().filter(t -> t.contains("deferred-steer")).count());
            assertEquals(1, runCUserTexts.stream().filter(t -> t.contains("deferred-follow-up")).count());
        }
    }

    /** P1-06: reconciling a stale peer-owned run during Run B's FinishRun window preserves deferred commands. */
    @Test
    void stalePeerRunReconciliationDoesNotOverwriteActiveRunBoundary() throws Exception {
        ModelRef model = ModelRef.mock("m-wave26-stale-peer-boundary");
        InMemoryAgentStore baseStore = new InMemoryAgentStore();
        CountDownLatch runAStarted = new CountDownLatch(1);
        CountDownLatch releaseRunA = new CountDownLatch(1);
        CountDownLatch runBBeforeFinish = new CountDownLatch(1);
        CountDownLatch releaseRunBFinish = new CountDownLatch(1);
        AtomicBoolean pauseRunBFinishOnce = new AtomicBoolean(true);
        AtomicBoolean releaseOnPeerSnapshot = new AtomicBoolean(false);
        AtomicReference<String> runAId = new AtomicReference<>("");
        AtomicReference<AgentRun<String>> runARef = new AtomicReference<>();

        ModelProvider ownerProvider = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                runAStarted.countDown();
                try {
                    assertTrue(releaseRunA.await(5, TimeUnit.SECONDS), "releaseRunA timed out");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted waiting to release Run A", interrupted);
                }
                return new ScriptedMockProvider().enqueueText("a-done").stream(request, cancellation, sink);
            }
        };

        AtomicReference<String> peerPhase = new AtomicReference<>("B");
        List<String> runCUserTexts = new CopyOnWriteArrayList<>();
        ModelProvider peerProvider = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                if ("C".equals(peerPhase.get())) {
                    runCUserTexts.clear();
                    runCUserTexts.addAll(request.messages().stream()
                            .filter(UserMessage.class::isInstance)
                            .map(Object::toString)
                            .toList());
                }
                return new ScriptedMockProvider().enqueueText("ok").stream(request, cancellation, sink);
            }
        };

        AgentStore peerStore = (AgentStore) Proxy.newProxyInstance(
                AgentStore.class.getClassLoader(),
                new Class<?>[] {AgentStore.class},
                (proxy, method, args) -> {
                    if ("find".equals(method.getName())
                            && releaseOnPeerSnapshot.compareAndSet(true, false)) {
                        // Release Run A AFTER peerSession.prompt("run-b") ran its initial
                        // reconcileLocalHandles() and BEFORE snapshot() reads expectedSessionVersion
                        // and expectedTipEntryId, so A stays pinned in reconcilableRunsById while
                        // B is cleanly admitted and enters FinishRun.
                        releaseRunA.countDown();
                        AgentRun<String> runA = runARef.get();
                        assertNotNull(runA, "runA must be started before peer snapshot");
                        assertEquals(
                                RunState.COMPLETED,
                                runA.result().toCompletableFuture().get(5, TimeUnit.SECONDS).state());
                    }
                    if ("commit".equals(method.getName())
                            && args != null
                            && args.length == 1
                            && args[0] instanceof RunCommit.FinishRun finish
                            && !finish.runKey().runId().equals(runAId.get())
                            && pauseRunBFinishOnce.compareAndSet(true, false)) {
                        runBBeforeFinish.countDown();
                        try {
                            assertTrue(releaseRunBFinish.await(5, TimeUnit.SECONDS), "releaseRunBFinish timed out");
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException("Interrupted waiting to finish Run B", interrupted);
                        }
                    }
                    return invokeStore(baseStore, method, args);
                });

        try (AgentRuntime ownerRuntime = AgentRuntime.builder()
                .model(model)
                .providerRegistry(new ProviderRegistry().register(ownerProvider))
                .store(baseStore)
                .autoRecovery(false)
                .build();
                AgentRuntime peerRuntime = AgentRuntime.builder()
                        .model(model)
                        .providerRegistry(new ProviderRegistry().register(peerProvider))
                        .store(peerStore)
                        .autoRecovery(false)
                        .build()) {
            AgentSession ownerSession = ownerRuntime.openSession();
            AgentRun<String> runA = ownerSession.prompt(UserMessage.text("run-a"));
            runAId.set(runA.runId());
            runARef.set(runA);
            try {
                assertTrue(runAStarted.await(5, TimeUnit.SECONDS), "Run A did not start");

                AgentSession peerSession = peerRuntime.findSession(runA.runKey().sessionKey()).orElseThrow();
                assertTrue(peerSession.findRun(runA.runId()).isPresent(), "peer should pin running Run A");

                releaseOnPeerSnapshot.set(true);
                AgentRun<String> runB = peerSession.prompt(UserMessage.text("run-b"));
                try {
                    assertTrue(runBBeforeFinish.await(5, TimeUnit.SECONDS), "Run B did not reach FinishRun");
                    // Triggers reconcileLocalHandles() which drains stale Run A during B's FinishRun window.
                    peerSession.steer(UserMessage.text("deferred-steer-b"));
                    peerSession.followUp(UserMessage.text("deferred-follow-up-b"));
                } finally {
                    releaseRunBFinish.countDown();
                }
                assertEquals(RunState.COMPLETED, runB.result().toCompletableFuture().get(5, TimeUnit.SECONDS).state());

                peerPhase.set("C");
                AgentRun<String> runC = peerSession.prompt(UserMessage.text("run-c"));
                assertEquals(RunState.COMPLETED, runC.result().toCompletableFuture().get(5, TimeUnit.SECONDS).state());
                assertEquals(1, runCUserTexts.stream().filter(t -> t.contains("deferred-steer-b")).count());
                assertEquals(1, runCUserTexts.stream().filter(t -> t.contains("deferred-follow-up-b")).count());
            } finally {
                releaseRunA.countDown();
                releaseRunBFinish.countDown();
            }
        }
    }

    /** Creates the stable test contract shared by structured-output recovery scenarios. */
    private static OutputContract<SummaryDto> summaryContract(
            String id, OutputStrategyMode strategy, int maxCorrectionAttempts) {
        return new OutputContract<>(
                id,
                SummaryDto.class,
                JsonObject.builder()
                        .put("type", "object")
                        .put("properties", JsonObject.builder()
                                .put("answer", JsonObject.builder().put("type", "string").build())
                                .build())
                        .put("required", io.github.kongweiguang.ja.ai.json.JsonArray.of(
                                new io.github.kongweiguang.ja.ai.json.JsonString("answer")))
                        .put("additionalProperties", false)
                        .build(),
                strategy,
                maxCorrectionAttempts);
    }

    /** Creates an approval-gated idempotent test tool for same-runtime and peer recovery scenarios. */
    private static AgentTool approvalRequiredTool(String name) {
        return new AgentTool() {
            @Override
            public ToolDefinition definition() {
                return new ToolDefinition(name, "Requires explicit approval", JsonObject.empty());
            }

            @Override
            public ToolFlags flags() {
                return ToolFlags.builder()
                        .requiresApproval(true)
                        .replayPolicy(ReplayPolicy.SAFE)
                        .build();
            }

            @Override
            public CompletionStage<ToolResult> execute(
                    ToolCallContext context,
                    JsonObject arguments,
                    CancellationToken cancellation,
                    ToolUpdateSink updates) {
                return CompletableFuture.completedFuture(ToolResult.text("approval completed"));
            }
        };
    }

    /** Commits one finalized response and then simulates process loss before {@code FINALIZE_TURN}. */
    private static AgentStore crashAfterFinalizationResponse(
            AgentStore backing, CountDownLatch crashInjected) {
        AtomicBoolean injectOnce = new AtomicBoolean(true);
        return (AgentStore) Proxy.newProxyInstance(
                AgentStore.class.getClassLoader(),
                new Class<?>[] {AgentStore.class},
                (proxy, method, args) -> {
                    if ("commit".equals(method.getName())
                            && args != null
                            && args.length == 1
                            && args[0] instanceof RunCommit.CommitModelResponse response
                            && response.nextPhase() == ExecutionPhase.FINALIZE_TURN
                            && injectOnce.compareAndSet(true, false)) {
                        Object committed = invokeStore(backing, method, args);
                        crashInjected.countDown();
                        throw new SessionConflictException(
                                response.runKey().sessionId(), "simulated crash after response commit");
                    }
                    return invokeStore(backing, method, args);
                });
    }

    /** Waits for an approval suspension to become visible without relying on a scheduler delay. */
    private static SuspensionBatch awaitSuspension(AgentSession session, String runId)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000L;
        while (System.currentTimeMillis() < deadline) {
            Optional<SuspensionBatch> batch = session.openSuspension(runId);
            if (batch.isPresent()) {
                return batch.get();
            }
            Thread.sleep(10);
        }
        throw new AssertionError("Run did not suspend for approval within the test deadline");
    }

    private static Clock mutableClock(AtomicReference<Instant> nowRef) {
        return new Clock() {
            @Override
            public ZoneOffset getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return nowRef.get();
            }
        };
    }
}
