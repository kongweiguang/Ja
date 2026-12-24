/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.phase10;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.AgentSession;
import io.github.kongweiguang.ja.agent.execution.ExecutionPhase;
import io.github.kongweiguang.ja.agent.execution.OutputProgress;
import io.github.kongweiguang.ja.agent.execution.PendingQueues;
import io.github.kongweiguang.ja.agent.execution.RunCheckpoint;
import io.github.kongweiguang.ja.agent.execution.TurnSnapshot;
import io.github.kongweiguang.ja.agent.execution.intent.OutcomeDisposition;
import io.github.kongweiguang.ja.agent.execution.intent.OutcomeResolutionRequest;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntent;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntentState;
import io.github.kongweiguang.ja.agent.governance.ExecutionAdmissionController;
import io.github.kongweiguang.ja.agent.governance.ExecutionAdmissionPolicy;
import io.github.kongweiguang.ja.agent.governance.RunAccounting;
import io.github.kongweiguang.ja.agent.output.OutputContract;
import io.github.kongweiguang.ja.agent.phase9.Phase9TestFixtures;
import io.github.kongweiguang.ja.agent.profile.RunProfile;
import io.github.kongweiguang.ja.agent.profile.RunProfileSnapshot;
import io.github.kongweiguang.ja.agent.run.AgentResult;
import io.github.kongweiguang.ja.agent.run.AgentRun;
import io.github.kongweiguang.ja.agent.run.ExecutionFence;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.session.EntryBatch;
import io.github.kongweiguang.ja.agent.session.EntryType;
import io.github.kongweiguang.ja.agent.session.SessionEntry;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.session.SessionReadView;
import io.github.kongweiguang.ja.agent.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.session.SessionTree;
import io.github.kongweiguang.ja.agent.session.attachment.StoredAttachment;
import io.github.kongweiguang.ja.agent.store.AgentStore;
import io.github.kongweiguang.ja.agent.store.CancelRequest;
import io.github.kongweiguang.ja.agent.store.CancelResult;
import io.github.kongweiguang.ja.agent.store.DueSuspensionCursor;
import io.github.kongweiguang.ja.agent.store.JournalEvent;
import io.github.kongweiguang.ja.agent.store.RecoveryCursor;
import io.github.kongweiguang.ja.agent.store.RenewResult;
import io.github.kongweiguang.ja.agent.store.RetentionBatchResult;
import io.github.kongweiguang.ja.agent.store.RunStatus;
import io.github.kongweiguang.ja.agent.store.StoredOperation;
import io.github.kongweiguang.ja.agent.store.StoredRun;
import io.github.kongweiguang.ja.agent.store.codec.MessageCodec;
import io.github.kongweiguang.ja.agent.store.command.ChildRunAdmission;
import io.github.kongweiguang.ja.agent.store.command.CommitResult;
import io.github.kongweiguang.ja.agent.store.command.RunCommit;
import io.github.kongweiguang.ja.agent.store.command.StartRunCommand;
import io.github.kongweiguang.ja.agent.store.command.SuspensionSubmitResult;
import io.github.kongweiguang.ja.agent.store.local.InMemoryAgentStore;
import io.github.kongweiguang.ja.agent.subrun.ChildRunHandle;
import io.github.kongweiguang.ja.agent.subrun.ChildRunRequest;
import io.github.kongweiguang.ja.agent.subrun.ChildRunResult;
import io.github.kongweiguang.ja.agent.subrun.DefaultSubRunExecutor;
import io.github.kongweiguang.ja.agent.subrun.InitialContextSeed;
import io.github.kongweiguang.ja.agent.subrun.SubRunPolicy;
import io.github.kongweiguang.ja.agent.subrun.WaitSubtasksTool;
import io.github.kongweiguang.ja.agent.suspension.ApprovalAnswer;
import io.github.kongweiguang.ja.agent.suspension.ChildOutcomeSummary;
import io.github.kongweiguang.ja.agent.suspension.ChildWaitRequest;
import io.github.kongweiguang.ja.agent.suspension.ChildWaitResult;
import io.github.kongweiguang.ja.agent.suspension.DueSuspension;
import io.github.kongweiguang.ja.agent.suspension.ItemState;
import io.github.kongweiguang.ja.agent.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.agent.suspension.SuspensionItem;
import io.github.kongweiguang.ja.agent.suspension.SuspensionService;
import io.github.kongweiguang.ja.agent.suspension.SuspensionState;
import io.github.kongweiguang.ja.agent.suspension.SuspensionSubmission;
import io.github.kongweiguang.ja.agent.tool.AgentTool;
import io.github.kongweiguang.ja.agent.tool.ReplayPolicy;
import io.github.kongweiguang.ja.agent.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.tool.ToolResult;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JsonArray;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.json.JsonString;
import io.github.kongweiguang.ja.ai.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.model.ModelApi;
import io.github.kongweiguang.ja.ai.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.StopReason;
import io.github.kongweiguang.ja.ai.model.TextContent;
import io.github.kongweiguang.ja.ai.model.ToolCall;
import io.github.kongweiguang.ja.ai.model.Usage;
import io.github.kongweiguang.ja.ai.model.UserMessage;
import io.github.kongweiguang.ja.ai.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.spi.ProviderRegistry;
import io.github.kongweiguang.ja.ai.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.stream.CancellationTokenSource;
import io.github.kongweiguang.ja.ai.stream.DefaultEventStream;
import io.github.kongweiguang.ja.ai.stream.EventStream;
import io.github.kongweiguang.ja.ai.stream.ModelEventSink;
import java.lang.reflect.Field;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Concurrency and fault-injection regression tests covering Phase 10 lifecycle hardening fixes:
 * foreign-lease abort fencing (P0-B), pre-admission cancellation convergence (P1-A),
 * permit-before-claim suspension wakeups (P1-B), scheduled {@code CHILD_WAIT} expiry with partial
 * outcomes and startup reconciliation (P1-C), multi-item {@code CHILD_WAIT} batch revision
 * progression (P1-D), LRU eviction pinning (P2-A), and admission cleanup on
 * {@code TERMINATE_RUN} (P2-B).
 *
 * @author kongweiguang
 */
class Phase10LifecycleHardeningTest {
    private static final Instant BASE_TIME = Instant.parse("2026-04-01T00:00:00Z");

    /** P0-B: peer runtime must never borrow or steal another live instance's fence on abort. */
    @Test
    void abortDoesNotBorrowOrStealLiveForeignInstanceFence() {
        Phase9TestFixtures.MutableClock clock = new Phase9TestFixtures.MutableClock(BASE_TIME);
        InMemoryAgentStore store = new InMemoryAgentStore(clock);
        ModelRef model = ModelRef.mock("test-model");
        RunProfile profile = RunProfile.defaults("default", model);
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider();

        try (AgentRuntime rtA = buildRuntime("rt-a", store, clock, provider, profile, false);
                AgentRuntime rtB = buildRuntime("rt-b", store, clock, provider, profile, false)) {
            SessionKey sessionKey = SessionKey.of("peer-live-abort");
            store.create(sessionKey, "Peer Abort", Map.of());
            RunKey runKey = seedRunningRun(store, sessionKey, "run-live-a", "rt-a", profile, BASE_TIME,
                    Duration.ofMinutes(5L), false);

            AgentSession sessionB = rtB.getSession(sessionKey);
            AgentRun<?> handleB = sessionB.findRun(runKey.runId()).orElseThrow();
            handleB.abort("Peer cancel attempt");

            StoredRun after = store.findRun(runKey).orElseThrow();
            assertEquals(RunState.RUNNING, after.state());
            assertNotNull(after.fence());
            assertEquals("rt-a", after.fence().ownerId());
            assertEquals(1L, after.fence().generation());
        }
    }

    /**
     * P0-B: when a foreign fence has expired while a non-SAFE tool intent is {@code RUNNING},
     * abort must claim a fresh local fence and park the run as {@code OUTCOME_UNKNOWN} instead of
     * discarding side-effect accounting as {@code CANCELLED}.
     */
    @Test
    void abortAfterExpiredForeignFenceWithRunningNonSafeIntentParksOutcomeUnknown() {
        Phase9TestFixtures.MutableClock clock = new Phase9TestFixtures.MutableClock(BASE_TIME);
        InMemoryAgentStore store = new InMemoryAgentStore(clock);
        ModelRef model = ModelRef.mock("test-model");
        RunProfile profile = RunProfile.defaults("default", model);
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider();

        try (AgentRuntime rtB = buildRuntime("rt-b", store, clock, provider, profile, false)) {
            SessionKey sessionKey = SessionKey.of("expired-foreign-intent");
            store.create(sessionKey, "Expired Intent", Map.of());
            RunKey runKey = seedRunningRun(store, sessionKey, "run-expired-a", "rt-a", profile,
                    BASE_TIME, Duration.ofSeconds(10L), true);

            clock.advance(Duration.ofSeconds(30L));

            AgentSession sessionB = rtB.getSession(sessionKey);
            AgentRun<?> handleB = sessionB.findRun(runKey.runId()).orElseThrow();
            JaException error = assertThrows(JaException.class, () -> handleB.abort("Abort stale run"));
            assertEquals(JaErrorCode.RUN_OUTCOME_UNKNOWN, error.errorCode());

            StoredRun after = store.findRun(runKey).orElseThrow();
            assertEquals(RunState.OUTCOME_UNKNOWN, after.state());
            assertNull(after.fence(), "OUTCOME_UNKNOWN must release the execution lease");
            assertTrue(after.revision() > 1L);
            ToolIntent parkedIntent = store.findIntents(runKey, "batch-" + runKey.runId()).getFirst();
            assertEquals(ToolIntentState.OUTCOME_UNKNOWN, parkedIntent.state());
        }
    }

