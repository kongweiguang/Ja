/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.execution.ExecutionPhase;
import io.github.kongweiguang.ja.agent.execution.OutputProgress;
import io.github.kongweiguang.ja.agent.execution.PendingQueues;
import io.github.kongweiguang.ja.agent.execution.RunCheckpoint;
import io.github.kongweiguang.ja.agent.execution.TurnSnapshot;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntent;
import io.github.kongweiguang.ja.agent.execution.internal.ExecutionSegment;
import io.github.kongweiguang.ja.agent.execution.internal.RecoveryValidator;
import io.github.kongweiguang.ja.agent.execution.internal.RunReconciler;
import io.github.kongweiguang.ja.agent.execution.internal.RunRecoveryScanner;
import io.github.kongweiguang.ja.agent.execution.internal.SegmentLease;
import io.github.kongweiguang.ja.agent.execution.internal.StoredRunResultResolver;
import io.github.kongweiguang.ja.agent.governance.ExecutionAdmissionController;
import io.github.kongweiguang.ja.agent.governance.ExecutionAdmissionPolicy;
import io.github.kongweiguang.ja.agent.governance.PendingQueuePolicy;
import io.github.kongweiguang.ja.agent.governance.RunAccounting;
import io.github.kongweiguang.ja.agent.internal.PendingMessageQueue;
import io.github.kongweiguang.ja.agent.internal.SessionLifecycle;
import io.github.kongweiguang.ja.agent.output.OutputContract;
import io.github.kongweiguang.ja.agent.output.OutputStrategyMode;
import io.github.kongweiguang.ja.agent.output.ToolFallbackStrategy;
import io.github.kongweiguang.ja.agent.profile.RunFingerprints;
import io.github.kongweiguang.ja.agent.profile.RunProfile;
import io.github.kongweiguang.ja.agent.profile.RunProfileSnapshot;
import io.github.kongweiguang.ja.agent.run.AgentResult;
import io.github.kongweiguang.ja.agent.run.AgentRun;
import io.github.kongweiguang.ja.agent.run.DrainResult;
import io.github.kongweiguang.ja.agent.run.ExecutionFence;
import io.github.kongweiguang.ja.agent.run.ProfileRunRequest;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunOptions;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.run.RuntimeState;
import io.github.kongweiguang.ja.agent.session.EntryBatch;
import io.github.kongweiguang.ja.agent.session.EntryType;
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
import io.github.kongweiguang.ja.agent.subrun.CancelSubtaskTool;
import io.github.kongweiguang.ja.agent.subrun.ChildRunHandle;
import io.github.kongweiguang.ja.agent.subrun.ChildRunRequest;
import io.github.kongweiguang.ja.agent.subrun.ChildRunResult;
import io.github.kongweiguang.ja.agent.subrun.SubRunExecutor;
import io.github.kongweiguang.ja.agent.support.ScriptedMockProvider;
import io.github.kongweiguang.ja.agent.suspension.ChildWaitResult;
import io.github.kongweiguang.ja.agent.suspension.SuspensionService;
import io.github.kongweiguang.ja.agent.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.tool.ToolResult;
import io.github.kongweiguang.ja.agent.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.agent.tool.internal.NetworkntJsonSchemaValidator;
import io.github.kongweiguang.ja.agent.trace.TraceContext;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.StopReason;
import io.github.kongweiguang.ja.ai.model.TextContent;
import io.github.kongweiguang.ja.ai.model.Usage;
import io.github.kongweiguang.ja.ai.model.UserMessage;
import io.github.kongweiguang.ja.ai.spi.ProviderRegistry;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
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
}
