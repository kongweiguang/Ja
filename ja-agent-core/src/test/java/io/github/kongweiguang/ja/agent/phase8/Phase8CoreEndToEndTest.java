/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.phase8;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.kongweiguang.ja.agent.application.AgentRuntime;
import io.github.kongweiguang.ja.agent.application.AgentSession;
import io.github.kongweiguang.ja.agent.application.OutputContracts;
import io.github.kongweiguang.ja.agent.application.subrun.DelegateSubtaskTool;
import io.github.kongweiguang.ja.agent.application.subrun.GetSubtaskResultTool;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchView;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalDecision;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalPolicy;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalSubmission;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalView;
import io.github.kongweiguang.ja.agent.domain.approval.DefaultApprovalArgumentProjector;
import io.github.kongweiguang.ja.agent.domain.approval.FrozenCallDisposition;
import io.github.kongweiguang.ja.agent.domain.approval.FrozenToolCall;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.middleware.GuardrailDecision;
import io.github.kongweiguang.ja.agent.domain.output.OutputContract;
import io.github.kongweiguang.ja.agent.domain.output.OutputStrategyMode;
import io.github.kongweiguang.ja.agent.domain.output.StructuredAgentRun;
import io.github.kongweiguang.ja.agent.domain.output.StructuredResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.AttachmentRef;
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
import io.github.kongweiguang.ja.agent.domain.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.domain.tool.Tools;
import io.github.kongweiguang.ja.agent.infrastructure.store.JsonlSessionStore;
import io.github.kongweiguang.ja.agent.support.AgentTestSupport;
import io.github.kongweiguang.ja.agent.support.ScriptedMockProvider;
import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.ContentBlock;
import io.github.kongweiguang.ja.ai.domain.model.DocumentContent;
import io.github.kongweiguang.ja.ai.domain.model.ImageContent;
import io.github.kongweiguang.ja.ai.domain.model.MediaModality;
import io.github.kongweiguang.ja.ai.domain.model.ModelApi;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.ai.domain.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.domain.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.domain.stream.EventStream;
import io.github.kongweiguang.ja.ai.infrastructure.json.JacksonJsonCodec;
import io.github.kongweiguang.ja.ai.infrastructure.provider.MockModelProvider;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Wave 3 W3-06 Phase 8 cross-module end-to-end acceptance suite over the real runtime and durable
 * JSONL session store.
 *
 * <p>Covers normal completion, parallel business tools, approval suspension and resume, denial,
 * mixed multi-tool decisions with original-order persistence, the full structured + tool +
 * approval + correction + restart combination, sub-run approval cascade cancellation, attachment
 * durability across restart, and concurrent approval races.
 *
 * @author kongweiguang
 */
class Phase8CoreEndToEndTest {
    private static final Instant NOW = Instant.parse("2026-10-15T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final ApprovalPolicy POLICY = new ApprovalPolicy(
            Duration.ofHours(1),
            DefaultApprovalArgumentProjector.strictDefault(),
            "phase8-core-e2e");
    private static final JacksonJsonCodec JSON = new JacksonJsonCodec();

    /** Order analysis record used by the structured business integration scenario. */
    record OrderAnalysis(String orderId, String verdict, int riskScore, boolean refundApproved) {
    }

    /** Scenario 1: a plain prompt produces one completed assistant answer persisted as a run. */
    @Test
    void scenario1NormalPromptCompletes(@TempDir Path directory) throws Exception {
        Path root = directory.resolve("scenario1");
        ScriptedMockProvider provider = new ScriptedMockProvider().enqueueText("pong");
        try (AgentRuntime runtime = baseRuntime(provider, root).build()) {
            AgentSession session = runtime.openSession(SessionKey.of("s1"));
            AgentRun run = session.prompt("ping");
            AgentResult result = AgentTestSupport.await(run);

            assertEquals(RunState.COMPLETED, result.state());
            assertEquals("pong", result.finalMessage().text());
            assertEquals(1, result.turns());
            StoredRun stored = runtime.sessionStore().findRun(session.key(), run.runId()).orElseThrow();
            assertEquals(RunState.COMPLETED, stored.state());
            assertNotNull(stored.finalEntryId());
            assertTrue(session.pendingApprovals().isEmpty());
            assertTrue(session.activeRun().isEmpty());
        }
    }

    /** Scenario 2: parallel concurrency-safe business tools both execute and persist in call order. */
    @Test
    void scenario2ParallelBusinessToolsComplete(@TempDir Path directory) throws Exception {
        AtomicInteger firstExecutions = new AtomicInteger();
        AtomicInteger secondExecutions = new AtomicInteger();
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch secondStarted = new CountDownLatch(1);
        CountDownLatch allowFirst = new CountDownLatch(1);
        AgentTool first = Tools.define(
                "first_lookup",
                "lookup first business record",
                permissiveSchema(),
                ToolFlags.defaults(),
                (context, arguments, cancellation, updates) -> {
                    firstExecutions.incrementAndGet();
                    firstStarted.countDown();
                    awaitLatch(allowFirst);
                    return CompletableFuture.completedFuture(ToolResult.text("first-ok"));
                });
        AgentTool second = Tools.define(
                "second_lookup",
                "lookup second business record",
                permissiveSchema(),
                ToolFlags.defaults(),
                (context, arguments, cancellation, updates) -> {
                    secondExecutions.incrementAndGet();
                    secondStarted.countDown();
                    return CompletableFuture.completedFuture(ToolResult.text("second-ok"));
                });
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueue(new MockModelProvider()
                        .enqueueToolCall("call-1", "first_lookup", JsonObject.empty())
                        .enqueueToolCall("call-2", "second_lookup", JsonObject.empty()))
                .enqueueText("parallel-complete");
        try (AgentRuntime runtime = baseRuntime(provider, directory.resolve("scenario2"))
                .tool(first)
                .tool(second)
                .build()) {
            AgentSession session = runtime.openSession(SessionKey.of("s2"));
            AgentRun run = session.prompt("run both lookups");
            try {
                assertTrue(firstStarted.await(5, TimeUnit.SECONDS), "first tool did not start");
                assertTrue(
                        secondStarted.await(5, TimeUnit.SECONDS),
                        "second tool did not start while first tool was still running");
            } finally {
                allowFirst.countDown();
            }
            AgentResult result = AgentTestSupport.await(run);

            assertEquals(RunState.COMPLETED, result.state());
            assertEquals("parallel-complete", result.finalMessage().text());
            assertEquals(1, firstExecutions.get());
            assertEquals(1, secondExecutions.get());
            List<ToolResultMessage> toolResults = toolResults(session);
            assertEquals(
                    List.of("call-1", "call-2"),
                    toolResults.stream().map(ToolResultMessage::toolCallId).toList());
            assertEquals(
                    List.of("first-ok", "second-ok"),
                    toolResults.stream().map(AgentTestSupport::text).toList());
            assertTrue(toolResults.stream().noneMatch(ToolResultMessage::isError));
        }
    }

