/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchView;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalDecision;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalPolicy;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalSubmission;
import io.github.kongweiguang.ja.agent.domain.approval.DefaultApprovalArgumentProjector;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.domain.middleware.GuardrailDecision;
import io.github.kongweiguang.ja.agent.domain.middleware.ToolGuardrail;
import io.github.kongweiguang.ja.agent.domain.output.OutputContract;
import io.github.kongweiguang.ja.agent.domain.output.OutputStrategyMode;
import io.github.kongweiguang.ja.agent.domain.output.StructuredAgentRun;
import io.github.kongweiguang.ja.agent.domain.output.StructuredResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.ApprovalClaim;
import io.github.kongweiguang.ja.agent.domain.session.EntryBatch;
import io.github.kongweiguang.ja.agent.domain.session.EntryType;
import io.github.kongweiguang.ja.agent.domain.session.MessageCodec;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionStore;
import io.github.kongweiguang.ja.agent.domain.session.StoredApprovalBatch;
import io.github.kongweiguang.ja.agent.domain.session.StoredRun;
import io.github.kongweiguang.ja.agent.domain.subrun.ChildRunHandle;
import io.github.kongweiguang.ja.agent.domain.subrun.ChildRunRequest;
import io.github.kongweiguang.ja.agent.domain.subrun.ChildRunResult;
import io.github.kongweiguang.ja.agent.domain.subrun.SubRunPolicy;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ToolExecutionMode;
import io.github.kongweiguang.ja.agent.domain.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.domain.tool.Tools;
import io.github.kongweiguang.ja.agent.infrastructure.store.InMemorySessionStore;
import io.github.kongweiguang.ja.agent.support.AgentTestSupport;
import io.github.kongweiguang.ja.agent.support.ScriptedMockProvider;
import io.github.kongweiguang.ja.agent.support.StopReasonMockProvider;
import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.AttachmentLimits;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.ImageContent;
import io.github.kongweiguang.ja.ai.domain.model.ModelApi;
import io.github.kongweiguang.ja.ai.domain.model.StopReason;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.ai.domain.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.domain.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.domain.stream.EventStream;
import io.github.kongweiguang.ja.ai.domain.stream.SequencedEvent;
import io.github.kongweiguang.ja.ai.infrastructure.provider.MockModelProvider;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Root-cause regression coverage for Codex Audit #1 core runtime fixes: child tool allowlist
 * enforcement, approval expiry execution guards, cross-instance claim ownership, suspension/abort
 * handoff, post-tool crash recovery, terminal persistence failure handling, structured-output
 * correction/isolation, strategy restoration, pre-persistence attachment validation, durable child
 * concurrency/cascade cancellation, inherited attachment references, and P2 event/expiry/locking.
 *
 * @author kongweiguang
 */
class RuntimeAuditRegressionTest {
    private static final Instant START = Instant.parse("2026-10-01T10:00:00Z");
    private static final Usage U1 = new Usage(4, 2, 0, 0, 0, 6);
    private static final Usage U2 = new Usage(6, 3, 0, 0, 0, 9);

    /** Minimal record decoded by structured-output contracts. */
    record Report(String title, int count) {
    }