    /**
     * Round 4 P1: durable abort must evaluate frozen {@code SAFE} {@code RUNNING} intents against
     * the active tool catalog and approval policy, parking both intent and run in
     * {@code OUTCOME_UNKNOWN} when the tool is missing or its fingerprint has drifted.
     */
    @Test
    void abortAfterExpiredForeignFenceWithMissingOrDriftedSafeIntentParksOutcomeUnknown() {
        Phase9TestFixtures.MutableClock clock = new Phase9TestFixtures.MutableClock(BASE_TIME);
        InMemoryAgentStore store = new InMemoryAgentStore(clock);
        ModelRef model = ModelRef.mock("test-model");
        RunProfile profile = RunProfile.defaults("default", model);
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider();
        AgentTool safeLookup = Phase9TestFixtures.tool(
                "safe_lookup",
                ToolFlags.builder().readOnly(true).replayPolicy(ReplayPolicy.SAFE).build(),
                (ctx, args) -> CompletableFuture.completedFuture(ToolResult.text("ok")));

        try (AgentRuntime rtB = AgentRuntime.builder()
                .instanceId("rt-b-safe-drift")
                .store(store)
                .clock(clock)
                .providerRegistry(new ProviderRegistry(List.of(provider)))
                .tool(safeLookup)
                .profile(profile)
                .defaultProfile(profile.id())
                .autoRecovery(false)
                .build()) {
            SessionKey driftedSession = SessionKey.of("expired-safe-drifted");
            store.create(driftedSession, "Drifted Safe Intent", Map.of());
            RunKey driftedRun = seedRunningRunWithIntent(
                    store, driftedSession, "run-safe-drifted", "rt-a", profile,
                    BASE_TIME, Duration.ofSeconds(10L), "safe_lookup", ReplayPolicy.SAFE,
                    "fp-stale-version");

            SessionKey missingSession = SessionKey.of("expired-safe-missing");
            store.create(missingSession, "Missing Safe Intent", Map.of());
            RunKey missingRun = seedRunningRunWithIntent(
                    store, missingSession, "run-safe-missing", "rt-a", profile,
                    BASE_TIME, Duration.ofSeconds(10L), "removed_safe_tool", ReplayPolicy.SAFE,
                    "fp-removed-tool");

            clock.advance(Duration.ofSeconds(30L));

            for (RunKey runKey : List.of(driftedRun, missingRun)) {
                AgentSession sessionB = rtB.getSession(runKey.sessionKey());
                AgentRun<?> handleB = sessionB.findRun(runKey.runId()).orElseThrow();
                JaException error = assertThrows(
                        JaException.class, () -> handleB.abort("Abort stale SAFE run"));
                assertEquals(JaErrorCode.RUN_OUTCOME_UNKNOWN, error.errorCode());

                StoredRun after = store.findRun(runKey).orElseThrow();
                assertEquals(RunState.OUTCOME_UNKNOWN, after.state());
                assertNull(after.fence(), "OUTCOME_UNKNOWN must release the execution lease");
                ToolIntent parkedIntent =
                        store.findIntents(runKey, "batch-" + runKey.runId()).getFirst();
                assertEquals(ToolIntentState.OUTCOME_UNKNOWN, parkedIntent.state());
            }
        }
    }

    /**
     * P1-A: cancelling a run blocked inside {@code admissionController.acquireRun} must commit
     * durable {@code CANCELLED}, complete {@code run.result()} promptly, and leave the session
     * immediately reusable.
     */
    @Test
    void preAdmissionCancellationCompletesFutureAndCommitsCancelled() throws Exception {
        CountDownLatch run1InStream = new CountDownLatch(1);
        CountDownLatch releaseRun1 = new CountDownLatch(1);
        AtomicInteger callSeq = new AtomicInteger();
        ModelProvider provider = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public ModelCapabilities capabilities(ModelRef modelRef) {
                return ModelCapabilities.openAiOfficialDefaults();
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                ModelEventSink safeSink = sink == null ? ModelEventSink.noop() : sink;
                int call = callSeq.incrementAndGet();
                if (call == 1) {
                    DefaultEventStream<AssistantMessageEvent, AssistantMessage> stream =
                            new DefaultEventStream<>();
                    Thread.ofVirtual().start(() -> {
                        run1InStream.countDown();
                        try {
                            releaseRun1.await(5L, TimeUnit.SECONDS);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        }
                        AssistantMessage msg = Phase9TestFixtures.assistantMessage(
                                List.of(TextContent.of("run1-done")), StopReason.STOP, Usage.ZERO,
                                request.model());
                        AssistantMessageEvent.Done done =
                                new AssistantMessageEvent.Done(StopReason.STOP, msg);
                        safeSink.accept(done);
                        stream.complete(done, msg);
                    });
                    return stream;
                }
                AssistantMessage msg = Phase9TestFixtures.assistantMessage(
                        List.of(TextContent.of("reused-ok")), StopReason.STOP, Usage.ZERO,
                        request.model());
                return Phase9TestFixtures.ScriptedProvider.emitAssistant(msg, List.of(), null, safeSink);
            }
        };