    /** Scenario 3: requiresApproval + Guardrail Ask suspends, frees the slot, then resumes same run. */
    @Test
    void scenario3ApprovalSuspendsReleasesSlotAndResumesSameRun(@TempDir Path directory) throws Exception {
        AtomicInteger executions = new AtomicInteger();
        AgentTool refund = approvalTool("refund_order", executions);
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueueToolCall(
                        "call-1",
                        "refund_order",
                        JsonObject.builder().put("orderId", "O-3").build())
                .enqueueText("approved-done");
        try (AgentRuntime runtime = baseRuntime(provider, directory.resolve("scenario3"))
                .tool(refund)
                .guardrail((context, tool, arguments) -> tool.definition().name().equals("refund_order")
                        ? new GuardrailDecision.Ask("human confirmation required")
                        : new GuardrailDecision.Allow())
                .build()) {
            AgentSession session = runtime.openSession(SessionKey.of("s3"));
            AgentRun run = session.prompt("refund order O-3");
            ApprovalBatchView view = awaitPending(session);
            awaitCondition(
                    () -> run.state() == RunState.WAITING_APPROVAL && session.activeRun().isEmpty(),
                    5_000,
                    "run did not enter WAITING_APPROVAL and release its execution slot");

            assertEquals(0, executions.get());
            assertEquals(1, view.approvals().size());
            assertEquals("refund_order", view.approvals().getFirst().request().toolName());
            assertFalse(run.result().toCompletableFuture().isDone());

            long started = System.nanoTime();
            session.waitForIdle();
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            assertTrue(elapsedMillis < 1_000, "waitForIdle must return immediately while suspended");

            AgentRun resumed = session.resume(
                    new ApprovalSubmission(
                            view.approvals().getFirst().request().approvalId(),
                            view.expectedSessionVersion(),
                            ApprovalDecision.APPROVE,
                            "looks good"),
                    "alice");
            assertEquals(run.runId(), resumed.runId());
            assertSame(run, resumed);
            AgentResult result = AgentTestSupport.await(resumed);

            assertEquals(RunState.COMPLETED, result.state());
            assertEquals("approved-done", result.finalMessage().text());
            assertEquals(1, executions.get());
            assertTrue(session.pendingApprovals().isEmpty());
            assertTrue(session.activeRun().isEmpty());
            List<ToolResultMessage> toolResults = toolResults(session);
            assertEquals(1, toolResults.size());
            assertEquals("call-1", toolResults.getFirst().toolCallId());
            assertFalse(toolResults.getFirst().isError());
            assertEquals("refund_order-ok", AgentTestSupport.text(toolResults.getFirst()));
        }
    }

    /** Scenario 4: a denied approval feeds an explicit error tool result and executes zero side effects. */
    @Test
    void scenario4DeniedApprovalContinuesWithErrorAndZeroSideEffects(@TempDir Path directory) throws Exception {
        AtomicInteger executions = new AtomicInteger();
        AgentTool refund = approvalTool("refund_order", executions);
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueueToolCall(
                        "call-1",
                        "refund_order",
                        JsonObject.builder().put("orderId", "O-4").build())
                .enqueueText("after-denial");
        try (AgentRuntime runtime = baseRuntime(provider, directory.resolve("scenario4"))
                .tool(refund)
                .build()) {
            AgentSession session = runtime.openSession(SessionKey.of("s4"));
            AgentRun run = session.prompt("deny refund O-4");
            ApprovalBatchView view = awaitPending(session);
            awaitWaiting(run);

            session.resume(
                    new ApprovalSubmission(
                            view.approvals().getFirst().request().approvalId(),
                            view.expectedSessionVersion(),
                            ApprovalDecision.DENY,
                            "not allowed"),
                    "alice");
            AgentResult result = AgentTestSupport.await(run);

            assertEquals(RunState.COMPLETED, result.state());
            assertEquals("after-denial", result.finalMessage().text());
            assertEquals(0, executions.get());
            List<ToolResultMessage> toolResults = toolResults(session);
            assertEquals(1, toolResults.size());
            assertEquals("call-1", toolResults.getFirst().toolCallId());
            assertTrue(toolResults.getFirst().isError());
            assertTrue(AgentTestSupport.text(toolResults.getFirst()).contains("denied"));
            assertTrue(AgentTestSupport.text(toolResults.getFirst()).contains("not allowed"));
            assertTrue(session.pendingApprovals().isEmpty());
            StoredRun stored = runtime.sessionStore().findRun(session.key(), run.runId()).orElseThrow();
            assertEquals(RunState.COMPLETED, stored.state());
        }
    }