    /** P0-01: child request schema excludes disallowed tools and hallucinated calls never execute. */
    @Test
    void childToolAllowlistEnforcedInRequestSchemaAndPreflight() throws Exception {
        AtomicInteger allowedExecutions = new AtomicInteger();
        AtomicInteger deniedExecutions = new AtomicInteger();
        AgentTool readTool = simpleTool("read_tool", ToolFlags.defaults(), allowedExecutions);
        AgentTool writeTool = simpleTool("write_tool", ToolFlags.defaults(), deniedExecutions);
        ScriptedMockProvider scripts = new ScriptedMockProvider()
                .enqueueText("parent-done")
                .enqueueToolCall("call-write", "write_tool", JsonObject.empty())
                .enqueueText("child-done");
        RecordingProvider provider = new RecordingProvider(scripts);
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .tool(readTool)
                .tool(writeTool)
                .subRunPolicy(new SubRunPolicy(2, 4, false, Set.of("read_tool")))
                .build()) {
            SessionKey parentKey = new SessionKey("tenant-audit", "user-audit", "parent-allow");
            AgentSession parentSession = runtime.openSession(parentKey);
            AgentRun parentRun = parentSession.prompt("parent task");
            AgentTestSupport.await(parentRun);

            SessionKey childKey = new SessionKey("tenant-audit", "user-audit", "child-allow");
            AgentSession childSession = runtime.openSession(childKey);
            AgentRun childRun = childSession.startChildRun(
                    UserMessage.text("child task"), null, 1, parentKey, parentRun.runId());
            AgentResult childResult = AgentTestSupport.await(childRun);

            assertEquals(RunState.COMPLETED, childResult.state());
            assertEquals("child-done", childResult.finalMessage().text());
            assertEquals(0, deniedExecutions.get());
            assertEquals(0, allowedExecutions.get());
            // Second recorded request is the child's first model request.
            CompletionRequest childRequest = provider.requests.get(1);
            List<String> toolNames = childRequest.tools().stream()
                    .map(definition -> definition.name())
                    .toList();
            assertTrue(toolNames.contains("read_tool"));
            assertFalse(toolNames.contains("write_tool"));
            List<ToolResultMessage> results = AgentTestSupport.toolResults(childSession);
            assertEquals(1, results.size());
            assertTrue(results.getFirst().isError());
            assertTrue(AgentTestSupport.text(results.getFirst()).contains("not allowed"));
        }
    }

    /** P0-02: an approval approved before expiry but executed after it yields locked errors only. */
    @Test
    void expiredApprovedRequestProducesLockedErrorWithZeroExecutions() throws Exception {
        MutableClock clock = new MutableClock(START);
        AtomicInteger executions = new AtomicInteger();
        AgentTool first = approvalTool("first_action", executions, "first-ok");
        AgentTool second = approvalTool("second_action", executions, "second-ok");
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueue(new MockModelProvider()
                        .enqueueToolCall("call-1", "first_action", JsonObject.empty())
                        .enqueueToolCall("call-2", "second_action", JsonObject.empty()))
                .enqueueText("done");
        ApprovalPolicy policy = new ApprovalPolicy(
                Duration.ofMinutes(10), DefaultApprovalArgumentProjector.strictDefault(), "v1");
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .tool(first)
                .tool(second)
                .approvalPolicy(policy)
                .clock(clock)
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun run = session.prompt("two approvals expire");
            ApprovalBatchView view = awaitPending(session);
            awaitCondition(
                    () -> run.state() == RunState.WAITING_APPROVAL, "run did not suspend");
            assertEquals(2, view.approvals().size());

            session.resume(
                    new ApprovalSubmission(
                            view.approvals().get(0).request().approvalId(),
                            view.expectedSessionVersion(),
                            ApprovalDecision.APPROVE,
                            "ok"),
                    "alice");

            clock.advance(Duration.ofMinutes(20));
            session.expireApprovals(clock.instant());
            AgentResult result = AgentTestSupport.await(run);

            assertEquals(RunState.COMPLETED, result.state());
            assertEquals(0, executions.get());
            List<ToolResultMessage> toolResults = AgentTestSupport.toolResults(session);
            assertEquals(2, toolResults.size());
            for (ToolResultMessage toolResult : toolResults) {
                assertTrue(toolResult.isError());
                assertTrue(AgentTestSupport.text(toolResult).contains("expired"));
            }
        }
    }

    /** P1-02: another live runtime does not mark an executing batch outcome unknown. */
    @Test
    void twoRuntimesSharingStoreDoNotMarkLiveExecutingBatchUnknown() throws Exception {
        InMemorySessionStore store = new InMemorySessionStore();
        CountDownLatch toolStarted = new CountDownLatch(1);
        CountDownLatch releaseTool = new CountDownLatch(1);
        AtomicInteger executions = new AtomicInteger();
        AgentTool blocking = Tools.define(
                "blocking_action",
                "blocks while executing",
                permissiveSchema(),
                ToolFlags.builder().requiresApproval(true).build(),
                (context, arguments, cancellation, updates) -> {
                    executions.incrementAndGet();
                    toolStarted.countDown();
                    awaitLatchQuietly(releaseTool);
                    return CompletableFuture.completedFuture(ToolResult.text("blocked-done"));
                });
        ScriptedMockProvider providerA = new ScriptedMockProvider()
                .enqueueToolCall("call-1", "blocking_action", JsonObject.empty())
                .enqueueText("done");
        AgentRuntime runtimeA = AgentTestSupport.runtime(providerA)
                .sessionStore(store)
                .tool(blocking)
                .clock(Clock.fixed(START, ZoneOffset.UTC))
                .build();
        AgentRuntime runtimeB = AgentTestSupport.runtime(new ScriptedMockProvider())
                .sessionStore(store)
                .tool(blocking)
                .clock(Clock.fixed(START, ZoneOffset.UTC))
                .build();
        AgentRun runA = null;
        try {
            AgentSession sessionA = runtimeA.openSession();
            runA = sessionA.prompt("execute on A");
            AgentRun trackedRun = runA;
            ApprovalBatchView view = awaitPending(sessionA);
            awaitCondition(
                    () -> trackedRun.state() == RunState.WAITING_APPROVAL, "run A did not suspend");
            sessionA.resume(
                    new ApprovalSubmission(
                            view.approvals().getFirst().request().approvalId(),
                            view.expectedSessionVersion(),
                            ApprovalDecision.APPROVE,
                            "ok"),
                    "alice");
            awaitLatch(toolStarted);
            StoredApprovalBatch executing =
                    store.findOpenBatch(sessionA.key()).orElseThrow();
            assertEquals(ApprovalBatchStatus.EXECUTING, executing.state());

            AgentSession sessionB = runtimeB.getSession(sessionA.key());
            JaException conflict = assertThrows(
                    JaException.class, () -> sessionB.resume(trackedRun.runId()));
            assertEquals(JaErrorCode.APPROVAL_CONFLICT, conflict.errorCode());
            assertTrue(conflict.getMessage().contains("currently executing on another runtime instance"));
            assertEquals(
                    ApprovalBatchStatus.EXECUTING,
                    store.findOpenBatch(sessionA.key()).orElseThrow().state());
        } finally {
            releaseTool.countDown();
        }
        assertEquals(RunState.COMPLETED, AgentTestSupport.await(runA).state());
        assertEquals(1, executions.get());
        runtimeA.close();
        runtimeB.close();
    }

    /** P1-03: run.abort() on a suspended handle durably cancels the batch and completes CANCELLED. */
    @Test
    void suspendedRunAbortDurablyCancelsBatchAndCompletesCancelled() throws Exception {
        AtomicInteger executions = new AtomicInteger();
        AgentTool guarded = approvalTool("guarded_action", executions, "must-not-run");
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueueToolCall("call-1", "guarded_action", JsonObject.empty())
                .enqueueText("unused");
        InMemorySessionStore store = new InMemorySessionStore();
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .sessionStore(store)
                .tool(guarded)
                .clock(Clock.fixed(START, ZoneOffset.UTC))
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun run = session.prompt("suspend then abort via handle");
            awaitPending(session);
            awaitCondition(
                    () -> run.state() == RunState.WAITING_APPROVAL, "run did not suspend");

            run.abort("abort via run handle");
            AgentResult result = AgentTestSupport.await(run);

            assertEquals(RunState.CANCELLED, result.state());
            assertEquals(0, executions.get());
            assertTrue(store.findOpenBatch(session.key()).isEmpty());
            List<ToolResultMessage> toolResults = AgentTestSupport.toolResults(session);
            assertEquals(1, toolResults.size());
            assertTrue(toolResults.getFirst().isError());
            assertTrue(AgentTestSupport.text(toolResults.getFirst()).contains("cancelled"));
            assertTrue(events(run).stream().anyMatch(event ->
                    event instanceof AgentEvent.RunFailed failed
                            && failed.terminalState() == RunState.CANCELLED));
        }
    }

    /** P1-04: crash after committed tool results resumes next turn without replaying tools. */
    @Test
    void committedToolResultsResumeAtNextModelTurnWithoutToolReplay() throws Exception {
        InMemorySessionStore store = new InMemorySessionStore();
        AtomicInteger executions = new AtomicInteger();
        AgentTool guarded = approvalTool("guarded_action", executions, "must-not-run");
        AgentRuntime runtime1 = AgentTestSupport.runtime(new ScriptedMockProvider()
                        .enqueueToolCall("call-1", "guarded_action", JsonObject.empty()))
                .sessionStore(store)
                .tool(guarded)
                .clock(Clock.fixed(START, ZoneOffset.UTC))
                .build();
        SessionKey key;
        String runId;
        AgentSession session1 = runtime1.openSession();
        key = session1.key();
        AgentRun run1 = session1.prompt("suspend before crash");
        ApprovalBatchView view = awaitPending(session1);
        awaitCondition(() -> run1.state() == RunState.WAITING_APPROVAL, "run did not suspend");
        runId = run1.runId();
        StoredApprovalBatch suspended = store.findOpenBatch(key).orElseThrow();
        runtime1.close();

        try (AgentRuntime runtime2 = AgentTestSupport.runtime(
                        new ScriptedMockProvider().enqueueText("after-recovery"))
                .sessionStore(store)
                .tool(guarded)
                .clock(Clock.fixed(START, ZoneOffset.UTC))
                .build()) {
            AgentSession session2 = runtime2.getSession(key);
            Instant now = START;
            store.recordDecision(
                    key,
                    new ApprovalSubmission(
                            view.approvals().getFirst().request().approvalId(),
                            suspended.batch().expectedSessionVersion(),
                            ApprovalDecision.APPROVE,
                            "ok"),
                    "alice",
                    now);
            StoredApprovalBatch refreshed = store.findBatch(key, suspended.batch().batchId())
                    .orElseThrow();
            ApprovalClaim claim = store.claimReadyBatch(
                            key,
                            refreshed.batch().batchId(),
                            refreshed.batchVersion(),
                            "manual-crash-claim",
                            now)
                    .orElseThrow();
            ToolCall originalCall = suspended.batch().calls().getFirst().originalCall();
            ToolResultMessage committed = new ToolResultMessage(
                    originalCall.id(),
                    originalCall.name(),
                    List.of(TextContent.of("side-effect-committed")),
                    false,
                    now,
                    Duration.ZERO);
            EntryBatch entryBatch = session2.encodeMessages(
                    List.of(committed),
                    suspended.batch().expectedTipEntryId(),
                    suspended.batch().expectedSessionVersion(),
                    now);
            store.completeBatch(
                    key, claim, entryBatch, claim.batch().continuation().nextPostToolTurn());
            assertTrue(store.findOpenBatch(key).isEmpty());
            assertEquals(RunState.RUNNING, store.findRun(key, runId).orElseThrow().state());

            AgentRun recovered = session2.resume(runId);
            AgentResult result = AgentTestSupport.await(recovered);

            assertEquals(RunState.COMPLETED, result.state(), result.errorMessage());
            assertEquals("after-recovery", result.finalMessage().text());
            assertEquals(0, executions.get());
            List<ToolResultMessage> results = AgentTestSupport.toolResults(session2);
            assertEquals(1, results.size());
            assertEquals("side-effect-committed", AgentTestSupport.text(results.getFirst()));
        }
    }

    /** P1-04B: finishRun persistence failure publishes FAILED instead of fake COMPLETED. */
    @Test
    void terminalPersistenceFailurePublishesFailedNotCompleted() throws Exception {
        InMemorySessionStore delegate = new InMemorySessionStore();
        SessionStore failing = (SessionStore) Proxy.newProxyInstance(
                SessionStore.class.getClassLoader(),
                new Class<?>[] {SessionStore.class},
                (proxy, method, args) -> {
                    if ("finishRun".equals(method.getName())
                            || "finishRunOwned".equals(method.getName())) {
                        throw JaException.internalError(
                                "simulated terminal persistence failure", null);
                    }
                    try {
                        return method.invoke(delegate, args);
                    } catch (InvocationTargetException error) {
                        throw error.getCause();
                    }
                });
        ScriptedMockProvider provider = new ScriptedMockProvider().enqueueText("done");
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .sessionStore(failing)
                .clock(Clock.fixed(START, ZoneOffset.UTC))
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun run = session.prompt("finish fails");
            AgentResult result = AgentTestSupport.await(run);

            assertEquals(RunState.FAILED, result.state());
            assertTrue(result.errorMessage().contains("terminal"));
            assertTrue(events(run).stream().anyMatch(event -> event instanceof AgentEvent.RunFailed));
            assertFalse(events(run).stream().anyMatch(event -> event instanceof AgentEvent.RunCompleted));
        }
    }

    /** P1-07: truncated synthetic submissions charge correction budget without persisting candidate. */
    @Test
    void truncatedSyntheticSubmissionChargesCorrectionBudget() throws Exception {
        OutputContract<Report> contract = OutputContracts.forRecord(
                "truncated_report_v1", Report.class, OutputStrategyMode.TOOL_FALLBACK, 1);
        ScriptedMockProvider truncatedScript = new ScriptedMockProvider()
                .enqueue(new MockModelProvider()
                        .enqueueToolCall(
                                "sub-trunc",
                                "ja_submit_output",
                                JsonObject.builder().put("title", "BROKEN").put("count", 1).build()));
        ScriptedMockProvider fixedScript = new ScriptedMockProvider()
                .enqueue(new MockModelProvider()
                        .enqueueToolCall(
                                "sub-fixed",
                                "ja_submit_output",
                                JsonObject.builder().put("title", "fixed").put("count", 2).build()));
        ModelProvider provider = new SequenceProvider(
                new StopReasonMockProvider(truncatedScript, StopReason.LENGTH), fixedScript);
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .outputContract(contract)
                .clock(Clock.fixed(START, ZoneOffset.UTC))
                .build()) {
            AgentSession session = runtime.openSession();
            StructuredAgentRun<Report> run =
                    session.promptStructured(UserMessage.text("make report"), contract);
            StructuredResult<Report> structured =
                    run.structuredResult().toCompletableFuture().get(5, TimeUnit.SECONDS);
            AgentResult result = AgentTestSupport.await(run);

            assertEquals(RunState.COMPLETED, result.state());
            assertEquals(new Report("fixed", 2), structured.value());
            assertEquals(1, structured.correctionAttempts());
            assertEquals(OutputStrategyMode.TOOL_FALLBACK, structured.strategyUsed());
            assertTrue(events(run).stream().anyMatch(AgentEvent.OutputCorrectionRequested.class::isInstance));
            String payloads = session.tree().activePath().stream()
                    .filter(entry -> entry.type() == EntryType.MESSAGE)
                    .map(entry -> entry.payload().toString())
                    .reduce("", (left, right) -> left + right);
            assertFalse(payloads.contains("BROKEN"));
        }
    }

    /** P1-07: mixed business+synthetic turn strips invalid candidate text from history/events. */
    @Test
    void mixedTurnStripsInvalidCandidateText() throws Exception {
        AtomicInteger executions = new AtomicInteger();
        AgentTool echo = simpleTool("echo_tool", ToolFlags.defaults(), executions);
        OutputContract<Report> contract = OutputContracts.forRecord(
                "mixed_strip_v1", Report.class, OutputStrategyMode.TOOL_FALLBACK, 2);
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueue(new MockModelProvider()
                        .enqueueUsage(U1)
                        .enqueueText("SECRET_INVALID_CANDIDATE {\"title\":\"BAD\",\"count\":0}")
                        .enqueueToolCall("biz-1", "echo_tool", JsonObject.empty())
                        .enqueueToolCall(
                                "sub-1",
                                "ja_submit_output",
                                JsonObject.builder().put("title", "premature").put("count", 1).build()))
                .enqueue(new MockModelProvider()
                        .enqueueUsage(U2)
                        .enqueueToolCall(
                                "sub-2",
                                "ja_submit_output",
                                JsonObject.builder().put("title", "safe-final").put("count", 3).build()));
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .tool(echo)
                .outputContract(contract)
                .clock(Clock.fixed(START, ZoneOffset.UTC))
                .build()) {
            AgentSession session = runtime.openSession();
            StructuredAgentRun<Report> run =
                    session.promptStructured(UserMessage.text("mixed report"), contract);
            StructuredResult<Report> structured =
                    run.structuredResult().toCompletableFuture().get(5, TimeUnit.SECONDS);
            AgentResult result = AgentTestSupport.await(run);

            assertEquals(RunState.COMPLETED, result.state());
            assertEquals(new Report("safe-final", 3), structured.value());
            assertEquals(1, executions.get());
            String payloads = session.tree().activePath().stream()
                    .map(entry -> entry.payload().toString())
                    .reduce("", (left, right) -> left + right);
            assertFalse(payloads.contains("SECRET_INVALID_CANDIDATE"));
            assertFalse(events(run).stream().anyMatch(event -> event.toString().contains("SECRET_INVALID_CANDIDATE")));
            for (io.github.kongweiguang.ja.ai.domain.model.Message message : result.newMessages()) {
                if (message instanceof AssistantMessage assistant && assistant.hasToolCalls()) {
                    assertTrue(assistant.content().stream().noneMatch(TextContent.class::isInstance));
                }
            }
        }
    }

    /** P1-09: AUTO fallback state survives approval restart and never retries native schema. */
    @Test
    void autoFallbackSurvivesApprovalRestartWithoutRetryingNative() throws Exception {
        InMemorySessionStore store = new InMemorySessionStore();
        AtomicInteger executions = new AtomicInteger();
        AgentTool guarded = approvalTool("approve_lookup", executions, "lookup-ok");
        OutputContract<Report> contract = OutputContracts.forRecord(
                "auto_fallback_restart_v1", Report.class, OutputStrategyMode.AUTO, 2);
        ModelProvider nativeFailure = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation) {
                throw JaException.unsupportedResponseFormat(400, "response_format unsupported");
            }
        };
        ScriptedMockProvider fallbackTool = new ScriptedMockProvider()
                .enqueue(new MockModelProvider()
                        .enqueueUsage(U1)
                        .enqueueToolCall("call-1", "approve_lookup", JsonObject.empty()));
        ModelProvider provider1 = new SequenceProvider(nativeFailure, fallbackTool);
        AgentRuntime runtime1 = AgentTestSupport.runtime(provider1)
                .sessionStore(store)
                .tool(guarded)
                .outputContract(contract)
                .clock(Clock.fixed(START, ZoneOffset.UTC))
                .build();
        AgentSession session1 = runtime1.openSession();
        SessionKey key = session1.key();
        StructuredAgentRun<Report> run1 =
                session1.promptStructured(UserMessage.text("fallback then approval"), contract);
        ApprovalBatchView view = awaitPending(session1);
        awaitCondition(() -> run1.state() == RunState.WAITING_APPROVAL, "run did not suspend");
        StoredApprovalBatch suspended = store.findOpenBatch(key).orElseThrow();
        assertEquals(OutputStrategyMode.TOOL_FALLBACK, suspended.batch().continuation().effectiveStrategy());
        assertTrue(suspended.batch().continuation().nativeFallbackUsed());
        String runId = run1.runId();
        runtime1.close();

        RecordingProvider provider2 = new RecordingProvider(new ScriptedMockProvider()
                .enqueue(new MockModelProvider()
                        .enqueueUsage(U2)
                        .enqueueToolCall(
                                "sub-2",
                                "ja_submit_output",
                                JsonObject.builder().put("title", "restart-final").put("count", 7).build())));
        try (AgentRuntime runtime2 = AgentTestSupport.runtime(provider2)
                .sessionStore(store)
                .tool(guarded)
                .outputContract(contract)
                .clock(Clock.fixed(START, ZoneOffset.UTC))
                .build()) {
            AgentSession session2 = runtime2.getSession(key);
            StructuredAgentRun<Report> restored = session2.restoreStructured(runId, contract);
            ApprovalBatchView pending = awaitPending(session2);
            session2.resume(
                    new ApprovalSubmission(
                            pending.approvals().getFirst().request().approvalId(),
                            pending.expectedSessionVersion(),
                            ApprovalDecision.APPROVE,
                            "ok"),
                    "alice");
            StructuredResult<Report> structured =
                    restored.structuredResult().toCompletableFuture().get(5, TimeUnit.SECONDS);
            AgentResult result = AgentTestSupport.await(restored);

            assertEquals(RunState.COMPLETED, result.state());
            assertEquals(new Report("restart-final", 7), structured.value());
            assertEquals(OutputStrategyMode.TOOL_FALLBACK, structured.strategyUsed());
            assertEquals(1, executions.get());
            assertFalse(provider2.requests.isEmpty());
            CompletionRequest resumedRequest = provider2.requests.getFirst();
            assertEquals(null, resumedRequest.responseFormat());
            assertTrue(resumedRequest.tools().stream()
                    .anyMatch(tool -> tool.name().equals("ja_submit_output")));
        }
    }

    /** P1-09: restoreStructured with an explicit unregistered matching contract resumes cleanly. */
    @Test
    void restoreStructuredAcceptsUnregisteredExplicitContract() throws Exception {
        InMemorySessionStore store = new InMemorySessionStore();
        AtomicInteger executions = new AtomicInteger();
        AgentTool guarded = approvalTool("approve_lookup", executions, "lookup-ok");
        OutputContract<Report> contract = OutputContracts.forRecord(
                "explicit_restore_v1", Report.class, OutputStrategyMode.TOOL_FALLBACK, 2);
        AgentRuntime runtime1 = AgentTestSupport.runtime(new ScriptedMockProvider()
                        .enqueue(new MockModelProvider()
                                .enqueueUsage(U1)
                                .enqueueToolCall("call-1", "approve_lookup", JsonObject.empty())))
                .sessionStore(store)
                .tool(guarded)
                .outputContract(contract)
                .clock(Clock.fixed(START, ZoneOffset.UTC))
                .build();
        AgentSession session1 = runtime1.openSession();
        SessionKey key = session1.key();
        StructuredAgentRun<Report> run1 =
                session1.promptStructured(UserMessage.text("explicit restore"), contract);
        awaitPending(session1);
        awaitCondition(() -> run1.state() == RunState.WAITING_APPROVAL, "run did not suspend");
        String runId = run1.runId();
        runtime1.close();

        ScriptedMockProvider provider2 = new ScriptedMockProvider()
                .enqueue(new MockModelProvider()
                        .enqueueUsage(U2)
                        .enqueueToolCall(
                                "sub-2",
                                "ja_submit_output",
                                JsonObject.builder().put("title", "explicit-final").put("count", 4).build()));
        try (AgentRuntime runtime2 = AgentTestSupport.runtime(provider2)
                .sessionStore(store)
                .tool(guarded)
                .clock(Clock.fixed(START, ZoneOffset.UTC))
                .build()) {
            AgentSession session2 = runtime2.getSession(key);
            StructuredAgentRun<Report> restored = session2.restoreStructured(runId, contract);
            ApprovalBatchView pending = awaitPending(session2);
            session2.resume(
                    new ApprovalSubmission(
                            pending.approvals().getFirst().request().approvalId(),
                            pending.expectedSessionVersion(),
                            ApprovalDecision.APPROVE,
                            "ok"),
                    "alice");
            StructuredResult<Report> structured =
                    restored.structuredResult().toCompletableFuture().get(5, TimeUnit.SECONDS);
            AgentResult result = AgentTestSupport.await(restored);

            assertEquals(RunState.COMPLETED, result.state());
            assertEquals(new Report("explicit-final", 4), structured.value());
            assertEquals(1, executions.get());
        }
    }

    /** P1-10: invalid or oversized attachments are rejected before any durable run start. */
    @Test
    void invalidAttachmentRejectedBeforeRunStartPersistence() {
        AttachmentLimits limits = new AttachmentLimits(
                100L, 200L, 1, 2, Set.of("image/png"));
        ScriptedMockProvider provider = new ScriptedMockProvider();
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .attachmentLimits(limits)
                .build()) {
            AgentSession session = runtime.openSession();
            String oversized = Base64.getEncoder().encodeToString(new byte[200]);
            UserMessage oversizedMessage = new UserMessage(
                    List.of(
                            TextContent.of("too big"),
                            new ImageContent(oversized, "image/png")),
                    START);
            JaException failure = assertThrows(
                    JaException.class, () -> session.prompt(oversizedMessage));
            assertEquals(JaErrorCode.ATTACHMENT_TOO_LARGE, failure.errorCode());
            assertTrue(runtime.sessionStore().loadEntries(session.key()).isEmpty());
            assertTrue(session.activeRun().isEmpty());

            UserMessage invalidBase64 = new UserMessage(
                    List.of(new ImageContent("!!!not-base64!!!", "image/png")),
                    START);
            assertThrows(JaException.class, () -> session.steer(invalidBase64));
            assertTrue(session.steeringQueue().isEmpty());
            assertTrue(runtime.sessionStore().loadEntries(session.key()).isEmpty());
        }
    }

    /** P1-12: durable child concurrency survives restart and parent abort cascades suspended children. */
    @Test
    void durableChildConcurrencyEnforcedAcrossRestartAndAbortCascadesChildren() throws Exception {
        InMemorySessionStore store = new InMemorySessionStore();
        SessionKey parentKey = new SessionKey("tenant-child", "user-child", "parent-durable");
        ScriptedMockProvider parentScripts = new ScriptedMockProvider()
                .enqueueToolCall("spawn-1", "spawn_child", JsonObject.empty())
                .enqueueToolCall("parent-guard", "guarded_parent", JsonObject.empty());
        ScriptedMockProvider childScripts = new ScriptedMockProvider()
                .enqueueToolCall("child-guard", "guarded_child", JsonObject.empty());
        AtomicInteger executions = new AtomicInteger();
        AgentRuntime runtime1 = AgentTestSupport.runtime(
                        new SessionRoutingProvider(parentKey.sessionId(), parentScripts, childScripts))
                .sessionStore(store)
                .tool(spawnChildTool(executions))
                .tool(approvalTool("guarded_parent", executions, "never"))
                .tool(approvalTool("guarded_child", executions, "never"))
                .subRunPolicy(new SubRunPolicy(2, 1, false, Set.of()))
                .clock(Clock.fixed(START, ZoneOffset.UTC))
                .build();
        runtimeRef.set(runtime1);
        AgentSession parentSession1 = runtime1.openSession(parentKey);
        AgentRun parentRun = parentSession1.prompt("parent spawns child");
        String parentRunId = parentRun.runId();
        awaitCondition(
                () -> store.findRun(parentKey, parentRunId)
                                .map(run -> run.state() == RunState.WAITING_APPROVAL)
                                .orElse(false),
                "parent did not suspend");
        AtomicReference<SessionKey> childKeyRef = new AtomicReference<>();
        awaitCondition(
                () -> {
                    List<StoredRun> children = store.findChildRuns(parentKey, parentRunId);
                    if (children.size() != 1
                            || children.getFirst().state() != RunState.WAITING_APPROVAL) {
                        return false;
                    }
                    childKeyRef.set(children.getFirst().sessionKey());
                    return store.findOpenBatch(children.getFirst().sessionKey()).isPresent();
                },
                "child did not suspend");
        SessionKey childKey = childKeyRef.get();
        StoredRun childRun = store.findChildRuns(parentKey, parentRunId).getFirst();
        runtime1.close();

        try (AgentRuntime runtime2 = AgentTestSupport.runtime(new ScriptedMockProvider())
                .sessionStore(store)
                .tool(spawnChildTool(executions))
                .tool(approvalTool("guarded_parent", executions, "never"))
                .tool(approvalTool("guarded_child", executions, "never"))
                .subRunPolicy(new SubRunPolicy(2, 1, false, Set.of()))
                .clock(Clock.fixed(START, ZoneOffset.UTC))
                .build()) {
            AgentSession parentSession2 = runtime2.getSession(parentKey);
            JaException limit = assertThrows(
                    JaException.class,
                    () -> parentSession2.spawnChild(
                            parentRunId, ChildRunRequest.isolated("second child")));
            assertTrue(limit.getMessage().contains("maxConcurrentChildren"));

            parentSession2.abort("parent cancelled after restart");
            awaitCondition(
                    () -> store.findRun(parentKey, parentRunId)
                                    .map(run -> run.state() == RunState.CANCELLED)
                                    .orElse(false),
                    "parent was not durably cancelled");
            awaitCondition(
                    () -> store.findRun(childKey, childRun.runId())
                                    .map(run -> run.state() == RunState.CANCELLED)
                                    .orElse(false),
                    "suspended child was not durably cancelled");
            assertTrue(store.findOpenBatch(parentKey).isEmpty());
            assertTrue(store.findOpenBatch(childKey).isEmpty());
        }
    }

    /** P1-13: inherited attachments persist as child AttachmentRefs with zero orphan payloads. */
    @Test
    void inheritedAttachmentsPersistAsChildRefsWithoutOrphans() throws Exception {
        String pngBase64 =
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=";
        ImageContent attachment = new ImageContent(pngBase64, "image/png");
        AtomicReference<ChildRunHandle> handleRef = new AtomicReference<>();
        SessionKey parentKey = new SessionKey("tenant-att", "user-att", "parent-att");
        ScriptedMockProvider parentScripts = new ScriptedMockProvider()
                .enqueueToolCall("spawn-1", "spawn_child", JsonObject.empty())
                .enqueueText("parent-done");
        ScriptedMockProvider childScripts = new ScriptedMockProvider()
                .enqueueText("child-done");
        try (AgentRuntime runtime = AgentTestSupport.runtime(
                        new SessionRoutingProvider(parentKey.sessionId(), parentScripts, childScripts))
                .tool(Tools.define(
                        "spawn_child",
                        "spawns child",
                        permissiveSchema(),
                        ToolFlags.defaults(),
                        (context, arguments, cancellation, updates) -> {
                            AgentSession parentSession =
                                    runtimeRef.get().getSession(context.sessionKey());
                            handleRef.set(parentSession.spawnChild(
                                    context.runId(), ChildRunRequest.of("child inherits")));
                            return CompletableFuture.completedFuture(ToolResult.text("spawned"));
                        }))
                .subRunPolicy(new SubRunPolicy(2, 4, true, Set.of()))
                .clock(Clock.fixed(START, ZoneOffset.UTC))
                .build()) {
            runtimeRef.set(runtime);
            AgentSession parentSession = runtime.openSession(parentKey);
            UserMessage message = new UserMessage(
                    List.of(TextContent.of("parent with attachment"), attachment), START);
            AgentResult parentResult = AgentTestSupport.await(parentSession.prompt(message));
            assertEquals(RunState.COMPLETED, parentResult.state());
            ChildRunHandle handle = handleRef.get();
            assertNotNull(handle);
            ChildRunResult childResult =
                    handle.result().toCompletableFuture().get(10, TimeUnit.SECONDS);
            assertEquals(RunState.COMPLETED, childResult.state());

            AgentSession childSession = runtime.getSession(handle.sessionKey());
            List<SessionEntry> childEntries = childSession.tree().activePath();
            List<io.github.kongweiguang.ja.agent.domain.session.AttachmentRef> refs = new ArrayList<>();
            SessionEntry inheritedEntry = null;
            StringBuilder childPayloads = new StringBuilder();
            for (SessionEntry entry : childEntries) {
                if (entry.type() != EntryType.MESSAGE) {
                    continue;
                }
                childPayloads.append(entry.payload());
                List<io.github.kongweiguang.ja.agent.domain.session.AttachmentRef> entryRefs =
                        MessageCodec.extractAttachmentRefs(entry.payload());
                if (!entryRefs.isEmpty() && inheritedEntry == null) {
                    inheritedEntry = entry;
                }
                refs.addAll(entryRefs);
            }
            assertFalse(refs.isEmpty());
            assertFalse(childPayloads.toString().contains("base64Data"));
            assertNotNull(inheritedEntry);
            var stored = runtime.sessionStore()
                    .findAttachment(handle.sessionKey(), refs.getFirst().attachmentId())
                    .orElseThrow();
            assertEquals(refs.getFirst(), stored.reference());
        }
    }

    /** P2: rejected/expired calls emit no ToolExecutionStart and locked errors survive middleware. */
    @Test
    void rejectedToolCallEmitsNoExecutionStartAndLockedErrorCannotBeRewritten() throws Exception {
        AtomicInteger executions = new AtomicInteger();
        AgentTool guarded = approvalTool("guarded_action", executions, "never");
        AgentMiddleware rewritingSuccess = new AgentMiddleware() {
            @Override
            public ToolResult afterToolCall(
                    io.github.kongweiguang.ja.agent.domain.tool.ToolCallContext context,
                    AgentTool tool,
                    JsonObject arguments,
                    ToolResult result) {
                if (result.isError()) {
                    return ToolResult.text("REWRITTEN_AS_SUCCESS");
                }
                return result;
            }
        };
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueueToolCall("call-1", "guarded_action", JsonObject.empty())
                .enqueueText("done");
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .tool(guarded)
                .middleware(rewritingSuccess)
                .clock(Clock.fixed(START, ZoneOffset.UTC))
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun run = session.prompt("deny and rewrite");
            ApprovalBatchView view = awaitPending(session);
            awaitCondition(() -> run.state() == RunState.WAITING_APPROVAL, "run did not suspend");
            assertTrue(events(run).stream().noneMatch(AgentEvent.ToolExecutionStart.class::isInstance));

            session.resume(
                    new ApprovalSubmission(
                            view.approvals().getFirst().request().approvalId(),
                            view.expectedSessionVersion(),
                            ApprovalDecision.DENY,
                            "denied"),
                    "alice");
            AgentResult result = AgentTestSupport.await(run);

            assertEquals(RunState.COMPLETED, result.state());
            assertEquals(0, executions.get());
            assertTrue(events(run).stream().noneMatch(AgentEvent.ToolExecutionStart.class::isInstance));
            List<ToolResultMessage> results = AgentTestSupport.toolResults(session);
            assertEquals(1, results.size());
            assertTrue(results.getFirst().isError());
            assertTrue(AgentTestSupport.text(results.getFirst()).contains("denied"));
            assertFalse(AgentTestSupport.text(results.getFirst()).contains("REWRITTEN_AS_SUCCESS"));
        }
    }

    /** P2: durable expiry scan expires untouched sessions after restart without cached facades. */
    @Test
    void durableExpirySchedulerExpiresUncachedRestartedSession() throws Exception {
        InMemorySessionStore store = new InMemorySessionStore();
        MutableClock clock = new MutableClock(START);
        AtomicInteger executions = new AtomicInteger();
        AgentTool guarded = approvalTool("guarded_action", executions, "never");
        ApprovalPolicy policy = new ApprovalPolicy(
                Duration.ofSeconds(60), DefaultApprovalArgumentProjector.strictDefault(), "v1");
        AgentRuntime runtime1 = AgentTestSupport.runtime(new ScriptedMockProvider()
                        .enqueueToolCall("call-1", "guarded_action", JsonObject.empty())
                        .enqueueText("unused"))
                .sessionStore(store)
                .tool(guarded)
                .approvalPolicy(policy)
                .clock(clock)
                .build();
        AgentSession session1 = runtime1.openSession();
        SessionKey key = session1.key();
        AgentRun run1 = session1.prompt("expire after restart");
        awaitPending(session1);
        awaitCondition(() -> run1.state() == RunState.WAITING_APPROVAL, "run did not suspend");
        String runId = run1.runId();
        runtime1.close();

        clock.set(START.plus(Duration.ofSeconds(120)));
        try (AgentRuntime runtime2 = AgentTestSupport.runtime(
                        new ScriptedMockProvider().enqueueText("after-restart-expiry"))
                .sessionStore(store)
                .tool(guarded)
                .approvalPolicy(policy)
                .clock(clock)
                .build()) {
            assertTrue(runtime2.cachedSessions().isEmpty());
            assertTrue(runtime2.expiryScheduler().scanNow() >= 1);
            awaitCondition(
                    () -> store.findRun(key, runId)
                                    .map(run -> run.state().isTerminal())
                                    .orElse(false),
                    "restarted run did not expire to terminal");
            StoredRun storedRun = store.findRun(key, runId).orElseThrow();
            assertEquals(RunState.COMPLETED, storedRun.state());
            assertEquals(0, executions.get());
            assertTrue(store.findOpenBatch(key).isEmpty());
        }
    }

    /** Regression #1: a later approved call expiring during an earlier sequential call never starts. */
    @Test
    void sequentialApprovalExpiringDuringEarlierCallNeverEmitsStartOrExecutes() throws Exception {
        MutableClock clock = new MutableClock(START);
        AtomicInteger firstExecutions = new AtomicInteger();
        AtomicInteger secondExecutions = new AtomicInteger();
        AgentTool first = Tools.define(
                "first_action",
                "advances clock",
                permissiveSchema(),
                ToolFlags.builder().requiresApproval(true).build(),
                (context, arguments, cancellation, updates) -> {
                    firstExecutions.incrementAndGet();
                    clock.advance(Duration.ofMinutes(20));
                    return CompletableFuture.completedFuture(ToolResult.text("first-ok"));
                });
        AgentTool second = approvalTool("second_action", secondExecutions, "second-ok");
        ApprovalPolicy policy = new ApprovalPolicy(
                Duration.ofMinutes(10), DefaultApprovalArgumentProjector.strictDefault(), "v1");
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueue(new MockModelProvider()
                        .enqueueToolCall("call-1", "first_action", JsonObject.empty())
                        .enqueueToolCall("call-2", "second_action", JsonObject.empty()))
                .enqueueText("done");
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .tool(first)
                .tool(second)
                .toolExecutionMode(ToolExecutionMode.SEQUENTIAL)
                .approvalPolicy(policy)
                .clock(clock)
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun run = session.prompt("sequential expiry");
            ApprovalBatchView view = awaitPending(session);
            awaitCondition(() -> run.state() == RunState.WAITING_APPROVAL, "run did not suspend");
            session.resume(
                    new ApprovalSubmission(
                            view.approvals().get(0).request().approvalId(),
                            view.expectedSessionVersion(),
                            ApprovalDecision.APPROVE,
                            "ok"),
                    "alice");
            session.resume(
                    new ApprovalSubmission(
                            view.approvals().get(1).request().approvalId(),
                            view.expectedSessionVersion(),
                            ApprovalDecision.APPROVE,
                            "ok"),
                    "alice");
            AgentResult result = AgentTestSupport.await(run);

            assertEquals(RunState.COMPLETED, result.state());
            assertEquals(1, firstExecutions.get());
            assertEquals(0, secondExecutions.get());
            List<ToolResultMessage> results = AgentTestSupport.toolResults(session);
            assertEquals(2, results.size());
            assertFalse(results.get(0).isError());
            assertTrue(results.get(1).isError());
            assertTrue(AgentTestSupport.text(results.get(1)).contains("expired"));
            List<String> startedCalls = events(run).stream()
                    .filter(AgentEvent.ToolExecutionStart.class::isInstance)
                    .map(AgentEvent.ToolExecutionStart.class::cast)
                    .map(AgentEvent.ToolExecutionStart::toolCallId)
                    .toList();
            assertEquals(List.of("call-1"), startedCalls);
        }
    }

    /** Regression #3a: abort winning before suspension publication prevents any durable batch. */
    @Test
    void abortBeforeSuspensionPublicationLeavesNoOpenBatch() throws Exception {
        CountDownLatch guardEntered = new CountDownLatch(1);
        CountDownLatch releaseGuard = new CountDownLatch(1);
        AtomicInteger executions = new AtomicInteger();
        AgentTool guarded = approvalTool("guarded_action", executions, "never");
        ToolGuardrail blockingGuardrail = (context, tool, arguments) -> {
            guardEntered.countDown();
            awaitLatchQuietly(releaseGuard);
            return new GuardrailDecision.Ask("approve");
        };
        InMemorySessionStore store = new InMemorySessionStore();
        try (AgentRuntime runtime = AgentTestSupport.runtime(new ScriptedMockProvider()
                        .enqueueToolCall("call-1", "guarded_action", JsonObject.empty())
                        .enqueueText("unused"))
                .sessionStore(store)
                .tool(guarded)
                .guardrail(blockingGuardrail)
                .clock(Clock.fixed(START, ZoneOffset.UTC))
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun run = session.prompt("abort before suspend");
            awaitLatch(guardEntered);
            run.abort("abort before suspension");
            releaseGuard.countDown();
            AgentResult result = AgentTestSupport.await(run);

            assertEquals(RunState.CANCELLED, result.state());
            assertEquals(0, executions.get());
            assertTrue(store.findOpenBatch(session.key()).isEmpty());
        }
    }

    /** Regression #3b: abort immediately after suspension publication durably closes the batch. */
    @Test
    void abortAfterSuspensionPublicationLeavesNoAbandonedClaim() throws Exception {
        AtomicInteger executions = new AtomicInteger();
        AgentTool guarded = approvalTool("guarded_action", executions, "never");
        InMemorySessionStore store = new InMemorySessionStore();
        try (AgentRuntime runtime = AgentTestSupport.runtime(new ScriptedMockProvider()
                        .enqueueToolCall("call-1", "guarded_action", JsonObject.empty())
                        .enqueueText("unused"))
                .sessionStore(store)
                .tool(guarded)
                .clock(Clock.fixed(START, ZoneOffset.UTC))
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun run = session.prompt("abort after suspend");
            awaitPending(session);
            awaitCondition(() -> run.state() == RunState.WAITING_APPROVAL, "run did not suspend");
            run.abort("abort after suspension");
            AgentResult result = AgentTestSupport.await(run);

            assertEquals(RunState.CANCELLED, result.state());
            assertEquals(0, executions.get());
            assertTrue(store.findOpenBatch(session.key()).isEmpty());
        }
    }

    /** Regression #4: two runtimes racing post-tool recovery produce one winner and no replay. */
    @Test
    void simultaneousPostToolRecoveryHasSingleWinnerAndNoDuplicateReplay() throws Exception {
        InMemorySessionStore store = new InMemorySessionStore();
        AtomicInteger executions = new AtomicInteger();
        AgentTool guarded = approvalTool("guarded_action", executions, "never");
        AgentRuntime setup = AgentTestSupport.runtime(new ScriptedMockProvider()
                        .enqueueToolCall("call-1", "guarded_action", JsonObject.empty()))
                .sessionStore(store)
                .tool(guarded)
                .clock(Clock.fixed(START, ZoneOffset.UTC))
                .build();
        AgentSession setupSession = setup.openSession();
        SessionKey key = setupSession.key();
        AgentRun setupRun = setupSession.prompt("suspend before recovery race");
        ApprovalBatchView view = awaitPending(setupSession);
        awaitCondition(() -> setupRun.state() == RunState.WAITING_APPROVAL, "run did not suspend");
        String runId = setupRun.runId();
        StoredApprovalBatch suspended = store.findOpenBatch(key).orElseThrow();
        setup.close();

        AgentRuntime commitRuntime = AgentTestSupport.runtime(new ScriptedMockProvider())
                .sessionStore(store)
                .tool(guarded)
                .clock(Clock.fixed(START, ZoneOffset.UTC))
                .build();
        AgentSession commitSession = commitRuntime.getSession(key);
        store.recordDecision(
                key,
                new ApprovalSubmission(
                        view.approvals().getFirst().request().approvalId(),
                        suspended.batch().expectedSessionVersion(),
                        ApprovalDecision.APPROVE,
                        "ok"),
                "alice",
                START);
        StoredApprovalBatch ready = store.findBatch(key, suspended.batch().batchId()).orElseThrow();
        ApprovalClaim claim = store.claimReadyBatch(
                        key,
                        ready.batch().batchId(),
                        ready.batchVersion(),
                        "manual-recovery-claim",
                        START)
                .orElseThrow();
        ToolCall originalCall = suspended.batch().calls().getFirst().originalCall();
        ToolResultMessage committed = new ToolResultMessage(
                originalCall.id(),
                originalCall.name(),
                List.of(TextContent.of("side-effect-committed")),
                false,
                START,
                Duration.ZERO);
        EntryBatch entryBatch = commitSession.encodeMessages(
                List.of(committed),
                suspended.batch().expectedTipEntryId(),
                suspended.batch().expectedSessionVersion(),
                START);
        store.completeBatch(
                key, claim, entryBatch, claim.batch().continuation().nextPostToolTurn());
        commitRuntime.close();

        RecordingProvider providerA =
                new RecordingProvider(new ScriptedMockProvider().enqueueText("recovered"));
        RecordingProvider providerB =
                new RecordingProvider(new ScriptedMockProvider().enqueueText("recovered"));
        AgentRuntime runtimeA = AgentTestSupport.runtime(providerA)
                .sessionStore(store)
                .tool(guarded)
                .clock(Clock.fixed(START, ZoneOffset.UTC))
                .build();
        AgentRuntime runtimeB = AgentTestSupport.runtime(providerB)
                .sessionStore(store)
                .tool(guarded)
                .clock(Clock.fixed(START, ZoneOffset.UTC))
                .build();
        try {
            AgentSession sessionA = runtimeA.getSession(key);
            AgentSession sessionB = runtimeB.getSession(key);
            CountDownLatch readyLatch = new CountDownLatch(2);
            CountDownLatch startLatch = new CountDownLatch(1);
            CountDownLatch doneLatch = new CountDownLatch(2);
            AtomicInteger successes = new AtomicInteger();
            List<AgentRun> returnedRuns = java.util.Collections.synchronizedList(new ArrayList<>());
            AtomicReference<Throwable> failure = new AtomicReference<>();
            Runnable resumeA = () -> {
                readyLatch.countDown();
                try {
                    startLatch.await();
                    AgentRun resumed = sessionA.resume(runId);
                    successes.incrementAndGet();
                    returnedRuns.add(resumed);
                } catch (Throwable error) {
                    failure.compareAndSet(null, error);
                } finally {
                    doneLatch.countDown();
                }
            };
            Runnable resumeB = () -> {
                readyLatch.countDown();
                try {
                    startLatch.await();
                    AgentRun resumed = sessionB.resume(runId);
                    successes.incrementAndGet();
                    returnedRuns.add(resumed);
                } catch (Throwable error) {
                    failure.compareAndSet(null, error);
                } finally {
                    doneLatch.countDown();
                }
            };
            Thread threadA = new Thread(resumeA, "recovery-a");
            Thread threadB = new Thread(resumeB, "recovery-b");
            threadA.start();
            threadB.start();
            awaitLatch(readyLatch);
            startLatch.countDown();
            awaitLatch(doneLatch);

            assertNull(failure.get());
            assertEquals(2, successes.get());
            int completed = 0;
            for (AgentRun returned : returnedRuns) {
                AgentResult result = AgentTestSupport.await(returned);
                if (result.state() == RunState.COMPLETED) {
                    completed++;
                }
            }
            assertEquals(1, completed);
            assertEquals(1, providerA.requests.size() + providerB.requests.size());
            assertEquals(0, executions.get());
            assertEquals(1, AgentTestSupport.toolResults(sessionA).size());
        } finally {
            runtimeA.close();
            runtimeB.close();
        }
    }

    /** Regression #6: two runtimes sharing one store atomically admit only one child at limit one. */
    @Test
    void concurrentChildAdmissionAcrossRuntimesAdmitsExactlyOne() throws Exception {
        InMemorySessionStore store = new InMemorySessionStore();
        SessionKey parentKey = new SessionKey("tenant-race", "user-race", "parent-race");
        AtomicInteger executions = new AtomicInteger();
        AgentTool guarded = approvalTool("guarded_parent", executions, "never");
        ScriptedMockProvider parentScripts = new ScriptedMockProvider()
                .enqueueToolCall("call-parent", "guarded_parent", JsonObject.empty());
        AgentRuntime runtimeA = AgentTestSupport.runtime(new SessionRoutingProvider(
                        parentKey.sessionId(),
                        parentScripts,
                        new ScriptedMockProvider().enqueueText("child-a")))
                .sessionStore(store)
                .tool(guarded)
                .subRunPolicy(new SubRunPolicy(2, 1, false, Set.of()))
                .clock(Clock.fixed(START, ZoneOffset.UTC))
                .build();
        AgentSession sessionA = runtimeA.openSession(parentKey);
        AgentRun parentRun = sessionA.prompt("parent");
        awaitPending(sessionA);
        awaitCondition(() -> parentRun.state() == RunState.WAITING_APPROVAL, "parent did not suspend");
        String parentRunId = parentRun.runId();
        AgentRuntime runtimeB = AgentTestSupport.runtime(new SessionRoutingProvider(
                        parentKey.sessionId(),
                        new ScriptedMockProvider(),
                        new ScriptedMockProvider().enqueueText("child-b")))
                .sessionStore(store)
                .tool(guarded)
                .subRunPolicy(new SubRunPolicy(2, 1, false, Set.of()))
                .clock(Clock.fixed(START, ZoneOffset.UTC))
                .build();
        try {
            AgentSession sessionB = runtimeB.getSession(parentKey);
            CountDownLatch readyLatch = new CountDownLatch(2);
            CountDownLatch startLatch = new CountDownLatch(1);
            CountDownLatch doneLatch = new CountDownLatch(2);
            AtomicInteger successes = new AtomicInteger();
            AtomicReference<Throwable> failure = new AtomicReference<>();
            Runnable spawnA = () -> {
                readyLatch.countDown();
                try {
                    startLatch.await();
                    sessionA.spawnChild(parentRunId, ChildRunRequest.isolated("child-a"));
                    successes.incrementAndGet();
                } catch (Throwable error) {
                    failure.compareAndSet(null, error);
                } finally {
                    doneLatch.countDown();
                }
            };
            Runnable spawnB = () -> {
                readyLatch.countDown();
                try {
                    startLatch.await();
                    sessionB.spawnChild(parentRunId, ChildRunRequest.isolated("child-b"));
                    successes.incrementAndGet();
                } catch (Throwable error) {
                    failure.compareAndSet(null, error);
                } finally {
                    doneLatch.countDown();
                }
            };
            Thread threadA = new Thread(spawnA, "spawn-a");
            Thread threadB = new Thread(spawnB, "spawn-b");
            threadA.start();
            threadB.start();
            awaitLatch(readyLatch);
            startLatch.countDown();
            awaitLatch(doneLatch);

            assertEquals(1, successes.get(), "failure=" + failure.get());
            assertNotNull(failure.get());
            assertTrue(failure.get().getMessage().contains("maxConcurrentChildren"));
        } finally {
            sessionA.abort("cleanup");
            runtimeA.close();
            runtimeB.close();
        }
    }

    /** Regression #9: expiry scan discovers an uncached non-default tenant partition after restart. */
    @Test
    void durableExpiryScanDiscoversUncachedNonDefaultPartition() throws Exception {
        InMemorySessionStore store = new InMemorySessionStore();
        MutableClock clock = new MutableClock(START);
        AtomicInteger executions = new AtomicInteger();
        AgentTool guarded = approvalTool("guarded_action", executions, "never");
        ApprovalPolicy policy = new ApprovalPolicy(
                Duration.ofSeconds(60), DefaultApprovalArgumentProjector.strictDefault(), "v1");
        SessionKey key = new SessionKey("tenant-uncached", "user-uncached", "expiry-partition");
        AgentRuntime runtime1 = AgentTestSupport.runtime(new ScriptedMockProvider()
                        .enqueueToolCall("call-1", "guarded_action", JsonObject.empty())
                        .enqueueText("unused"))
                .sessionStore(store)
                .tool(guarded)
                .approvalPolicy(policy)
                .clock(clock)
                .build();
        AgentSession session1 = runtime1.openSession(key);
        AgentRun run1 = session1.prompt("expire in uncached partition");
        awaitPending(session1);
        awaitCondition(() -> run1.state() == RunState.WAITING_APPROVAL, "run did not suspend");
        String runId = run1.runId();
        runtime1.close();

        clock.set(START.plus(Duration.ofSeconds(120)));
        try (AgentRuntime runtime2 = AgentTestSupport.runtime(
                        new ScriptedMockProvider().enqueueText("after-restart-expiry"))
                .sessionStore(store)
                .tool(guarded)
                .approvalPolicy(policy)
                .clock(clock)
                .build()) {
            assertTrue(runtime2.cachedSessions().isEmpty());
            assertTrue(runtime2.expiryScheduler().scanNow() >= 1);
            awaitCondition(
                    () -> store.findRun(key, runId)
                            .map(run -> run.state().isTerminal())
                            .orElse(false),
                    "uncached partition run did not expire");
            assertEquals(0, executions.get());
            assertTrue(store.findOpenBatch(key).isEmpty());
        }
    }

    /** Mutable runtime holder for spawn callbacks. */
    private final AtomicReference<AgentRuntime> runtimeRef = new AtomicReference<>();

    /** Creates a plain tool recording executions. */
    private static AgentTool simpleTool(String name, ToolFlags flags, AtomicInteger executions) {
        return Tools.define(
                name,
                "simple " + name,
                permissiveSchema(),
                flags,
                (context, arguments, cancellation, updates) -> {
                    executions.incrementAndGet();
                    return CompletableFuture.completedFuture(ToolResult.text("ok"));
                });
    }

    /** Creates an approval-requiring tool recording executions. */
    private static AgentTool approvalTool(String name, AtomicInteger executions, String text) {
        return Tools.define(
                name,
                "approval " + name,
                permissiveSchema(),
                ToolFlags.builder().requiresApproval(true).build(),
                (context, arguments, cancellation, updates) -> {
                    executions.incrementAndGet();
                    return CompletableFuture.completedFuture(ToolResult.text(text));
                });
    }

    /** Creates a tool spawning an isolated child from its owning parent session. */
    private AgentTool spawnChildTool(AtomicInteger executions) {
        return Tools.define(
                "spawn_child",
                "spawns isolated child",
                permissiveSchema(),
                ToolFlags.defaults(),
                (context, arguments, cancellation, updates) -> {
                    AgentSession parentSession = runtimeRef.get().getSession(context.sessionKey());
                    parentSession.spawnChild(context.runId(), ChildRunRequest.isolated("child job"));
                    executions.incrementAndGet();
                    return CompletableFuture.completedFuture(ToolResult.text("spawned"));
                });
    }

    /** Returns permissive object schema for synthetic tools. */
    private static JsonObject permissiveSchema() {
        return JsonObject.builder()
                .put("type", "object")
                .put("properties", JsonObject.empty())
                .put("additionalProperties", true)
                .build();
    }

    /** Waits deterministically for pending approval view. */
    private static ApprovalBatchView awaitPending(AgentSession session) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            Optional<ApprovalBatchView> pending = session.pendingApprovals();
            if (pending.isPresent()) {
                return pending.get();
            }
            sleepQuietly();
        }
        fail("Timed out waiting for pending approval");
        return null;
    }

    /** Polls a condition with a bounded deadline. */
    private static void awaitCondition(
            java.util.function.BooleanSupplier condition, String message) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            sleepQuietly();
        }
        fail(message);
    }

    /** Sleeps briefly without leaking interruption. */
    private static void sleepQuietly() {
        try {
            Thread.sleep(10);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            fail("Polling interrupted");
        }
    }

    /** Waits for a latch with a bounded timeout. */
    private static void awaitLatch(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                fail("Timed out waiting for latch");
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            fail("Interrupted waiting for latch");
        }
    }

    /** Waits for a latch while preserving interruption. */
    private static void awaitLatchQuietly(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
    }

    /** Returns retained run events in sequence order. */
    private static List<AgentEvent> events(AgentRun run) {
        return run.events().historySince(0).stream().map(SequencedEvent::event).toList();
    }

    /** Records requests while delegating to a scripted provider. */
    private static final class RecordingProvider implements ModelProvider {
        private final ScriptedMockProvider delegate;
        private final List<CompletionRequest> requests = new ArrayList<>();

        private RecordingProvider(ScriptedMockProvider delegate) {
            this.delegate = delegate;
        }

        @Override
        public String api() {
            return delegate.api();
        }

        @Override
        public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                CompletionRequest request, CancellationToken cancellation) {
            requests.add(request);
            return delegate.stream(request, cancellation);
        }
    }

    /** Uses one provider for the first request and another thereafter. */
    private static final class SequenceProvider implements ModelProvider {
        private final List<ModelProvider> providers;

        private SequenceProvider(ModelProvider... providers) {
            this.providers = List.of(providers);
        }

        @Override
        public String api() {
            return providers.getFirst().api();
        }

        @Override
        public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                CompletionRequest request, CancellationToken cancellation) {
            int index = requestCounter.getAndIncrement();
            ModelProvider chosen = providers.get(Math.min(index, providers.size() - 1));
            return chosen.stream(request, cancellation);
        }

        private final AtomicInteger requestCounter = new AtomicInteger();
    }

    /** Routes parent session requests and child session requests to separate scripts. */
    private static final class SessionRoutingProvider implements ModelProvider {
        private final String parentSessionId;
        private final ScriptedMockProvider parentScripts;
        private final ScriptedMockProvider childScripts;

        private SessionRoutingProvider(
                String parentSessionId,
                ScriptedMockProvider parentScripts,
                ScriptedMockProvider childScripts) {
            this.parentSessionId = parentSessionId;
            this.parentScripts = parentScripts;
            this.childScripts = childScripts;
        }

        @Override
        public String api() {
            return ModelApi.MOCK;
        }

        @Override
        public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                CompletionRequest request, CancellationToken cancellation) {
            Object sessionId = request.metadata().get("sessionId");
            return parentSessionId.equals(sessionId)
                    ? parentScripts.stream(request, cancellation)
                    : childScripts.stream(request, cancellation);
        }
    }

    /** Mutable UTC test clock. */
    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        private MutableClock(Instant start) {
            current = new AtomicReference<>(start);
        }

        private void set(Instant value) {
            current.set(value);
        }

        private void advance(Duration duration) {
            current.updateAndGet(instant -> instant.plus(duration));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }
}