        ExecutionAdmissionPolicy admission = new ExecutionAdmissionPolicy(
                1, 1, 2, 4, Duration.ofSeconds(10L));
        try (AgentRuntime runtime = Phase9TestFixtures.runtime(provider)
                .admissionPolicy(admission)
                .autoRecovery(false)
                .build()) {
            AgentSession session1 = runtime.openSession(SessionKey.of("admit-s1"));
            AgentSession session2 = runtime.openSession(SessionKey.of("admit-s2"));

            AgentRun<String> run1 = session1.prompt("hold-permit");
            assertTrue(run1InStream.await(5L, TimeUnit.SECONDS));

            AtomicReference<Throwable> startFailure = new AtomicReference<>();
            CountDownLatch startExited = new CountDownLatch(1);
            Thread waiter = Thread.ofVirtual().start(() -> {
                try {
                    session2.prompt("blocked-on-admission");
                } catch (Throwable error) {
                    startFailure.set(error);
                } finally {
                    startExited.countDown();
                }
            });
            // Give the caller thread a brief moment to block in acquireBlockingRunPermit().
            Thread.sleep(60L);
            waiter.interrupt();

            assertTrue(startExited.await(3L, TimeUnit.SECONDS));
            JaException cancelled = assertInstanceOf(JaException.class, startFailure.get());
            assertEquals(JaErrorCode.CANCELLED, cancelled.errorCode());
            assertTrue(runtime.store().listRuns(session2.key()).isEmpty());
            assertTrue(session2.isIdle());

            releaseRun1.countDown();
            AgentResult<String> result1 = Phase9TestFixtures.await(run1);
            assertEquals(RunState.COMPLETED, result1.state());

            AgentRun<String> run3 = session2.prompt("after-cancel");
            AgentResult<String> result3 = Phase9TestFixtures.await(run3);
            assertEquals(RunState.COMPLETED, result3.state());
            assertEquals("reused-ok", result3.finalMessage().text());
        }
    }

    /**
     * P1-B: submitting an approval answer immediately inside the {@code PrepareToolBatch} commit
     * (while the parent segment still holds {@code SessionPermit}) with {@code autoRecovery=false}
     * must defer instead of stranding a claimed lease on {@code SessionBusyException}.
     */
    @Test
    void rapidSuspensionAnswerDuringParkingResumesCleanlyWithoutAutoRecovery() throws Exception {
        InMemoryAgentStore backing = new InMemoryAgentStore();
        AtomicReference<AgentRuntime> runtimeRef = new AtomicReference<>();
        AtomicBoolean answered = new AtomicBoolean();
        AtomicReference<Throwable> answerError = new AtomicReference<>();
        CountDownLatch answerAttempted = new CountDownLatch(1);

        AgentStore interceptingStore = new DelegatingAgentStore(backing) {
            @Override
            public CommitResult commit(RunCommit commit) {
                CommitResult result = super.commit(commit);
                if (commit instanceof RunCommit.PrepareToolBatch prepare
                        && prepare.suspension() != null
                        && answered.compareAndSet(false, true)) {
                    SuspensionBatch batch = prepare.suspension();
                    SuspensionItem item = batch.items().getFirst();
                    Thread.ofVirtual().start(() -> {
                        try {
                            AgentRuntime rt = runtimeRef.get();
                            AgentSession session = rt.getSession(prepare.runKey().sessionKey());
                            session.submitSuspension(
                                    prepare.runKey().runId(),
                                    batch.batchId(),
                                    new SuspensionSubmission(
                                            item.itemId(),
                                            batch.revision(),
                                            "op-rapid-approve",
                                            "reviewer:alice",
                                            new ApprovalAnswer(true, "approved immediately")));
                        } catch (Throwable error) {
                            answerError.set(error);
                        } finally {
                            answerAttempted.countDown();
                        }
                    });
                    try {
                        answerAttempted.await(5L, TimeUnit.SECONDS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                }
                return result;
            }
        };

        AgentTool approvalTool = Phase9TestFixtures.tool(
                "risky_op",
                ToolFlags.builder()
                        .readOnly(false)
                        .requiresApproval(true)
                        .replayPolicy(ReplayPolicy.SAFE)
                        .build(),
                (ctx, args) -> CompletableFuture.completedFuture(ToolResult.text("op-executed")));

        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider();
        provider.enqueueToolCall("call-1", "risky_op", JsonObject.empty());
        provider.enqueueText("approval-flow-done");

        try (AgentRuntime runtime = Phase9TestFixtures.runtime(provider)
                .store(interceptingStore)
                .tool(approvalTool)
                .autoRecovery(false)
                .build()) {
            runtimeRef.set(runtime);
            AgentSession session = runtime.openSession(SessionKey.of("rapid-answer-session"));
            AgentRun<String> run = session.prompt("run risky op");
            AgentResult<String> result = run.result().toCompletableFuture()
                    .get(5L, TimeUnit.SECONDS);
            assertNull(answerError.get(), () -> "Unexpected answer error: " + answerError.get());
            assertEquals(RunState.COMPLETED, result.state());
            assertEquals("approval-flow-done", result.finalMessage().text());
        }
    }

    /**
     * P1-C: with {@code autoRecovery=false}, an overdue {@code CHILD_WAIT} expires on the runtime
     * deadline scheduler and returns {@code timedOut = true} carrying real observed partial child
     * outcomes.
     */
    @Test
    void childWaitDeadlineExpiresWithoutAutoRecoveryAndPreservesPartialOutcomes() throws Exception {
        ModelRef model = ModelRef.mock("test-model");
        RunProfile parentProfile = RunProfile.builder("parent", model)
                .subRunPolicy(new SubRunPolicy(2, 4, false, Set.of()))
                .build();
        CountDownLatch slowChildGate = new CountDownLatch(1);
        AtomicReference<ChildWaitResult> realTimeoutResult = new AtomicReference<>();
        InMemoryAgentStore e2eStore = new InMemoryAgentStore();
        AgentStore e2eWrapper = new DelegatingAgentStore(e2eStore) {
            @Override
            public SuspensionSubmitResult submit(
                    RunKey runKey, String batchId, SuspensionSubmission submission, Instant now) {
                if (submission.answer() instanceof ChildWaitResult cwr) {
                    realTimeoutResult.set(cwr);
                }
                return super.submit(runKey, batchId, submission, now);
            }
        };
        AtomicReference<AgentRuntime> e2eRtRef = new AtomicReference<>();
        AtomicReference<RunKey> c1Ref = new AtomicReference<>();
        AtomicReference<RunKey> c2Ref = new AtomicReference<>();
        AtomicInteger e2eParentTurn = new AtomicInteger();

        ModelProvider e2eProvider = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public ModelCapabilities capabilities(ModelRef modelRef) {
                return ModelCapabilities.openAiOfficialDefaults();
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                ModelEventSink safeSink = sink == null ? ModelEventSink.noop() : sink;
                String prompt = request.messages().toString();
                if (prompt.contains("e2e-fast-child")) {
                    AssistantMessage done = Phase9TestFixtures.assistantMessage(
                            List.of(TextContent.of("child-1-result")), StopReason.STOP,
                            Usage.ZERO, request.model());
                    return Phase9TestFixtures.ScriptedProvider.emitAssistant(done, List.of(), null, safeSink);
                }
                if (prompt.contains("e2e-slow-child")) {
                    DefaultEventStream<AssistantMessageEvent, AssistantMessage> stream =
                            new DefaultEventStream<>();
                    Thread.ofVirtual().start(() -> {
                        try {
                            slowChildGate.await(10L, TimeUnit.SECONDS);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        }
                        if (cancellation.isCancelled()) {
                            stream.fail(JaException.cancelled("cancelled"));
                            return;
                        }
                        AssistantMessage done = Phase9TestFixtures.assistantMessage(
                                List.of(TextContent.of("child-2-late")), StopReason.STOP,
                                Usage.ZERO, request.model());
                        AssistantMessageEvent.Done doneEvent =
                                new AssistantMessageEvent.Done(StopReason.STOP, done);
                        safeSink.accept(doneEvent);
                        stream.complete(doneEvent, done);
                    });
                    return stream;
                }
                int turn = e2eParentTurn.incrementAndGet();
                if (turn == 1) {
                    return Phase9TestFixtures.ScriptedProvider.emitAssistant(
                            Phase9TestFixtures.assistantMessage(
                                    List.of(ToolCall.of("sp-1", "spawn_pair", JsonObject.empty())),
                                    StopReason.TOOL_USE, Usage.ZERO, request.model()),
                            List.of(), null, safeSink);
                }
                if (turn == 2) {
                    JsonObject waitArgs = JsonObject.builder()
                            .put("childRunIds", JsonArray.of(
                                    JsonString.of(c1Ref.get().runId()),
                                    JsonString.of(c2Ref.get().runId())))
                            .put("requireAll", true)
                            .put("timeoutSeconds", 1)
                            .build();
                    return Phase9TestFixtures.ScriptedProvider.emitAssistant(
                            Phase9TestFixtures.assistantMessage(
                                    List.of(ToolCall.of("w-1", WaitSubtasksTool.TOOL_NAME, waitArgs)),
                                    StopReason.TOOL_USE, Usage.ZERO, request.model()),
                            List.of(), null, safeSink);
                }
                return Phase9TestFixtures.ScriptedProvider.emitAssistant(
                        Phase9TestFixtures.assistantMessage(
                                List.of(TextContent.of("timeout-handled")), StopReason.STOP,
                                Usage.ZERO, request.model()),
                        List.of(), null, safeSink);
            }
        };

        AgentTool spawnPairTool = Phase9TestFixtures.tool(
                "spawn_pair",
                ToolFlags.builder().readOnly(true).replayPolicy(ReplayPolicy.SAFE).build(),
                (ctx, args) -> {
                    try {
                        AgentSession s = e2eRtRef.get().getSession(ctx.runKey().sessionKey());
                        ChildRunHandle<String> fast = s.spawnChild(
                                ctx.runKey().runId(),
                                ChildRunRequest.isolated("e2e-fast-child"));
                        ChildRunHandle<String> slow = s.spawnChild(
                                ctx.runKey().runId(),
                                ChildRunRequest.isolated("e2e-slow-child"));
                        fast.result().toCompletableFuture().get(5L, TimeUnit.SECONDS);
                        c1Ref.set(fast.childRunKey());
                        c2Ref.set(slow.childRunKey());
                        return CompletableFuture.completedFuture(ToolResult.text("spawned"));
                    } catch (Exception error) {
                        return CompletableFuture.failedFuture(error);
                    }
                });

        try (AgentRuntime runtime = AgentRuntime.builder()
                .providerRegistry(new ProviderRegistry(List.of(e2eProvider)))
                .store(e2eWrapper)
                .profile(parentProfile)
                .defaultProfile("parent")
                .tool(spawnPairTool)
                .enableSubtaskTool(true)
                .autoRecovery(false)
                .build()) {
            e2eRtRef.set(runtime);
            AgentSession session = runtime.openSession(SessionKey.of("cw-e2e-expiry"));
            AgentRun<String> run = session.prompt("start-wait-expiry");
            AgentResult<String> result = run.result().toCompletableFuture()
                    .get(8L, TimeUnit.SECONDS);
            assertEquals(RunState.COMPLETED, result.state());
            assertEquals("timeout-handled", result.finalMessage().text());

            ChildWaitResult timeoutAnswer = realTimeoutResult.get();
            assertNotNull(timeoutAnswer);
            assertTrue(timeoutAnswer.timedOut());
            assertEquals(2, timeoutAnswer.outcomes().size());
            ChildOutcomeSummary fastOutcome = timeoutAnswer.outcomes().stream()
                    .filter(o -> o.childKey().equals(c1Ref.get()))
                    .findFirst().orElseThrow();
            ChildOutcomeSummary slowOutcome = timeoutAnswer.outcomes().stream()
                    .filter(o -> o.childKey().equals(c2Ref.get()))
                    .findFirst().orElseThrow();
            assertEquals(RunState.COMPLETED, fastOutcome.state());
            assertEquals("child-1-result", fastOutcome.summaryText());
            assertFalse(slowOutcome.state().isTerminal());
        } finally {
            slowChildGate.countDown();
        }
    }

    /**
     * P1-D: 4 simultaneously satisfied {@code CHILD_WAIT} items inside a single suspension batch
     * must all resolve in one wake pass by advancing the batch revision after each submission.
     */
    @Test
    void fourSimultaneousChildWaitItemsResolveInSingleWakePass() {
        Phase9TestFixtures.MutableClock clock = new Phase9TestFixtures.MutableClock(BASE_TIME);
        InMemoryAgentStore store = new InMemoryAgentStore(clock);
        ModelRef model = ModelRef.mock("test-model");
        RunProfile profile = RunProfile.defaults("default", model);
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider();
        provider.enqueueText("resumed-after-4");

        SessionKey parentSessionKey = SessionKey.of("four-cw-parent");
        store.create(parentSessionKey, "Parent", Map.of());
        RunKey parentRunKey = seedRunningRun(store, parentSessionKey, "parent-4-cw", "rt-init",
                profile, BASE_TIME, Duration.ofMinutes(5L), false);
        StoredRun parentRun = store.findRun(parentRunKey).orElseThrow();
        RunCheckpoint parentCp = store.findCheckpoint(parentRunKey).orElseThrow();
        ExecutionFence fence = parentRun.fence();

        List<SuspensionItem> items = new ArrayList<>();
        String batchId = "batch-4-cw";
        Instant deadline = BASE_TIME.plus(Duration.ofSeconds(60L));
        for (int i = 0; i < 4; i++) {
            SessionKey childKey = SessionKey.of("four-cw-child-" + i);
            store.create(childKey, "Child " + i, Map.of());
            RunKey childRunKey = seedCompletedChildRun(
                    store, parentRunKey, childKey, "child-" + i, profile, BASE_TIME);
            items.add(new SuspensionItem(
                    "cw-item-" + i,
                    i,
                    null,
                    new ChildWaitRequest(List.of(childRunKey), true, deadline),
                    deadline,
                    ItemState.PENDING,
                    null,
                    null,
                    null,
                    null));
        }

        SuspensionBatch batch = new SuspensionBatch(
                batchId, parentRunKey, 0L, SuspensionState.OPEN, items, BASE_TIME, null);
        RunCheckpoint parkedCp = new RunCheckpoint(
                parentRunKey,
                Math.addExact(parentRun.revision(), 1L),
                ExecutionPhase.EXECUTE_TOOLS,
                0,
                parentCp.expectedTipEntryId(),
                null,
                batchId,
                parentCp.profile(),
                parentCp.turn(),
                parentCp.accounting(),
                parentCp.output(),
                parentCp.queues());
        store.commit(new RunCommit.PrepareToolBatch(
                parentRunKey,
                parentRun.revision(),
                parentCp.expectedTipEntryId(),
                fence,
                EntryBatch.of(List.of()),
                List.of(),
                batch,
                RunState.SUSPENDED,
                ExecutionPhase.EXECUTE_TOOLS,
                parkedCp,
                List.of()));

        // Restarting a runtime with autoRecovery=false triggers reconcileOpenChildWaits() -> tryWakeChildWait.
        try (AgentRuntime restarted = buildRuntime("rt-restarted", store, clock, provider, profile, false)) {
            SuspensionBatch updated = store.findBatch(parentRunKey, batchId).orElseThrow();
            assertTrue(updated.state() == SuspensionState.READY
                    || updated.state() == SuspensionState.CONSUMED);
            assertTrue(updated.revision() >= 4L);
            for (SuspensionItem item : updated.items()) {
                assertEquals(ItemState.ANSWERED, item.state());
                ChildWaitResult answer = assertInstanceOf(ChildWaitResult.class, item.answer());
                assertFalse(answer.timedOut());
                assertEquals(1, answer.outcomes().size());
                assertEquals(RunState.COMPLETED, answer.outcomes().getFirst().state());
            }
        }
    }

    /**
     * P2-A: {@code isIdle()} must return {@code false} while a session holds a {@code SUSPENDED}
     * or {@code OUTCOME_UNKNOWN} run, keeping it pinned across LRU session eviction.
     */
    @Test
    void isIdleIsFalseWhileSuspendedOrOutcomeUnknownAndEvictionPinsSession() throws Exception {
        AgentTool approvalTool = Phase9TestFixtures.tool(
                "gate_tool",
                ToolFlags.builder()
                        .readOnly(false)
                        .requiresApproval(true)
                        .replayPolicy(ReplayPolicy.SAFE)
                        .build(),
                (ctx, args) -> CompletableFuture.completedFuture(ToolResult.text("ok")));

        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider();
        provider.enqueueToolCall("c1", "gate_tool", JsonObject.empty());

        try (AgentRuntime runtime = Phase9TestFixtures.runtime(provider)
                .tool(approvalTool)
                .maxCachedSessions(1)
                .autoRecovery(false)
                .build()) {
            SessionKey suspendedKey = SessionKey.of("pin-suspended");
            AgentSession suspendedSession = runtime.openSession(suspendedKey);
            AgentRun<String> run = suspendedSession.prompt("wait for approval");
            Phase9TestFixtures.awaitUntil(
                    "run enters SUSPENDED", () -> run.state() == RunState.SUSPENDED);
            assertFalse(suspendedSession.isIdle());

            // Opening a second session exceeds maxCachedSessions=1; suspended session must stay pinned.
            runtime.openSession(SessionKey.of("evictor-1"));
            assertTrue(runtime.cachedSessions().stream()
                    .anyMatch(s -> s.key().equals(suspendedKey)));

            run.abort("cleanup");
            Phase9TestFixtures.awaitUntil("run cancelled", () -> run.state() == RunState.CANCELLED);
            assertTrue(suspendedSession.isIdle());
        }

        // Now verify OUTCOME_UNKNOWN pinning via ambiguous non-SAFE tool interruption.
        Phase9TestFixtures.MutableClock clock = new Phase9TestFixtures.MutableClock(BASE_TIME);
        InMemoryAgentStore store = new InMemoryAgentStore(clock);
        ModelRef model = ModelRef.mock("test-model");
        RunProfile profile = RunProfile.defaults("default", model);
        Phase9TestFixtures.ScriptedProvider unknownProvider = new Phase9TestFixtures.ScriptedProvider();
        try (AgentRuntime runtime = Phase9TestFixtures.runtime(unknownProvider)
                .store(store)
                .clock(clock)
                .profile(profile)
                .maxCachedSessions(1)
                .autoRecovery(false)
                .build()) {
            SessionKey unknownKey = SessionKey.of("pin-unknown");
            store.create(unknownKey, "Unknown", Map.of());
            RunKey unknownRunKey = seedRunningRun(store, unknownKey, "run-unknown-pin", "rt-old",
                    profile, BASE_TIME, Duration.ofSeconds(5L), true);
            clock.advance(Duration.ofSeconds(30L));

            AgentSession unknownSession = runtime.getSession(unknownKey);
            // Drive the handle into OUTCOME_UNKNOWN via abort refusal on expired foreign fence.
            AgentRun<?> handle = unknownSession.findRun(unknownRunKey.runId()).orElseThrow();
            assertThrows(JaException.class, () -> handle.abort("trigger unknown"));
            assertEquals(RunState.OUTCOME_UNKNOWN,
                    store.findRun(unknownRunKey).orElseThrow().state());

            // Verify session with a live-parked OUTCOME_UNKNOWN run is pinned and released on TERMINATE_RUN.
            StoredRun unknownStored = store.findRun(unknownRunKey).orElseThrow();
            RunCheckpoint cp = store.findCheckpoint(unknownRunKey).orElseThrow();
            OutcomeResolutionRequest terminate = new OutcomeResolutionRequest(
                    unknownRunKey,
                    cp.batchId(),
                    0,
                    unknownStored.revision(),
                    OutcomeDisposition.TERMINATE_RUN,
                    "ops:bob",
                    "side effect terminated",
                    "op-term-1",
                    null);
            // Verify ref-counted per-run tool slot stays pinned while held (even across TERMINATE_RUN)
            // and is eagerly removed once the last holder/waiter closes.
            try (ExecutionAdmissionController.AdmissionPermit toolPermit =
                    runtime.admissionController().acquireTool(unknownRunKey, CancellationToken.none())) {
                assertTrue(runToolsMap(runtime.admissionController()).containsKey(unknownRunKey));
                unknownSession.resolveUnknownOutcome(terminate);
                assertTrue(
                        runToolsMap(runtime.admissionController()).containsKey(unknownRunKey),
                        "TERMINATE_RUN must not evict an in-use ref-counted tool slot");
            }
            assertFalse(
                    runToolsMap(runtime.admissionController()).containsKey(unknownRunKey),
                    "closing the last tool permit must release per-run admission tool state");
            assertEquals(RunState.FAILED, store.findRun(unknownRunKey).orElseThrow().state());
            assertTrue(unknownSession.isIdle());
        }
    }

    /**
     * P1-3: startup reconciliation with {@code autoRecovery=false} must converge an overdue
     * {@code CHILD_WAIT} whose child already completed through the expiry path instead of failing
     * on {@code SUSPENSION_EXPIRED} and leaving the parent run {@code SUSPENDED}.
     */
    @Test
    void startupReconciliationExpiresOverdueCompletedChildWaitWithoutAutoRecovery() throws Exception {
        Phase9TestFixtures.MutableClock clock = new Phase9TestFixtures.MutableClock(BASE_TIME);
        InMemoryAgentStore store = new InMemoryAgentStore(clock);
        ModelRef model = ModelRef.mock("test-model");
        RunProfile profile = RunProfile.defaults("default", model);
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider();
        provider.enqueueText("reconciled-after-overdue");

        SessionKey parentSessionKey = SessionKey.of("overdue-cw-parent");
        store.create(parentSessionKey, "Parent", Map.of());
        RunKey parentRunKey = seedRunningRun(store, parentSessionKey, "parent-overdue-cw", "rt-init",
                profile, BASE_TIME, Duration.ofMinutes(5L), false);
        StoredRun parentRun = store.findRun(parentRunKey).orElseThrow();
        RunCheckpoint parentCp = store.findCheckpoint(parentRunKey).orElseThrow();

        SessionKey childSessionKey = SessionKey.of("overdue-cw-child");
        store.create(childSessionKey, "Child", Map.of());
        RunKey childRunKey = seedCompletedChildRun(
                store, parentRunKey, childSessionKey, "overdue-child", profile, BASE_TIME);

        String batchId = "batch-overdue-cw";
        Instant deadline = BASE_TIME.plus(Duration.ofSeconds(10L));
        SuspensionItem item = new SuspensionItem(
                "cw-overdue-item",
                0,
                null,
                new ChildWaitRequest(List.of(childRunKey), true, deadline),
                deadline,
                ItemState.PENDING,
                null,
                null,
                null,
                null);
        SuspensionBatch batch = new SuspensionBatch(
                batchId, parentRunKey, 0L, SuspensionState.OPEN, List.of(item), BASE_TIME, null);
        RunCheckpoint parkedCp = new RunCheckpoint(
                parentRunKey,
                Math.addExact(parentRun.revision(), 1L),
                ExecutionPhase.EXECUTE_TOOLS,
                0,
                parentCp.expectedTipEntryId(),
                null,
                batchId,
                parentCp.profile(),
                parentCp.turn(),
                parentCp.accounting(),
                parentCp.output(),
                parentCp.queues());
        store.commit(new RunCommit.PrepareToolBatch(
                parentRunKey,
                parentRun.revision(),
                parentCp.expectedTipEntryId(),
                parentRun.fence(),
                EntryBatch.of(List.of()),
                List.of(),
                batch,
                RunState.SUSPENDED,
                ExecutionPhase.EXECUTE_TOOLS,
                parkedCp,
                List.of()));

        // Advance past the CHILD_WAIT deadline even though the child is already COMPLETED.
        clock.advance(Duration.ofSeconds(30L));

        try (AgentRuntime restarted = buildRuntime("rt-overdue-reconcile", store, clock, provider, profile, false)) {
            SuspensionBatch updated = store.findBatch(parentRunKey, batchId).orElseThrow();
            assertTrue(updated.state() == SuspensionState.READY
                    || updated.state() == SuspensionState.CONSUMED);
            SuspensionItem resolved = updated.items().getFirst();
            assertEquals(ItemState.EXPIRED, resolved.state());
            ChildWaitResult answer = assertInstanceOf(ChildWaitResult.class, resolved.answer());
            assertTrue(answer.timedOut());
            assertEquals(1, answer.outcomes().size());
            assertEquals(RunState.COMPLETED, answer.outcomes().getFirst().state());
            assertEquals("done-overdue-child", answer.outcomes().getFirst().summaryText());

            Phase9TestFixtures.awaitUntil(
                    "overdue parent run resumes out of SUSPENDED",
                    () -> store.findRun(parentRunKey)
                            .map(run -> run.state() != RunState.SUSPENDED)
                            .orElse(false));
            StoredRun after = store.findRun(parentRunKey).orElseThrow();
            assertTrue(after.state() != RunState.SUSPENDED);
        }
    }

    /**
     * Round 4 P1: when startup reconciliation with {@code autoRecovery(false)} hits a transient
     * store failure while expiring an overdue already-completed {@code CHILD_WAIT}, it must arm a
     * bounded backoff retry instead of stranding the run in {@code SUSPENDED}.
     */
    @Test
    void startupReconciliationRetriesOverdueCompletedChildWaitAfterTransientExpiryFailure()
            throws Exception {
        Phase9TestFixtures.MutableClock clock = new Phase9TestFixtures.MutableClock(BASE_TIME);
        InMemoryAgentStore backing = new InMemoryAgentStore(clock);
        AtomicInteger expirySubmitAttempts = new AtomicInteger();
        AgentStore flakyStore = new DelegatingAgentStore(backing) {
            @Override
            public SuspensionSubmitResult submit(
                    RunKey runKey, String batchId, SuspensionSubmission submission, Instant now) {
                if (SuspensionService.SYSTEM_EXPIRY_ACTOR.equals(submission.actor())
                        && expirySubmitAttempts.incrementAndGet() == 1) {
                    throw new IllegalStateException("transient startup expiry outage");
                }
                return super.submit(runKey, batchId, submission, now);
            }
        };
        ModelRef model = ModelRef.mock("test-model");
        RunProfile profile = RunProfile.defaults("default", model);
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider();
        provider.enqueueText("reconciled-after-startup-retry");

        SessionKey parentSessionKey = SessionKey.of("overdue-cw-retry-parent");
        backing.create(parentSessionKey, "Parent", Map.of());
        RunKey parentRunKey = seedRunningRun(backing, parentSessionKey, "parent-overdue-retry",
                "rt-init", profile, BASE_TIME, Duration.ofMinutes(5L), false);
        StoredRun parentRun = backing.findRun(parentRunKey).orElseThrow();
        RunCheckpoint parentCp = backing.findCheckpoint(parentRunKey).orElseThrow();

        SessionKey childSessionKey = SessionKey.of("overdue-cw-retry-child");
        backing.create(childSessionKey, "Child", Map.of());
        RunKey childRunKey = seedCompletedChildRun(
                backing, parentRunKey, childSessionKey, "overdue-retry-child", profile, BASE_TIME);

        String batchId = "batch-overdue-retry";
        Instant deadline = BASE_TIME.plus(Duration.ofSeconds(10L));
        SuspensionItem item = new SuspensionItem(
                "cw-overdue-retry-item",
                0,
                null,
                new ChildWaitRequest(List.of(childRunKey), true, deadline),
                deadline,
                ItemState.PENDING,
                null,
                null,
                null,
                null);
        SuspensionBatch batch = new SuspensionBatch(
                batchId, parentRunKey, 0L, SuspensionState.OPEN, List.of(item), BASE_TIME, null);
        RunCheckpoint parkedCp = new RunCheckpoint(
                parentRunKey,
                Math.addExact(parentRun.revision(), 1L),
                ExecutionPhase.EXECUTE_TOOLS,
                0,
                parentCp.expectedTipEntryId(),
                null,
                batchId,
                parentCp.profile(),
                parentCp.turn(),
                parentCp.accounting(),
                parentCp.output(),
                parentCp.queues());
        backing.commit(new RunCommit.PrepareToolBatch(
                parentRunKey,
                parentRun.revision(),
                parentCp.expectedTipEntryId(),
                parentRun.fence(),
                EntryBatch.of(List.of()),
                List.of(),
                batch,
                RunState.SUSPENDED,
                ExecutionPhase.EXECUTE_TOOLS,
                parkedCp,
                List.of()));

        clock.advance(Duration.ofSeconds(30L));

        try (AgentRuntime restarted = buildRuntime(
                "rt-overdue-retry", flakyStore, clock, provider, profile, false)) {
            Phase9TestFixtures.awaitUntil(
                    "overdue startup child wait retries past transient expiry failure",
                    () -> expirySubmitAttempts.get() >= 2
                            && backing.findRun(parentRunKey)
                                    .map(run -> run.state() != RunState.SUSPENDED)
                                    .orElse(false));

            SuspensionBatch updated = backing.findBatch(parentRunKey, batchId).orElseThrow();
            assertTrue(updated.state() != SuspensionState.OPEN,
                    "retried expiry must close the OPEN suspension batch");
            SuspensionItem resolved = updated.items().getFirst();
            assertEquals(ItemState.EXPIRED, resolved.state());
            ChildWaitResult answer = assertInstanceOf(ChildWaitResult.class, resolved.answer());
            assertTrue(answer.timedOut());
            assertEquals(1, answer.outcomes().size());
            assertEquals(RunState.COMPLETED, answer.outcomes().getFirst().state());
            assertEquals("done-overdue-retry-child", answer.outcomes().getFirst().summaryText());
            assertTrue(backing.findRun(parentRunKey).orElseThrow().state() != RunState.SUSPENDED);
        }
    }

    /**
     * Round 5 P1: in a multi-item CHILD_WAIT batch where Item A is overdue and transiently fails
     * during startup reconciliation while Item B has a future deadline, Item B must still keep its
     * deadline timer armed and expire cleanly after Item A retries when {@code autoRecovery(false)}.
     */
    @Test
    void startupRetryOnOverdueChildWaitKeepsFutureSiblingDeadlineArmed() throws Exception {
        Phase9TestFixtures.MutableClock clock = new Phase9TestFixtures.MutableClock(BASE_TIME);
        InMemoryAgentStore backing = new InMemoryAgentStore(clock);
        AtomicInteger itemAExpiryAttempts = new AtomicInteger();
        AgentStore flakyStore = new DelegatingAgentStore(backing) {
            @Override
            public SuspensionSubmitResult submit(
                    RunKey runKey, String batchId, SuspensionSubmission submission, Instant now) {
                if (SuspensionService.SYSTEM_EXPIRY_ACTOR.equals(submission.actor())
                        && "cw-sibling-a".equals(submission.itemId())
                        && itemAExpiryAttempts.incrementAndGet() == 1) {
                    throw new IllegalStateException("transient startup expiry outage on item A");
                }
                return super.submit(runKey, batchId, submission, now);
            }
        };
        ModelRef model = ModelRef.mock("test-model");
        RunProfile profile = RunProfile.defaults("default", model);
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider();
        provider.enqueueText("both-siblings-converged");

        SessionKey parentSessionKey = SessionKey.of("sibling-cw-parent");
        backing.create(parentSessionKey, "Parent", Map.of());
        RunKey parentRunKey = seedRunningRun(backing, parentSessionKey, "parent-sibling-cw",
                "rt-init", profile, BASE_TIME, Duration.ofMinutes(5L), false);
        StoredRun parentRun = backing.findRun(parentRunKey).orElseThrow();
        RunCheckpoint parentCp = backing.findCheckpoint(parentRunKey).orElseThrow();

        SessionKey childASession = SessionKey.of("sibling-cw-child-a");
        backing.create(childASession, "Child A", Map.of());
        RunKey childARun = seedCompletedChildRun(
                backing, parentRunKey, childASession, "sibling-child-a", profile, BASE_TIME);
        SessionKey childBSession = SessionKey.of("sibling-cw-child-b");
        backing.create(childBSession, "Child B", Map.of());
        RunKey childBRun = seedRunningChildRunForWait(
                backing, parentRunKey, childBSession, "sibling-child-b", profile, BASE_TIME);

        String batchId = "batch-sibling-cw";
        Instant nowAtStartup = BASE_TIME.plus(Duration.ofSeconds(30L));
        Instant overdueDeadline = BASE_TIME.plus(Duration.ofSeconds(10L));
        Instant futureDeadline = nowAtStartup.plusMillis(900L);
        SuspensionItem itemA = new SuspensionItem(
                "cw-sibling-a",
                0,
                null,
                new ChildWaitRequest(List.of(childARun), true, overdueDeadline),
                overdueDeadline,
                ItemState.PENDING,
                null,
                null,
                null,
                null);
        SuspensionItem itemB = new SuspensionItem(
                "cw-sibling-b",
                1,
                null,
                new ChildWaitRequest(List.of(childBRun), true, futureDeadline),
                futureDeadline,
                ItemState.PENDING,
                null,
                null,
                null,
                null);
        SuspensionBatch batch = new SuspensionBatch(
                batchId, parentRunKey, 0L, SuspensionState.OPEN, List.of(itemA, itemB), BASE_TIME, null);
        RunCheckpoint parkedCp = new RunCheckpoint(
                parentRunKey,
                Math.addExact(parentRun.revision(), 1L),
                ExecutionPhase.EXECUTE_TOOLS,
                0,
                parentCp.expectedTipEntryId(),
                null,
                batchId,
                parentCp.profile(),
                parentCp.turn(),
                parentCp.accounting(),
                parentCp.output(),
                parentCp.queues());
        backing.commit(new RunCommit.PrepareToolBatch(
                parentRunKey,
                parentRun.revision(),
                parentCp.expectedTipEntryId(),
                parentRun.fence(),
                EntryBatch.of(List.of()),
                List.of(),
                batch,
                RunState.SUSPENDED,
                ExecutionPhase.EXECUTE_TOOLS,
                parkedCp,
                List.of()));

        clock.advance(Duration.ofSeconds(30L));

        try (AgentRuntime restarted = buildRuntime(
                "rt-sibling-cw", flakyStore, clock, provider, profile, false)) {
            Phase9TestFixtures.awaitUntil(
                    "item A retries and expires while batch stays open for sibling B",
                    () -> itemAExpiryAttempts.get() >= 2
                            && backing.findBatch(parentRunKey, batchId)
                                    .map(b -> b.items().get(0).state() == ItemState.EXPIRED)
                                    .orElse(false));
            // Advance virtual clock past B's deadline right as its wall-clock timer fires.
            clock.advance(Duration.ofSeconds(2L));
            Phase9TestFixtures.awaitUntil(
                    "sibling item B deadline fires and closes the multi-item batch",
                    () -> backing.findBatch(parentRunKey, batchId)
                            .map(b -> b.state() != SuspensionState.OPEN
                                    && b.items().get(1).state() == ItemState.EXPIRED)
                            .orElse(false));
            SuspensionBatch finalBatch = backing.findBatch(parentRunKey, batchId).orElseThrow();
            assertEquals(ItemState.EXPIRED, finalBatch.items().get(0).state());
            assertEquals(ItemState.EXPIRED, finalBatch.items().get(1).state());
        }
    }

    /**
     * Round 6 P1: a persisted {@code CHILD_WAIT} item with {@code expiresAt == null} and only
     * {@link ChildWaitRequest#waitUntil()} populated must expire cleanly without entering a
     * zero-delay re-evaluation loop when {@code autoRecovery(false)}.
     */
    @Test
    void childWaitWithNullExpiresAtAndOnlyWaitUntilExpiresCleanlyWithoutLoop() throws Exception {
        Phase9TestFixtures.MutableClock clock = new Phase9TestFixtures.MutableClock(BASE_TIME);
        InMemoryAgentStore backing = new InMemoryAgentStore(clock);
        AtomicInteger submitCalls = new AtomicInteger();
        AgentStore countingStore = new DelegatingAgentStore(backing) {
            @Override
            public SuspensionSubmitResult submit(
                    RunKey runKey, String batchId, SuspensionSubmission submission, Instant now) {
                submitCalls.incrementAndGet();
                return super.submit(runKey, batchId, submission, now);
            }
        };
        ModelRef model = ModelRef.mock("test-model");
        RunProfile profile = RunProfile.defaults("default", model);
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider();
        provider.enqueueText("wait-until-expired-cleanly");

        SessionKey parentSessionKey = SessionKey.of("wait-until-only-parent");
        backing.create(parentSessionKey, "Parent", Map.of());
        RunKey parentRunKey = seedRunningRun(backing, parentSessionKey, "parent-wait-until-only",
                "rt-init", profile, BASE_TIME, Duration.ofMinutes(5L), false);
        StoredRun parentRun = backing.findRun(parentRunKey).orElseThrow();
        RunCheckpoint parentCp = backing.findCheckpoint(parentRunKey).orElseThrow();

        SessionKey childSessionKey = SessionKey.of("wait-until-only-child");
        backing.create(childSessionKey, "Child", Map.of());
        RunKey childRunKey = seedRunningChildRunForWait(
                backing, parentRunKey, childSessionKey, "wait-until-child", profile, BASE_TIME);

        String batchId = "batch-wait-until-only";
        Instant waitUntil = BASE_TIME.plusMillis(400L);
        SuspensionItem item = new SuspensionItem(
                "cw-wait-until-only",
                0,
                null,
                new ChildWaitRequest(List.of(childRunKey), true, waitUntil),
                null,
                ItemState.PENDING,
                null,
                null,
                null,
                null);
        assertEquals(waitUntil, item.effectiveExpiresAt());
        SuspensionBatch batch = new SuspensionBatch(
                batchId, parentRunKey, 0L, SuspensionState.OPEN, List.of(item), BASE_TIME, null);
        RunCheckpoint parkedCp = new RunCheckpoint(
                parentRunKey,
                Math.addExact(parentRun.revision(), 1L),
                ExecutionPhase.EXECUTE_TOOLS,
                0,
                parentCp.expectedTipEntryId(),
                null,
                batchId,
                parentCp.profile(),
                parentCp.turn(),
                parentCp.accounting(),
                parentCp.output(),
                parentCp.queues());
        backing.commit(new RunCommit.PrepareToolBatch(
                parentRunKey,
                parentRun.revision(),
                parentCp.expectedTipEntryId(),
                parentRun.fence(),
                EntryBatch.of(List.of()),
                List.of(),
                batch,
                RunState.SUSPENDED,
                ExecutionPhase.EXECUTE_TOOLS,
                parkedCp,
                List.of()));

        try (AgentRuntime restarted = buildRuntime(
                "rt-wait-until-only", countingStore, clock, provider, profile, false)) {
            clock.advance(Duration.ofSeconds(1L));
            Phase9TestFixtures.awaitUntil(
                    "waitUntil-only CHILD_WAIT expires cleanly",
                    () -> backing.findBatch(parentRunKey, batchId)
                            .map(b -> b.state() != SuspensionState.OPEN
                                    && b.items().getFirst().state() == ItemState.EXPIRED)
                            .orElse(false));
            SuspensionItem resolved = backing.findBatch(parentRunKey, batchId).orElseThrow()
                    .items().getFirst();
            ChildWaitResult answer = assertInstanceOf(ChildWaitResult.class, resolved.answer());
            assertTrue(answer.timedOut());
            assertTrue(submitCalls.get() <= 2,
                    "Expected bounded expiry submission without tight loop, got " + submitCalls.get());
        }
    }

    /** Seeds a non-terminal {@code RUNNING} child run for {@code CHILD_WAIT} deadline tests. */
    private static RunKey seedRunningChildRunForWait(
            InMemoryAgentStore store,
            RunKey parentRunKey,
            SessionKey childSessionKey,
            String childRunId,
            RunProfile profile,
            Instant now) {
        RunKey childRunKey = RunKey.of(childSessionKey, childRunId);
        String userEntryId = "u-" + childRunId;
        SessionEntry userEntry = new SessionEntry(
                userEntryId,
                childSessionKey.sessionId(),
                null,
                1L,
                EntryType.MESSAGE,
                MessageCodec.toJson(UserMessage.text("task-" + childRunId)),
                now);
        RunProfileSnapshot snapshot = RunProfileSnapshot.fromProfile(
                profile, "1.0", AgentRuntime.profileFingerprint(profile), childSessionKey);
        ExecutionFence fence = new ExecutionFence("child-owner", 1L, now.plus(Duration.ofMinutes(5L)));
        StoredRun initial = new StoredRun(
                childRunKey,
                RunState.RUNNING,
                ExecutionPhase.CALL_MODEL,
                0L,
                fence,
                userEntryId,
                null,
                snapshot,
                RunAccounting.ZERO,
                null,
                null,
                parentRunKey.sessionId(),
                parentRunKey.runId(),
                1,
                null,
                null,
                null,
                now,
                now,
                null);
        RunCheckpoint cp = new RunCheckpoint(
                childRunKey,
                0L,
                ExecutionPhase.CALL_MODEL,
                0,
                userEntryId,
                null,
                null,
                snapshot,
                TurnSnapshot.initial(0),
                RunAccounting.ZERO,
                OutputProgress.none(),
                PendingQueues.empty());
        store.start(new StartRunCommand(
                childSessionKey,
                0L,
                null,
                EntryBatch.single(userEntry),
                initial,
                cp,
                "op-child-" + childRunId,
                "fp-child-" + childRunId,
                fence,
                List.of()));
        return childRunKey;
    }

    /**
     * P1-3: a transient store error during the scheduled {@code CHILD_WAIT} deadline expiry
     * callback must re-arm a bounded retry and converge cleanly without stranding the run.
     */
    @Test
    void transientErrorInChildWaitDeadlineCallbackRetriesAndConverges() throws Exception {
        ModelRef model = ModelRef.mock("test-model");
        RunProfile parentProfile = RunProfile.builder("parent", model)
                .subRunPolicy(new SubRunPolicy(2, 4, false, Set.of()))
                .build();
        CountDownLatch slowChildGate = new CountDownLatch(1);
        AtomicInteger expirySubmitAttempts = new AtomicInteger();
        AtomicReference<ChildWaitResult> observedResult = new AtomicReference<>();
        InMemoryAgentStore backing = new InMemoryAgentStore();
        AgentStore flakyStore = new DelegatingAgentStore(backing) {
            @Override
            public SuspensionSubmitResult submit(
                    RunKey runKey, String batchId, SuspensionSubmission submission, Instant now) {
                if (SuspensionService.SYSTEM_EXPIRY_ACTOR.equals(submission.actor())
                        && expirySubmitAttempts.incrementAndGet() == 1) {
                    throw new IllegalStateException("transient store outage during expiry");
                }
                if (submission.answer() instanceof ChildWaitResult cwr) {
                    observedResult.set(cwr);
                }
                return super.submit(runKey, batchId, submission, now);
            }
        };
        AtomicReference<AgentRuntime> rtRef = new AtomicReference<>();
        AtomicReference<RunKey> slowChildRef = new AtomicReference<>();
        AtomicInteger parentTurn = new AtomicInteger();

        ModelProvider provider = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public ModelCapabilities capabilities(ModelRef modelRef) {
                return ModelCapabilities.openAiOfficialDefaults();
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                ModelEventSink safeSink = sink == null ? ModelEventSink.noop() : sink;
                if (request.messages().toString().contains("flaky-slow-child")) {
                    DefaultEventStream<AssistantMessageEvent, AssistantMessage> stream =
                            new DefaultEventStream<>();
                    Thread.ofVirtual().start(() -> {
                        try {
                            slowChildGate.await(10L, TimeUnit.SECONDS);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        }
                        if (cancellation.isCancelled()) {
                            stream.fail(JaException.cancelled("cancelled"));
                            return;
                        }
                        AssistantMessage done = Phase9TestFixtures.assistantMessage(
                                List.of(TextContent.of("late-done")), StopReason.STOP,
                                Usage.ZERO, request.model());
                        AssistantMessageEvent.Done doneEvent =
                                new AssistantMessageEvent.Done(StopReason.STOP, done);
                        safeSink.accept(doneEvent);
                        stream.complete(doneEvent, done);
                    });
                    return stream;
                }
                int turn = parentTurn.incrementAndGet();
                if (turn == 1) {
                    return Phase9TestFixtures.ScriptedProvider.emitAssistant(
                            Phase9TestFixtures.assistantMessage(
                                    List.of(ToolCall.of("sp-flaky", "spawn_slow", JsonObject.empty())),
                                    StopReason.TOOL_USE, Usage.ZERO, request.model()),
                            List.of(), null, safeSink);
                }
                if (turn == 2) {
                    JsonObject waitArgs = JsonObject.builder()
                            .put("childRunIds", JsonArray.of(JsonString.of(slowChildRef.get().runId())))
                            .put("requireAll", true)
                            .put("timeoutSeconds", 1)
                            .build();
                    return Phase9TestFixtures.ScriptedProvider.emitAssistant(
                            Phase9TestFixtures.assistantMessage(
                                    List.of(ToolCall.of("w-flaky", WaitSubtasksTool.TOOL_NAME, waitArgs)),
                                    StopReason.TOOL_USE, Usage.ZERO, request.model()),
                            List.of(), null, safeSink);
                }
                return Phase9TestFixtures.ScriptedProvider.emitAssistant(
                        Phase9TestFixtures.assistantMessage(
                                List.of(TextContent.of("recovered-after-transient-error")),
                                StopReason.STOP, Usage.ZERO, request.model()),
                        List.of(), null, safeSink);
            }
        };

        AgentTool spawnSlow = Phase9TestFixtures.tool(
                "spawn_slow",
                ToolFlags.builder().readOnly(true).replayPolicy(ReplayPolicy.SAFE).build(),
                (ctx, args) -> {
                    AgentSession s = rtRef.get().getSession(ctx.runKey().sessionKey());
                    ChildRunHandle<String> slow = s.spawnChild(
                            ctx.runKey().runId(),
                            ChildRunRequest.isolated("flaky-slow-child"));
                    slowChildRef.set(slow.childRunKey());
                    return CompletableFuture.completedFuture(ToolResult.text("spawned"));
                });

        try (AgentRuntime runtime = AgentRuntime.builder()
                .providerRegistry(new ProviderRegistry(List.of(provider)))
                .store(flakyStore)
                .profile(parentProfile)
                .defaultProfile("parent")
                .tool(spawnSlow)
                .enableSubtaskTool(true)
                .autoRecovery(false)
                .build()) {
            rtRef.set(runtime);
            AgentSession session = runtime.openSession(SessionKey.of("cw-transient-expiry"));
            AgentRun<String> run = session.prompt("wait-flaky");
            AgentResult<String> result = run.result().toCompletableFuture()
                    .get(8L, TimeUnit.SECONDS);
            assertEquals(RunState.COMPLETED, result.state());
            assertEquals("recovered-after-transient-error", result.finalMessage().text());
            assertTrue(expirySubmitAttempts.get() >= 2, "expected deadline expiry retry after transient failure");
            ChildWaitResult timeoutAnswer = observedResult.get();
            assertNotNull(timeoutAnswer);
            assertTrue(timeoutAnswer.timedOut());
            assertEquals(1, timeoutAnswer.outcomes().size());
            assertFalse(timeoutAnswer.outcomes().getFirst().state().isTerminal());
        } finally {
            slowChildGate.countDown();
        }
    }

    /**
     * P1-6: with a custom {@link DefaultSubRunExecutor.SubRunRuntimeAdapter} returning the default
     * {@link CancellationToken#none()} from {@code parentRunCancellation}, cancelling the explicit
     * {@code parentCancellation} after admission must still propagate to the child run, and normal
     * child completion must unregister the hook.
     */
    @Test
    void customAdapterPropagatesExplicitParentCancellationAfterAdmission() throws Exception {
        Phase9TestFixtures.MutableClock clock = new Phase9TestFixtures.MutableClock(BASE_TIME);
        InMemoryAgentStore store = new InMemoryAgentStore(clock);
        ModelRef model = ModelRef.mock("test-model");
        RunProfile profile = RunProfile.builder("default", model)
                .subRunPolicy(new SubRunPolicy(2, 4, false, Set.of()))
                .build();
        RunProfileSnapshot parentSnapshot = RunProfileSnapshot.fromProfile(
                profile, "1.0", AgentRuntime.profileFingerprint(profile),
                SessionKey.of("custom-adapter-parent"));

        SessionKey parentKey = parentSnapshot.sessionKey();
        store.create(parentKey, "Parent", Map.of());
        RunKey parentRunKey = seedRunningRun(store, parentKey, "parent-custom-cancel", "rt-custom",
                profile, BASE_TIME, Duration.ofMinutes(5L), false);

        AtomicReference<CancellationTokenSource> childTokenRef = new AtomicReference<>();
        AtomicReference<RunKey> abortedChildRef = new AtomicReference<>();
        AtomicReference<String> abortedReasonRef = new AtomicReference<>();
        AtomicInteger abortCount = new AtomicInteger();
        AtomicReference<CompletableFuture<ChildRunResult<String>>> activeStageRef =
                new AtomicReference<>();

        DefaultSubRunExecutor.SubRunRuntimeAdapter customAdapter =
                new DefaultSubRunExecutor.SubRunRuntimeAdapter() {
                    @Override
                    public Optional<RunProfile> resolveProfile(String profileId) {
                        return profileId.equals(profile.id()) ? Optional.of(profile) : Optional.empty();
                    }

                    @Override
                    public <T> CompletionStage<ChildRunResult<T>> startChildSessionRun(
                            ChildRunAdmission admission,
                            UserMessage taskMessage,
                            RunProfileSnapshot effectiveProfile,
                            OutputContract<T> output,
                            CancellationTokenSource childCancellation) {
                        childTokenRef.set(childCancellation);
                        CompletableFuture<ChildRunResult<T>> future = new CompletableFuture<>();
                        @SuppressWarnings("unchecked")
                        CompletableFuture<ChildRunResult<String>> typed =
                                (CompletableFuture<ChildRunResult<String>>) (CompletableFuture<?>) future;
                        activeStageRef.set(typed);
                        return future;
                    }

                    @Override
                    public Optional<StoredRun> findRun(RunKey runKey) {
                        return store.findRun(runKey);
                    }

                    @Override
                    public <T> AgentResult<T> resolveTerminalRun(
                            StoredRun stored, OutputContract<T> output) {
                        return new io.github.kongweiguang.ja.agent.execution.internal
                                .StoredRunResultResolver(store, id -> Optional.empty())
                                .resolve(stored, output);
                    }

                    @Override
                    public void abortRun(RunKey runKey, String reason) {
                        abortCount.incrementAndGet();
                        abortedChildRef.set(runKey);
                        abortedReasonRef.set(reason);
                    }
                };

        DefaultSubRunExecutor executor = new DefaultSubRunExecutor(
                store, store, customAdapter, clock, "rt-custom", Duration.ofMinutes(5L));

        // 1. Explicit parentCancellation cancelled post-admission must cancel child and call abortRun.
        try (CancellationTokenSource explicitParent = new CancellationTokenSource()) {
            ChildRunHandle<String> handle = executor.spawn(
                    parentRunKey,
                    parentSnapshot,
                    0,
                    ChildRunRequest.isolated("child-cancelled-explicitly"),
                    explicitParent);
            assertFalse(childTokenRef.get().isCancelled());
            explicitParent.cancel("caller aborted");
            assertTrue(childTokenRef.get().isCancelled());
            assertEquals("caller aborted", childTokenRef.get().reason());
            assertEquals(1, abortCount.get());
            assertEquals(handle.childRunKey(), abortedChildRef.get());
            assertEquals("caller aborted", abortedReasonRef.get());

            activeStageRef.get().complete(new ChildRunResult<>(
                    handle.childRunKey(), RunState.CANCELLED, null, null, null,
                    JaException.cancelled("caller aborted")));
            assertEquals(RunState.CANCELLED,
                    handle.result().toCompletableFuture().get(3L, TimeUnit.SECONDS).terminalState());
        }

        // 2. Normal child completion must unregister the explicit parentCancellation callback.
        abortCount.set(0);
        try (CancellationTokenSource explicitParent = new CancellationTokenSource()) {
            ChildRunHandle<String> handle = executor.spawn(
                    parentRunKey,
                    parentSnapshot,
                    0,
                    ChildRunRequest.isolated("child-completes-normally"),
                    explicitParent);
            activeStageRef.get().complete(new ChildRunResult<>(
                    handle.childRunKey(), RunState.COMPLETED, null, "ok", null, null));
            assertEquals(RunState.COMPLETED,
                    handle.result().toCompletableFuture().get(3L, TimeUnit.SECONDS).terminalState());
            explicitParent.cancel("late parent cancel");
            assertEquals(0, abortCount.get(), "completed child must unregister explicit parent cancel hook");
        }
    }

    /** Builds a local runtime sharing {@code store} and {@code clock} with explicit instance id. */
    private static AgentRuntime buildRuntime(
            String instanceId,
            AgentStore store,
            Phase9TestFixtures.MutableClock clock,
            ModelProvider provider,
            RunProfile profile,
            boolean autoRecovery) {
        return AgentRuntime.builder()
                .instanceId(instanceId)
                .store(store)
                .clock(clock)
                .providerRegistry(new ProviderRegistry(List.of(provider)))
                .profile(profile)
                .defaultProfile(profile.id())
                .autoRecovery(autoRecovery)
                .build();
    }

    /** Seeds an active {@code RUNNING} run optionally containing a {@code RUNNING} non-SAFE tool intent. */
    private static RunKey seedRunningRun(
            InMemoryAgentStore store,
            SessionKey sessionKey,
            String runId,
            String ownerId,
            RunProfile profile,
            Instant now,
            Duration leaseDuration,
            boolean withRunningNonSafeIntent) {
        if (!withRunningNonSafeIntent) {
            return seedRunningRunWithIntent(
                    store, sessionKey, runId, ownerId, profile, now, leaseDuration,
                    null, null, null);
        }
        return seedRunningRunWithIntent(
                store, sessionKey, runId, ownerId, profile, now, leaseDuration,
                "charge_card", ReplayPolicy.NEVER, "fp-tool");
    }

    /** Seeds an active {@code RUNNING} run optionally containing one {@code RUNNING} tool intent. */
    private static RunKey seedRunningRunWithIntent(
            InMemoryAgentStore store,
            SessionKey sessionKey,
            String runId,
            String ownerId,
            RunProfile profile,
            Instant now,
            Duration leaseDuration,
            String toolName,
            ReplayPolicy replayPolicy,
            String toolFingerprint) {
        boolean withIntent = toolName != null;
        RunKey runKey = RunKey.of(sessionKey, runId);
        String entryId = "entry-" + UUID.randomUUID();
        SessionEntry userEntry = new SessionEntry(
                entryId,
                sessionKey.sessionId(),
                null,
                1L,
                EntryType.MESSAGE,
                MessageCodec.toJson(UserMessage.text("seed")),
                now);
        RunProfileSnapshot snapshot = RunProfileSnapshot.fromProfile(
                profile, "1.0", AgentRuntime.profileFingerprint(profile), sessionKey);
        ExecutionFence initialFence = new ExecutionFence(ownerId, 0L, now.minusSeconds(1L));
        StoredRun initial = new StoredRun(
                runKey,
                RunState.RUNNING,
                ExecutionPhase.EXECUTE_TOOLS,
                0L,
                initialFence,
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
        RunCheckpoint cp = new RunCheckpoint(
                runKey,
                0L,
                ExecutionPhase.EXECUTE_TOOLS,
                0,
                entryId,
                null,
                withIntent ? "batch-" + runId : null,
                snapshot,
                TurnSnapshot.initial(0),
                RunAccounting.ZERO,
                OutputProgress.none(),
                PendingQueues.empty());
        store.start(new StartRunCommand(
                sessionKey,
                0L,
                null,
                EntryBatch.single(userEntry),
                initial,
                cp,
                "op-" + runId,
                "fp-" + runId,
                initialFence,
                List.of()));
        ExecutionFence claimed = store.claim(runKey, ownerId, now, now.plus(leaseDuration)).orElseThrow();
        if (withIntent) {
            StoredRun running = store.findRun(runKey).orElseThrow();
            String batchId = "batch-" + runId;
            ToolIntent intent = new ToolIntent(
                    runKey,
                    batchId,
                    0,
                    "call-0",
                    toolName,
                    JsonObject.empty(),
                    toolFingerprint,
                    replayPolicy,
                    "exec-key-" + runId,
                    ToolIntentState.RUNNING,
                    1,
                    claimed.generation(),
                    null,
                    null,
                    null,
                    now);
            RunCheckpoint nextCp = new RunCheckpoint(
                    runKey,
                    Math.addExact(running.revision(), 1L),
                    ExecutionPhase.EXECUTE_TOOLS,
                    0,
                    entryId,
                    null,
                    batchId,
                    snapshot,
                    TurnSnapshot.initial(0),
                    RunAccounting.ZERO,
                    OutputProgress.none(),
                    PendingQueues.empty());
            store.commit(new RunCommit.PrepareToolBatch(
                    runKey,
                    running.revision(),
                    entryId,
                    claimed,
                    EntryBatch.of(List.of()),
                    List.of(intent),
                    null,
                    RunState.RUNNING,
                    ExecutionPhase.EXECUTE_TOOLS,
                    nextCp,
                    List.of()));
        }
        return runKey;
    }

    /** Seeds a completed child run linked to {@code parentRunKey} with a final assistant summary. */
    private static RunKey seedCompletedChildRun(
            InMemoryAgentStore store,
            RunKey parentRunKey,
            SessionKey childSessionKey,
            String childRunId,
            RunProfile profile,
            Instant now) {
        RunKey childRunKey = RunKey.of(childSessionKey, childRunId);
        String userEntryId = "cu-" + childRunId;
        String assistantEntryId = "ca-" + childRunId;
        SessionEntry userEntry = new SessionEntry(
                userEntryId,
                childSessionKey.sessionId(),
                null,
                1L,
                EntryType.MESSAGE,
                MessageCodec.toJson(UserMessage.text("task-" + childRunId)),
                now);
        SessionEntry assistantEntry = new SessionEntry(
                assistantEntryId,
                childSessionKey.sessionId(),
                userEntryId,
                2L,
                EntryType.MESSAGE,
                MessageCodec.toJson(Phase9TestFixtures.assistantMessage(
                        List.of(TextContent.of("done-" + childRunId)),
                        StopReason.STOP,
                        Usage.ZERO,
                        profile.defaultModel())),
                now);
        RunProfileSnapshot snapshot = RunProfileSnapshot.fromProfile(
                profile, "1.0", AgentRuntime.profileFingerprint(profile), childSessionKey);
        ExecutionFence fence = new ExecutionFence("rt-child", 0L, now.plus(Duration.ofMinutes(5L)));
        StoredRun initial = new StoredRun(
                childRunKey,
                RunState.RUNNING,
                ExecutionPhase.FINALIZE_RUN,
                0L,
                fence,
                userEntryId,
                null,
                snapshot,
                RunAccounting.ZERO,
                null,
                null,
                parentRunKey.sessionId(),
                parentRunKey.runId(),
                1,
                null,
                null,
                null,
                now,
                now,
                null);
        RunCheckpoint cp = new RunCheckpoint(
                childRunKey,
                0L,
                ExecutionPhase.FINALIZE_RUN,
                0,
                userEntryId,
                null,
                null,
                snapshot,
                TurnSnapshot.initial(0),
                RunAccounting.ZERO,
                OutputProgress.none(),
                PendingQueues.empty());
        store.start(new StartRunCommand(
                childSessionKey,
                0L,
                null,
                EntryBatch.single(userEntry),
                initial,
                cp,
                "op-child-" + childRunId,
                "fp-child-" + childRunId,
                fence,
                List.of()));
        StoredRun active = store.findRun(childRunKey).orElseThrow();
        StoredRun terminal = new StoredRun(
                childRunKey,
                RunState.COMPLETED,
                ExecutionPhase.FINALIZE_RUN,
                Math.addExact(active.revision(), 1L),
                null,
                userEntryId,
                assistantEntryId,
                snapshot,
                RunAccounting.ZERO,
                null,
                null,
                parentRunKey.sessionId(),
                parentRunKey.runId(),
                1,
                null,
                null,
                null,
                now,
                now,
                now);
        store.commit(new RunCommit.FinishRun(
                childRunKey,
                active.revision(),
                userEntryId,
                active.fence(),
                EntryBatch.single(assistantEntry),
                terminal,
                null,
                null,
                null,
                List.of()));
        return childRunKey;
    }

    /** Reads the internal per-run tool semaphore map solely to assert cleanup in P2-B. */
    @SuppressWarnings("unchecked")
    private static Map<RunKey, ?> runToolsMap(ExecutionAdmissionController controller)
            throws ReflectiveOperationException {
        Field field = ExecutionAdmissionController.class.getDeclaredField("runTools");
        field.setAccessible(true);
        return (Map<RunKey, ?>) field.get(controller);
    }

    /** Minimal delegating {@link AgentStore} for deterministic fault-injection hooks. */
    private static class DelegatingAgentStore implements AgentStore {
        private final AgentStore delegate;

        DelegatingAgentStore(AgentStore delegate) {
            this.delegate = delegate;
        }

        @Override
        public SessionSnapshot create(SessionKey key, String title, Map<String, String> metadata) {
            return delegate.create(key, title, metadata);
        }

        @Override
        public Optional<SessionSnapshot> find(SessionKey key) {
            return delegate.find(key);
        }

        @Override
        public SessionReadView readActive(SessionKey key) {
            return delegate.readActive(key);
        }

        @Override
        public SessionTree readTree(SessionKey key) {
            return delegate.readTree(key);
        }

        @Override
        public SessionSnapshot branch(SessionKey key, long expectedVersion, String targetEntryId) {
            return delegate.branch(key, expectedVersion, targetEntryId);
        }

        @Override
        public SessionSnapshot updateMetadata(
                SessionKey key, long expectedVersion, String title, Map<String, String> metadata) {
            return delegate.updateMetadata(key, expectedVersion, title, metadata);
        }

        @Override
        public Optional<StoredAttachment> findAttachment(SessionKey key, String attachmentId) {
            return delegate.findAttachment(key, attachmentId);
        }

        @Override
        public void delete(SessionKey key) {
            delegate.delete(key);
        }

        @Override
        public SessionSnapshot createSeededSession(
                SessionKey childKey,
                String title,
                Map<String, String> metadata,
                InitialContextSeed seed,
                List<StoredAttachment> attachments) {
            return delegate.createSeededSession(childKey, title, metadata, seed, attachments);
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

        @Override
        public Optional<SuspensionBatch> findOpen(RunKey runKey) {
            return delegate.findOpen(runKey);
        }

        @Override
        public Optional<SuspensionBatch> findBatch(RunKey runKey, String batchId) {
            return delegate.findBatch(runKey, batchId);
        }

        @Override
        public SuspensionSubmitResult submit(
                RunKey runKey, String batchId, SuspensionSubmission submission, Instant now) {
            return delegate.submit(runKey, batchId, submission, now);
        }

        @Override
        public Optional<SuspensionBatch> cancelOpen(
                RunKey runKey, String actor, String reason, Instant now) {
            return delegate.cancelOpen(runKey, actor, reason, now);
        }

        @Override
        public List<DueSuspension> findDue(Instant now, int limit, DueSuspensionCursor after) {
            return delegate.findDue(now, limit, after);
        }

        @Override
        public List<JournalEvent> readAfter(RunKey runKey, long afterCursor, int limit) {
            return delegate.readAfter(runKey, afterCursor, limit);
        }

        @Override
        public long highWatermark(RunKey runKey) {
            return delegate.highWatermark(runKey);
        }

        @Override
        public Optional<StoredRun> snapshot(RunKey runKey) {
            return delegate.snapshot(runKey);
        }

        @Override
        public List<SessionSnapshot> listSessions(String tenantId, String userId, int limit, int offset) {
            return delegate.listSessions(tenantId, userId, limit, offset);
        }

        @Override
        public List<SessionSnapshot> listAllSessions(int limit, int offset) {
            return delegate.listAllSessions(limit, offset);
        }

        @Override
        public SessionSnapshot archive(SessionKey key, Instant now) {
            return delegate.archive(key, now);
        }

        @Override
        public void purge(SessionKey key) {
            delegate.purge(key);
        }

        @Override
        public RetentionBatchResult purgeArchivedSessionsBefore(Instant cutoff, int batchSize) {
            return delegate.purgeArchivedSessionsBefore(cutoff, batchSize);
        }
    }
}