    /** Scenario 5: a frozen mixed batch waits for every decision and persists all results in order. */
    @Test
    void scenario5MixedBatchDecisionFreezesAllCallsAndPreservesOriginalOrder(@TempDir Path directory)
            throws Exception {
        AtomicInteger readExecutions = new AtomicInteger();
        AtomicInteger refundExecutions = new AtomicInteger();
        AtomicInteger inventoryExecutions = new AtomicInteger();
        AtomicInteger deleteExecutions = new AtomicInteger();
        AgentTool readOrder = countingTool("read_order", readExecutions);
        AgentTool refundOrder = approvalTool("refund_order", refundExecutions);
        AgentTool queryInventory = countingTool("query_inventory", inventoryExecutions);
        AgentTool deleteInvoice = approvalTool("delete_invoice", deleteExecutions);
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueue(new MockModelProvider()
                        .enqueueToolCall(
                                "call-0",
                                "read_order",
                                JsonObject.builder().put("orderId", "O-5").build())
                        .enqueueToolCall(
                                "call-1",
                                "refund_order",
                                JsonObject.builder().put("orderId", "O-5").build())
                        .enqueueToolCall(
                                "call-2",
                                "query_inventory",
                                JsonObject.builder().put("sku", "SKU-5").build())
                        .enqueueToolCall(
                                "call-3",
                                "delete_invoice",
                                JsonObject.builder().put("invoiceId", "I-5").build())
                        .enqueueToolCall("call-4", "unknown_tool", JsonObject.empty()))
                .enqueueText("mixed-complete");
        try (AgentRuntime runtime = baseRuntime(provider, directory.resolve("scenario5"))
                .tool(readOrder)
                .tool(refundOrder)
                .tool(queryInventory)
                .tool(deleteInvoice)
                .guardrail((context, tool, arguments) -> switch (tool.definition().name()) {
                    case "refund_order", "delete_invoice" ->
                            new GuardrailDecision.Ask("Approve " + tool.definition().name());
                    default -> new GuardrailDecision.Allow();
                })
                .build()) {
            AgentSession session = runtime.openSession(SessionKey.of("s5"));
            AgentRun run = session.prompt("run mixed batch");
            ApprovalBatchView view = awaitPending(session);
            awaitWaiting(run);

            StoredApprovalBatch frozen = runtime.sessionStore().findOpenBatch(session.key()).orElseThrow();
            assertEquals(
                    List.of(
                            FrozenCallDisposition.ALLOW,
                            FrozenCallDisposition.REQUIRE_APPROVAL,
                            FrozenCallDisposition.ALLOW,
                            FrozenCallDisposition.REQUIRE_APPROVAL,
                            FrozenCallDisposition.IMMEDIATE_ERROR),
                    frozen.batch().calls().stream().map(FrozenToolCall::disposition).toList());
            assertEquals(0, readExecutions.get());
            assertEquals(0, refundExecutions.get());
            assertEquals(0, inventoryExecutions.get());
            assertEquals(0, deleteExecutions.get());
            assertEquals(2, view.approvals().size());
            String refundApprovalId = approvalIdFor(view, "refund_order");
            String deleteApprovalId = approvalIdFor(view, "delete_invoice");

            AgentRun firstResume = session.resume(
                    new ApprovalSubmission(
                            refundApprovalId,
                            view.expectedSessionVersion(),
                            ApprovalDecision.APPROVE,
                            "approve refund"),
                    "alice");
            assertEquals(run.runId(), firstResume.runId());
            assertEquals(RunState.WAITING_APPROVAL, run.state());
            assertEquals(0, readExecutions.get());
            assertEquals(0, refundExecutions.get());
            assertEquals(0, inventoryExecutions.get());
            assertEquals(0, deleteExecutions.get());
            ApprovalBatchView afterFirst = session.pendingApprovals().orElseThrow();
            assertEquals(ApprovalStatus.APPROVED, approvalFor(afterFirst, "refund_order").status());
            assertEquals(ApprovalStatus.PENDING, approvalFor(afterFirst, "delete_invoice").status());

            session.resume(
                    new ApprovalSubmission(
                            deleteApprovalId,
                            view.expectedSessionVersion(),
                            ApprovalDecision.DENY,
                            "deny delete"),
                    "bob");
            AgentResult result = AgentTestSupport.await(run);

            assertEquals(RunState.COMPLETED, result.state());
            assertEquals("mixed-complete", result.finalMessage().text());
            assertEquals(1, readExecutions.get());
            assertEquals(1, refundExecutions.get());
            assertEquals(1, inventoryExecutions.get());
            assertEquals(0, deleteExecutions.get());
            List<ToolResultMessage> toolResults = toolResults(session);
            assertEquals(5, toolResults.size());
            assertEquals(
                    List.of("call-0", "call-1", "call-2", "call-3", "call-4"),
                    toolResults.stream().map(ToolResultMessage::toolCallId).toList());
            assertEquals(
                    List.of(false, false, false, true, true),
                    toolResults.stream().map(ToolResultMessage::isError).toList());
            assertEquals("read_order-ok", AgentTestSupport.text(toolResults.get(0)));
            assertEquals("refund_order-ok", AgentTestSupport.text(toolResults.get(1)));
            assertEquals("query_inventory-ok", AgentTestSupport.text(toolResults.get(2)));
            assertTrue(AgentTestSupport.text(toolResults.get(3)).contains("deny delete"));
            assertTrue(AgentTestSupport.text(toolResults.get(4)).contains("Unknown tool: unknown_tool"));
            assertEquals(
                    RunState.COMPLETED,
                    runtime.sessionStore().findRun(session.key(), run.runId()).orElseThrow().state());
        }
    }

    /** Scenario 6: structured attachment run suspends for approval, restarts, corrects, and returns a Record. */
    @Test
    void scenario6StructuredBusinessApprovalCorrectionAcrossJsonlRestart(@TempDir Path directory)
            throws Exception {
        Path root = directory.resolve("scenario6");
        SessionKey key = SessionKey.of("s6");
        AtomicInteger lookupExecutions = new AtomicInteger();
        AtomicInteger refundExecutions = new AtomicInteger();
        OutputContract<OrderAnalysis> contract =
                OutputContracts.forRecord("order_analysis_v1", OrderAnalysis.class);
        byte[] png = pngBytes();
        String pngBase64 = Base64.getEncoder().encodeToString(png);
        UserMessage promptMessage = new UserMessage(
                List.of(
                        TextContent.of("Analyze order O-42 using the attached screenshot"),
                        new ImageContent(pngBase64, "image/png")),
                NOW);
        String badMarker = "BAD_CANDIDATE";
        String badJson = "{\"orderId\":\"O-42\",\"verdict\":\"" + badMarker
                + "\",\"riskScore\":\"high\",\"refundApproved\":true}";
        String goodJson =
                "{\"orderId\":\"O-42\",\"verdict\":\"refund-partial\",\"riskScore\":73,\"refundApproved\":true}";

        String runId;
        String approvalId;
        long expectedSessionVersion;
        ScriptedMockProvider firstProvider = new ScriptedMockProvider()
                .enqueue(new MockModelProvider()
                        .enqueueToolCall(
                                "call-lookup",
                                "lookup_order",
                                JsonObject.builder().put("orderId", "O-42").build())
                        .enqueueToolCall(
                                "call-refund",
                                "refund_order",
                                JsonObject.builder().put("orderId", "O-42").build()));
        try (AgentRuntime runtime1 = baseRuntime(firstProvider, root)
                .tool(countingTool("lookup_order", lookupExecutions))
                .tool(approvalTool("refund_order", refundExecutions))
                .outputContract(contract)
                .build()) {
            AgentSession session1 = runtime1.openSession(key);
            StructuredAgentRun<OrderAnalysis> run1 =
                    session1.promptStructured(promptMessage, contract);
            runId = run1.runId();
            ApprovalBatchView view = awaitPending(session1);
            awaitWaiting(run1);
            approvalId = view.approvals().getFirst().request().approvalId();
            expectedSessionVersion = view.expectedSessionVersion();
            assertEquals("refund_order", view.approvals().getFirst().request().toolName());
            assertEquals(0, lookupExecutions.get());
            assertEquals(0, refundExecutions.get());

            JsonlSessionStore inspector = new JsonlSessionStore(root);
            StoredApprovalBatch suspended = inspector.findOpenBatch(key).orElseThrow();
            assertEquals(contract.id(), suspended.batch().continuation().outputContractId());
            assertEquals(
                    contract.fingerprint(),
                    suspended.batch().continuation().outputContractFingerprint());
            List<AttachmentRef> refs = attachmentRefs(inspector, key);
            assertEquals(1, refs.size());
            assertEquals(MediaModality.IMAGE, refs.getFirst().modality());
            assertArrayEquals(
                    png,
                    inspector.findAttachment(key, refs.getFirst().attachmentId())
                            .orElseThrow()
                            .content());
            String persistedPayloads = inspector.loadEntries(key).stream()
                    .map(entry -> entry.payload().toString())
                    .reduce("", String::concat);
            assertFalse(persistedPayloads.contains(pngBase64));
        }
        JsonlSessionStore afterClose = new JsonlSessionStore(root);
        assertEquals(
                ApprovalBatchStatus.WAITING,
                afterClose.findOpenBatch(key).orElseThrow().state());

        ScriptedMockProvider secondProvider = new ScriptedMockProvider()
                .enqueueText(badJson)
                .enqueueText(goodJson);
        try (AgentRuntime runtime2 = baseRuntime(secondProvider, root)
                .tool(countingTool("lookup_order", lookupExecutions))
                .tool(approvalTool("refund_order", refundExecutions))
                .outputContract(contract)
                .build()) {
            AgentSession session2 = runtime2.openSession(key);
            ApprovalBatchView recovered = session2.pendingApprovals().orElseThrow();
            assertEquals(approvalId, recovered.approvals().getFirst().request().approvalId());
            StructuredAgentRun<OrderAnalysis> restored =
                    session2.restoreStructured(runId, contract);
            assertEquals(RunState.WAITING_APPROVAL, restored.state());
            AgentRun resumed = session2.resume(
                    new ApprovalSubmission(
                            approvalId,
                            expectedSessionVersion,
                            ApprovalDecision.APPROVE,
                            "approved after restart"),
                    "alice");
            assertEquals(runId, resumed.runId());
            AgentResult result = AgentTestSupport.await(restored);
            StructuredResult<OrderAnalysis> structured = restored
                    .structuredResult()
                    .toCompletableFuture()
                    .get(10, TimeUnit.SECONDS);

            assertEquals(RunState.COMPLETED, result.state());
            assertEquals(new OrderAnalysis("O-42", "refund-partial", 73, true), structured.value());
            assertEquals(1, structured.correctionAttempts());
            assertEquals(OutputStrategyMode.NATIVE_JSON_SCHEMA, structured.strategyUsed());
            assertEquals(3, result.turns());
            assertEquals(1, lookupExecutions.get());
            assertEquals(1, refundExecutions.get());
            List<ToolResultMessage> toolResults = toolResults(session2);
            assertEquals(
                    List.of("call-lookup", "call-refund"),
                    toolResults.stream().map(ToolResultMessage::toolCallId).toList());
            assertTrue(toolResults.stream().noneMatch(ToolResultMessage::isError));

            List<AgentEvent> events = events(restored);
            assertEquals(
                    1,
                    events.stream()
                            .filter(AgentEvent.OutputCorrectionRequested.class::isInstance)
                            .count());
            assertFalse(events.stream().anyMatch(event -> event.toString().contains(badMarker)));
            String historyPayloads = session2.tree().allEntries().stream()
                    .map(entry -> entry.payload().toString())
                    .reduce("", String::concat);
            assertFalse(historyPayloads.contains(badMarker));

            StoredRun stored = runtime2.sessionStore().findRun(key, runId).orElseThrow();
            assertEquals(RunState.COMPLETED, stored.state());
            assertEquals(contract.id(), stored.outputContractId());
            assertEquals(contract.fingerprint(), stored.outputContractFingerprint());
        }
    }

    /** Scenario 7: parent abort cascades cancellation into waiting children and closes tool results. */
    @Test
    void scenario7SubRunApprovalCascadeCancellationClosesChildBatches(@TempDir Path directory)
            throws Exception {
        Path root = directory.resolve("scenario7");
        SessionKey parentKey = SessionKey.of("parent-cascade");
        AtomicInteger askExecutions = new AtomicInteger();
        AtomicRuntimeHolder runtimeHolder = new AtomicRuntimeHolder();
        AtomicReference<ChildRunHandle> spawnedHandle = new AtomicReference<>();
        CascadeRoutingProvider provider = new CascadeRoutingProvider(parentKey.sessionId());
        AgentTool spawnChild = Tools.define(
                "spawn_child",
                "spawns one isolated child run",
                permissiveSchema(),
                ToolFlags.defaults(),
                (context, arguments, cancellation, updates) -> {
                    AgentSession parent = runtimeHolder.runtime.get().getSession(context.sessionKey());
                    ChildRunHandle handle = parent.spawnChild(
                            context.runId(), ChildRunRequest.isolated("child-via-spawn"));
                    spawnedHandle.set(handle);
                    return CompletableFuture.completedFuture(
                            ToolResult.text("spawned:" + handle.sessionKey().sessionId()));
                });
        AgentTool askTool = Tools.define(
                "ask_tool",
                "guarded tool that requires approval",
                permissiveSchema(),
                ToolFlags.defaults(),
                (context, arguments, cancellation, updates) -> {
                    askExecutions.incrementAndGet();
                    return CompletableFuture.completedFuture(ToolResult.text("must-not-run"));
                });
        try (AgentRuntime runtime = baseRuntime(provider, root)
                .enableSubtaskTool(true)
                .subRunPolicy(new SubRunPolicy(2, 4, false, Set.of()))
                .guardrail((context, tool, arguments) -> tool.definition().name().equals("ask_tool")
                        ? new GuardrailDecision.Ask("child needs human approval")
                        : new GuardrailDecision.Allow())
                .tool(spawnChild)
                .tool(askTool)
                .build()) {
            runtimeHolder.runtime.set(runtime);
            AgentSession parentSession = runtime.openSession(parentKey);
            AgentRun parentRun = parentSession.prompt("parent cascade input");

            awaitCondition(() -> spawnedHandle.get() != null, 10_000, "spawned child handle");
            awaitCondition(
                    () -> provider.delegatedSessionId != null && provider.delegatedRunId != null,
                    10_000,
                    "delegate_subtask child identity");
            awaitCondition(
                    () -> toolResults(parentSession).stream()
                            .anyMatch(result ->
                                    result.toolName().equals(GetSubtaskResultTool.TOOL_NAME)),
                    10_000,
                    "get_subtask_result persisted in parent history");

            ChildRunHandle child1 = spawnedHandle.get();
            SessionKey child1Key = child1.sessionKey();
            AgentSession child1Session = runtime.getSession(child1Key);
            SessionKey child2Key = new SessionKey(
                    parentKey.tenantId(), parentKey.userId(), provider.delegatedSessionId);
            String child2RunId = provider.delegatedRunId;
            AgentSession child2Session = runtime.getSession(child2Key);

            awaitCondition(
                    () -> child1.run().state() == RunState.WAITING_APPROVAL
                            && child1Session.pendingApprovals().isPresent()
                            && runtime.sessionStore()
                                    .findRun(child2Key, child2RunId)
                                    .map(stored -> stored.state() == RunState.WAITING_APPROVAL)
                                    .orElse(false)
                            && child2Session.pendingApprovals().isPresent(),
                    10_000,
                    "both children waiting for approval");
            assertFalse(parentRun.state().isTerminal(), "parent must still be active before abort");
            AgentRun child2Live = child2Session.findRun(child2RunId).orElseThrow();
            assertEquals(RunState.WAITING_APPROVAL, child2Live.state());
            CompletableFuture<AgentResult> child2Future =
                    child2Live.result().toCompletableFuture();

            parentSession.abort("parent cancel while children wait");
            AgentResult parentResult = AgentTestSupport.await(parentRun);
            ChildRunResult child1Result =
                    child1.result().toCompletableFuture().get(10, TimeUnit.SECONDS);
            AgentResult child2Result = child2Future.get(10, TimeUnit.SECONDS);

            assertEquals(RunState.CANCELLED, parentResult.state());
            assertEquals(RunState.CANCELLED, child1Result.state());
            assertEquals(RunState.CANCELLED, child2Result.state());
            assertEquals(0, askExecutions.get());
            assertTrue(child1Session.pendingApprovals().isEmpty());
            assertTrue(child2Session.pendingApprovals().isEmpty());
            assertTrue(runtime.sessionStore().findOpenBatch(child1Key).isEmpty());
            assertTrue(runtime.sessionStore().findOpenBatch(child2Key).isEmpty());
            assertEquals(
                    RunState.CANCELLED,
                    runtime.sessionStore()
                            .findRun(child1Key, child1Result.childRunId())
                            .orElseThrow()
                            .state());
            assertEquals(
                    RunState.CANCELLED,
                    runtime.sessionStore()
                            .findRun(child2Key, child2RunId)
                            .orElseThrow()
                            .state());

            assertClosedCancellationResult(child1Session);
            assertClosedCancellationResult(child2Session);

            ToolResultMessage delegateResult = toolResults(parentSession).stream()
                    .filter(result -> result.toolName().equals(DelegateSubtaskTool.TOOL_NAME))
                    .findFirst()
                    .orElseThrow();
            assertFalse(delegateResult.isError());
            JsonObject delegatePayload = JSON.parseObject(AgentTestSupport.text(delegateResult));
            assertEquals(provider.delegatedSessionId, delegatePayload.getString("childSessionId"));
            assertEquals(provider.delegatedRunId, delegatePayload.getString("childRunId"));
            ToolResultMessage lookupResult = toolResults(parentSession).stream()
                    .filter(result -> result.toolName().equals(GetSubtaskResultTool.TOOL_NAME))
                    .findFirst()
                    .orElseThrow();
            assertFalse(lookupResult.isError());
            JsonObject lookupPayload = JSON.parseObject(AgentTestSupport.text(lookupResult));
            assertEquals(provider.delegatedSessionId, lookupPayload.getString("childSessionId"));
            assertEquals(provider.delegatedRunId, lookupPayload.getString("childRunId"));
            assertNotNull(lookupPayload.getString("state"));
        }
    }

    /** Scenario 8: persisted PNG and PDF survive approval, runtime restart, and materialization on resume. */
    @Test
    void scenario8AttachmentApprovalRestartResumeReceivesMaterializedAttachments(@TempDir Path directory)
            throws Exception {
        Path root = directory.resolve("scenario8");
        SessionKey key = SessionKey.of("s8");
        byte[] png = pngBytes();
        byte[] pdf = pdfBytes();
        String pngBase64 = Base64.getEncoder().encodeToString(png);
        String pdfBase64 = Base64.getEncoder().encodeToString(pdf);
        UserMessage message = new UserMessage(
                List.of(
                        TextContent.of("Check the receipt PDF and anomaly screenshot"),
                        new ImageContent(pngBase64, "image/png"),
                        new DocumentContent(pdfBase64, "application/pdf", "receipt.pdf")),
                NOW);
        AtomicInteger executions = new AtomicInteger();
        ScriptedMockProvider firstProvider = new ScriptedMockProvider()
                .enqueueToolCall(
                        "call-refund",
                        "refund_order",
                        JsonObject.builder().put("orderId", "O-8").build());
        String runId;
        String approvalId;
        long expectedSessionVersion;
        try (AgentRuntime runtime1 = baseRuntime(firstProvider, root)
                .tool(approvalTool("refund_order", executions))
                .build()) {
            AgentSession session1 = runtime1.openSession(key);
            AgentRun run1 = session1.prompt(message);
            runId = run1.runId();
            ApprovalBatchView view = awaitPending(session1);
            awaitWaiting(run1);
            approvalId = view.approvals().getFirst().request().approvalId();
            expectedSessionVersion = view.expectedSessionVersion();
            assertEquals(0, executions.get());

            JsonlSessionStore inspector = new JsonlSessionStore(root);
            List<AttachmentRef> refs = attachmentRefs(inspector, key);
            assertEquals(2, refs.size());
            assertEquals(MediaModality.IMAGE, refs.get(0).modality());
            assertEquals("image/png", refs.get(0).mimeType());
            assertEquals(MediaModality.PDF, refs.get(1).modality());
            assertEquals("application/pdf", refs.get(1).mimeType());
            assertEquals("receipt.pdf", refs.get(1).fileName());
            assertArrayEquals(
                    png,
                    inspector.findAttachment(key, refs.get(0).attachmentId())
                            .orElseThrow()
                            .content());
            assertArrayEquals(
                    pdf,
                    inspector.findAttachment(key, refs.get(1).attachmentId())
                            .orElseThrow()
                            .content());
            String persistedPayloads = inspector.loadEntries(key).stream()
                    .map(entry -> entry.payload().toString())
                    .reduce("", String::concat);
            assertFalse(persistedPayloads.contains(pngBase64));
            assertFalse(persistedPayloads.contains(pdfBase64));
            try (var paths = Files.walk(root)) {
                long binaries = paths.filter(Files::isRegularFile)
                        .filter(path -> path.getFileName().toString().endsWith(".bin"))
                        .count();
                assertEquals(2L, binaries, "JSONL store must persist two binary attachment files");
            }
        }
        JsonlSessionStore afterClose = new JsonlSessionStore(root);
        assertEquals(
                ApprovalBatchStatus.WAITING,
                afterClose.findOpenBatch(key).orElseThrow().state());

        CapturingProvider secondProvider = new CapturingProvider(
                new ScriptedMockProvider().enqueueText("attachments-resumed-done"));
        try (AgentRuntime runtime2 = baseRuntime(secondProvider, root)
                .tool(approvalTool("refund_order", executions))
                .build()) {
            AgentSession session2 = runtime2.openSession(key);
            ApprovalBatchView recovered = session2.pendingApprovals().orElseThrow();
            assertEquals(approvalId, recovered.approvals().getFirst().request().approvalId());
            AgentRun resumed = session2.resume(
                    new ApprovalSubmission(
                            approvalId,
                            expectedSessionVersion,
                            ApprovalDecision.APPROVE,
                            "approved"),
                    "alice");
            assertEquals(runId, resumed.runId());
            AgentResult result = AgentTestSupport.await(resumed);

            assertEquals(RunState.COMPLETED, result.state());
            assertEquals("attachments-resumed-done", result.finalMessage().text());
            assertEquals(1, executions.get());
            assertEquals(1, secondProvider.requests().size());
            UserMessage materialized = secondProvider.requests().getFirst().messages().stream()
                    .filter(UserMessage.class::isInstance)
                    .map(UserMessage.class::cast)
                    .filter(user -> user.content().stream().anyMatch(ImageContent.class::isInstance))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("Materialized user message missing after restart"));
            assertTrue(materialized.content().stream().anyMatch(block ->
                    block instanceof ImageContent image
                            && image.base64Data().equals(pngBase64)
                            && image.mimeType().equals("image/png")));
            assertTrue(materialized.content().stream().anyMatch(block ->
                    block instanceof DocumentContent document
                            && document.base64Data().equals(pdfBase64)
                            && document.mimeType().equals("application/pdf")
                            && document.fileName().equals("receipt.pdf")));
            List<ToolResultMessage> results = toolResults(session2);
            assertEquals(1, results.size());
            assertEquals("call-refund", results.getFirst().toolCallId());
            assertFalse(results.getFirst().isError());
            assertTrue(session2.pendingApprovals().isEmpty());
        }
    }

    /** Scenario 9: 100 concurrent virtual-thread approvals produce exactly one tool execution. */
    @Test
    void scenario9HundredThreadConcurrentApprovalRaceExecutesToolOnce(@TempDir Path directory)
            throws Exception {
        AtomicInteger executions = new AtomicInteger();
        AgentTool refund = approvalTool("refund_order", executions);
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueueToolCall(
                        "call-1",
                        "refund_order",
                        JsonObject.builder().put("orderId", "O-9").build())
                .enqueueText("race-done");
        try (AgentRuntime runtime = baseRuntime(provider, directory.resolve("scenario9"))
                .tool(refund)
                .build()) {
            AgentSession session = runtime.openSession(SessionKey.of("s9"));
            AgentRun run = session.prompt("race approval");
            ApprovalBatchView view = awaitPending(session);
            awaitWaiting(run);
            String approvalId = view.approvals().getFirst().request().approvalId();
            long expectedSessionVersion = view.expectedSessionVersion();

            int concurrency = 100;
            AtomicInteger successes = new AtomicInteger();
            AtomicInteger conflicts = new AtomicInteger();
            AtomicReference<Throwable> unexpected = new AtomicReference<>();
            CountDownLatch start = new CountDownLatch(1);
            List<Thread> threads = new ArrayList<>(concurrency);
            for (int index = 0; index < concurrency; index++) {
                String decidedBy = "user-" + index;
                threads.add(Thread.ofVirtual().start(() -> {
                    awaitLatch(start);
                    try {
                        AgentRun handle = session.resume(
                                new ApprovalSubmission(
                                        approvalId,
                                        expectedSessionVersion,
                                        ApprovalDecision.APPROVE,
                                        "ok"),
                                decidedBy);
                        if (handle != null) {
                            successes.incrementAndGet();
                        }
                    } catch (JaException error) {
                        if (error.errorCode() == JaErrorCode.APPROVAL_CONFLICT) {
                            conflicts.incrementAndGet();
                        } else {
                            unexpected.compareAndSet(null, error);
                        }
                    } catch (Throwable error) {
                        unexpected.compareAndSet(null, error);
                    }
                }));
            }
            start.countDown();
            for (Thread thread : threads) {
                thread.join(10_000L);
                assertFalse(thread.isAlive(), "concurrent approval worker did not finish");
            }

            assertNull(unexpected.get(), "unexpected concurrent failure: " + unexpected.get());
            assertTrue(successes.get() >= 1);
            assertEquals(concurrency, successes.get() + conflicts.get());
            AgentResult result = AgentTestSupport.await(run);
            assertEquals(RunState.COMPLETED, result.state());
            assertEquals("race-done", result.finalMessage().text());
            assertEquals(1, executions.get());
            List<ToolResultMessage> toolResults = toolResults(session);
            assertEquals(1, toolResults.size());
            assertEquals("call-1", toolResults.getFirst().toolCallId());
            assertFalse(toolResults.getFirst().isError());
            assertEquals("refund_order-ok", AgentTestSupport.text(toolResults.getFirst()));
            assertTrue(session.pendingApprovals().isEmpty());
            assertTrue(runtime.sessionStore().findOpenBatch(session.key()).isEmpty());
        }
    }

    /** Builds a runtime over the supplied JSONL root with deterministic clock and approval policy. */
    private static AgentRuntime.Builder baseRuntime(ModelProvider provider, Path root) {
        return AgentTestSupport.runtime(provider)
                .sessionStore(new JsonlSessionStore(root))
                .clock(CLOCK)
                .approvalPolicy(POLICY);
    }

    /** Defines one approval-requiring tool that counts executions and returns deterministic text. */
    private static AgentTool approvalTool(String name, AtomicInteger executions) {
        return Tools.define(
                name,
                name + " approval-gated test tool",
                permissiveSchema(),
                ToolFlags.builder().requiresApproval(true).build(),
                (context, arguments, cancellation, updates) -> {
                    executions.incrementAndGet();
                    return CompletableFuture.completedFuture(ToolResult.text(name + "-ok"));
                });
    }

    /** Defines one non-approval counting tool that returns deterministic text. */
    private static AgentTool countingTool(String name, AtomicInteger executions) {
        return Tools.define(
                name,
                name + " counting test tool",
                permissiveSchema(),
                ToolFlags.defaults(),
                (context, arguments, cancellation, updates) -> {
                    executions.incrementAndGet();
                    return CompletableFuture.completedFuture(ToolResult.text(name + "-ok"));
                });
    }

    /** Returns a permissive schema accepting arbitrary object arguments. */
    private static JsonObject permissiveSchema() {
        return JsonObject.builder()
                .put("type", "object")
                .put("properties", JsonObject.empty())
                .put("additionalProperties", true)
                .build();
    }

    /** Waits deterministically until a pending approval view becomes visible. */
    private static ApprovalBatchView awaitPending(AgentSession session) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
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

    /** Waits deterministically until one run reports WAITING_APPROVAL. */
    private static void awaitWaiting(AgentRun run) {
        awaitCondition(() -> run.state() == RunState.WAITING_APPROVAL, 5_000, "WAITING_APPROVAL");
    }

    /** Polls a condition with a bounded deadline and fails with the supplied diagnostic. */
    private static void awaitCondition(
            java.util.function.BooleanSupplier condition, long timeoutMillis, String message) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            sleepQuietly();
        }
        fail("Timed out waiting for " + message);
    }

    /** Sleeps briefly without leaking interruption into polling loops. */
    private static void sleepQuietly() {
        try {
            Thread.sleep(5);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            fail("Test polling was interrupted");
        }
    }

    /** Waits for a latch without hiding interruption as a test failure. */
    private static void awaitLatch(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while awaiting test latch", error);
        }
    }

    /** Returns retained run events in sequence order. */
    private static List<AgentEvent> events(AgentRun run) {
        return run.events().historySince(0).stream()
                .map(sequenced -> sequenced.event())
                .toList();
    }

    /** Returns persisted tool-result messages in active-path order without decoding attachment refs. */
    private static List<ToolResultMessage> toolResults(AgentSession session) {
        return session.tree().activePath().stream()
                .filter(entry -> entry.type() == EntryType.MESSAGE)
                .filter(entry -> entry.payload() instanceof JsonObject object
                        && "tool-result".equals(object.getString("type")))
                .map(entry -> MessageCodec.fromJson(entry.payload()))
                .filter(ToolResultMessage.class::isInstance)
                .map(ToolResultMessage.class::cast)
                .toList();
    }

    /** Extracts durable attachment references from persisted message entries without loading payloads. */
    private static List<AttachmentRef> attachmentRefs(SessionStore store, SessionKey key) {
        return store.loadEntries(key).stream()
                .filter(entry -> entry.type() == EntryType.MESSAGE)
                .flatMap(entry -> MessageCodec.extractAttachmentRefs(entry.payload()).stream())
                .toList();
    }

    /** Finds one approval identity by tool name inside a batch view. */
    private static String approvalIdFor(ApprovalBatchView view, String toolName) {
        return approvalFor(view, toolName).request().approvalId();
    }

    /** Finds one approval view by tool name inside a batch view. */
    private static ApprovalView approvalFor(ApprovalBatchView view, String toolName) {
        return view.approvals().stream()
                .filter(approval -> approval.request().toolName().equals(toolName))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing approval for tool " + toolName));
    }

    /** Asserts a child session has one closed cancellation tool result in place of the frozen call. */
    private static void assertClosedCancellationResult(AgentSession childSession) {
        List<ToolResultMessage> results = toolResults(childSession);
        assertEquals(1, results.size());
        assertEquals("call-ask", results.getFirst().toolCallId());
        assertTrue(results.getFirst().isError());
        assertTrue(AgentTestSupport.text(results.getFirst()).contains("cancelled before execution"));
    }

    /**
     * Builds a complete 1x1 RGBA PNG with a real IHDR, zlib-compressed IDAT payload, IEND chunk,
     * and valid CRC-32 checksums for every chunk so {@code MediaFormatInspector} accepts it.
     */
    private static byte[] pngBytes() {
        byte[] signature = {
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
        };
        byte[] ihdr = {
            0, 0, 0, 1,
            0, 0, 0, 1,
            8, 6, 0, 0, 0
        };
        // One scanline: filter byte 0 followed by a single opaque RGBA pixel.
        byte[] rawScanline = {0, 0, 0, 0, (byte) 0xFF};
        byte[] idat = zlibDeflate(rawScanline);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        output.writeBytes(signature);
        writePngChunk(output, "IHDR", ihdr);
        writePngChunk(output, "IDAT", idat);
        writePngChunk(output, "IEND", new byte[0]);
        return output.toByteArray();
    }

    /** Compresses bytes into a standard zlib stream suitable for a PNG IDAT chunk. */
    private static byte[] zlibDeflate(byte[] input) {
        Deflater deflater = new Deflater();
        try {
            deflater.setInput(input);
            deflater.finish();
            ByteArrayOutputStream compressed = new ByteArrayOutputStream();
            byte[] buffer = new byte[64];
            while (!deflater.finished()) {
                int count = deflater.deflate(buffer);
                compressed.write(buffer, 0, count);
            }
            return compressed.toByteArray();
        } finally {
            deflater.end();
        }
    }

    /** Writes one PNG chunk with its length, type, data, and CRC-32 over type plus data. */
    private static void writePngChunk(ByteArrayOutputStream output, String type, byte[] data) {
        writeUInt32BE(output, data.length);
        byte[] typeBytes = type.getBytes(StandardCharsets.US_ASCII);
        output.writeBytes(typeBytes);
        output.writeBytes(data);
        CRC32 crc = new CRC32();
        crc.update(typeBytes);
        crc.update(data);
        writeUInt32BE(output, crc.getValue());
    }

    /**
     * Builds a structurally complete one-page PDF with a catalog, pages tree, page object, a real
     * classic xref table using actual byte offsets, trailer, startxref offset, and %%EOF.
     */
    private static byte[] pdfBytes() {
        StringBuilder builder = new StringBuilder();
        builder.append("%PDF-1.7\n");
        int[] offsets = new int[4];
        offsets[1] = builder.length();
        builder.append("1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n");
        offsets[2] = builder.length();
        builder.append("2 0 obj\n<< /Type /Pages /Kids [3 0 R] /Count 1 >>\nendobj\n");
        offsets[3] = builder.length();
        builder.append("3 0 obj\n<< /Type /Page /Parent 2 0 R >>\nendobj\n");
        int xrefOffset = builder.length();
        builder.append("xref\n0 4\n");
        builder.append("0000000000 65535 f \n");
        for (int index = 1; index <= 3; index++) {
            builder.append(String.format(Locale.ROOT, "%010d 00000 n \n", offsets[index]));
        }
        builder.append("trailer\n<< /Size 4 /Root 1 0 R >>\nstartxref\n")
                .append(xrefOffset)
                .append("\n%%EOF\n");
        return builder.toString().getBytes(StandardCharsets.US_ASCII);
    }

    /** Writes a big-endian 32-bit integer into a byte stream. */
    private static void writeUInt32BE(ByteArrayOutputStream output, long value) {
        output.write((int) ((value >>> 24) & 0xFF));
        output.write((int) ((value >>> 16) & 0xFF));
        output.write((int) ((value >>> 8) & 0xFF));
        output.write((int) (value & 0xFF));
    }

    /** Mutable runtime holder used by a tool requiring access to the surrounding composition. */
    private static final class AtomicRuntimeHolder {
        private final AtomicReference<AgentRuntime> runtime = new AtomicReference<>();
    }

    /** Captures every model request while delegating streaming to one scripted provider. */
    private static final class CapturingProvider implements ModelProvider {
        private final ScriptedMockProvider delegate;
        private final List<CompletionRequest> requests = new CopyOnWriteArrayList<>();

        /** Wraps one deterministic scripted provider. */
        private CapturingProvider(ScriptedMockProvider delegate) {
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

        /** Returns a stable snapshot of the requests captured so far. */
        private List<CompletionRequest> requests() {
            return List.copyOf(requests);
        }
    }

    /** Routes parent scripted turns and gives every child session its own approval-suspending script. */
    private static final class CascadeRoutingProvider implements ModelProvider {
        private final String parentSessionId;
        private final AtomicInteger parentCalls = new AtomicInteger();
        private final ConcurrentHashMap<String, ScriptedMockProvider> childScripts =
                new ConcurrentHashMap<>();
        private final JacksonJsonCodec json = new JacksonJsonCodec();
        private volatile String delegatedSessionId;
        private volatile String delegatedRunId;

        /** Creates one router bound to the exact parent session identity. */
        private CascadeRoutingProvider(String parentSessionId) {
            this.parentSessionId = parentSessionId;
        }

        @Override
        public String api() {
            return ModelApi.MOCK;
        }

        @Override
        public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                CompletionRequest request, CancellationToken cancellation) {
            Object sessionId = request.metadata().get("sessionId");
            if (parentSessionId.equals(sessionId)) {
                return streamParentCall(request, cancellation);
            }
            String childId = String.valueOf(sessionId);
            ScriptedMockProvider scripts = childScripts.computeIfAbsent(
                    childId,
                    ignored -> new ScriptedMockProvider()
                            .enqueueToolCall("call-ask", "ask_tool", JsonObject.empty()));
            return scripts.stream(request, cancellation);
        }

        /** Produces the fixed parent delegation sequence and dynamic lookup arguments for the child ids. */
        private EventStream<AssistantMessageEvent, AssistantMessage> streamParentCall(
                CompletionRequest request, CancellationToken cancellation) {
            int call = parentCalls.incrementAndGet();
            MockModelProvider script = switch (call) {
                case 1 -> new MockModelProvider()
                        .enqueueToolCall("call-spawn", "spawn_child", JsonObject.empty());
                case 2 -> new MockModelProvider()
                        .enqueueToolCall(
                                "call-delegate",
                                DelegateSubtaskTool.TOOL_NAME,
                                JsonObject.builder()
                                        .put("task", "delegated child approval task")
                                        .put("inheritContext", false)
                                        .build());
                case 3 -> {
                    String[] ids = extractDelegateIds(request);
                    delegatedSessionId = ids[0];
                    delegatedRunId = ids[1];
                    yield new MockModelProvider()
                            .enqueueToolCall(
                                    "call-get",
                                    GetSubtaskResultTool.TOOL_NAME,
                                    JsonObject.builder()
                                            .put("childSessionId", ids[0])
                                            .put("childRunId", ids[1])
                                            .build());
                }
                case 4 -> new MockModelProvider().enqueueDelay(Duration.ofSeconds(30));
                default -> throw new IllegalStateException("Unexpected parent model call: " + call);
            };
            return script.stream(request, cancellation);
        }

        /** Extracts the delegated child identities from the latest persisted delegate_subtask result. */
        private String[] extractDelegateIds(CompletionRequest request) {
            List<?> messages = request.messages();
            for (int index = messages.size() - 1; index >= 0; index--) {
                if (!(messages.get(index) instanceof ToolResultMessage result)
                        || !DelegateSubtaskTool.TOOL_NAME.equals(result.toolName())
                        || result.isError()) {
                    continue;
                }
                StringBuilder text = new StringBuilder();
                for (ContentBlock block : result.content()) {
                    if (block instanceof TextContent textBlock) {
                        text.append(textBlock.text());
                    }
                }
                JsonObject payload = json.parseObject(text.toString());
                return new String[] {
                    payload.getString("childSessionId"), payload.getString("childRunId")
                };
            }
            throw new IllegalStateException("delegate_subtask result missing from parent request");
        }
    }
}
