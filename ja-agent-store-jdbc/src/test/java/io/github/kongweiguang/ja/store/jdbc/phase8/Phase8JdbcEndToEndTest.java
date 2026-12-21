/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.store.jdbc.phase8;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.kongweiguang.ja.agent.application.AgentRuntime;
import io.github.kongweiguang.ja.agent.application.AgentSession;
import io.github.kongweiguang.ja.agent.application.OutputContracts;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchView;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalDecision;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalPolicy;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalSubmission;
import io.github.kongweiguang.ja.agent.domain.approval.DefaultApprovalArgumentProjector;
import io.github.kongweiguang.ja.agent.domain.output.OutputContract;
import io.github.kongweiguang.ja.agent.domain.output.OutputStrategyMode;
import io.github.kongweiguang.ja.agent.domain.output.StructuredAgentRun;
import io.github.kongweiguang.ja.agent.domain.output.StructuredResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.ApprovalClaim;
import io.github.kongweiguang.ja.agent.domain.session.AttachmentRef;
import io.github.kongweiguang.ja.agent.domain.session.DecisionWriteResult;
import io.github.kongweiguang.ja.agent.domain.session.EntryType;
import io.github.kongweiguang.ja.agent.domain.session.MessageCodec;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.StoredApprovalBatch;
import io.github.kongweiguang.ja.agent.domain.session.StoredRun;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.domain.tool.Tools;
import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.DocumentContent;
import io.github.kongweiguang.ja.ai.domain.model.ImageContent;
import io.github.kongweiguang.ja.ai.domain.model.MediaModality;
import io.github.kongweiguang.ja.ai.domain.model.ModelApi;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.ai.domain.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.domain.spi.ProviderRegistry;
import io.github.kongweiguang.ja.ai.domain.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.domain.stream.EventStream;
import io.github.kongweiguang.ja.ai.infrastructure.provider.MockModelProvider;
import io.github.kongweiguang.ja.store.jdbc.JdbcSessionSchema;
import io.github.kongweiguang.ja.store.jdbc.JdbcSessionStore;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import javax.sql.DataSource;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Wave 3 W3-06 Phase 8 cross-module end-to-end acceptance suite over the real runtime and JDBC
 * session store in both default H2 and Demo PostgreSQL-compatibility modes.
 *
 * <p>Covers full-runtime multi-tenant isolation, attachment and structured approval recovery across
 * runtime restarts, exact historical operation-key retry answers, and orphaned executing batch
 * blocking with {@code B0400}.
 *
 * @author kongweiguang
 */
class Phase8JdbcEndToEndTest {
    private static final String POSTGRES_MODE = ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE";
    private static final Instant NOW = Instant.parse("2026-10-20T10:15:30Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final ApprovalPolicy POLICY = new ApprovalPolicy(
            Duration.ofHours(1),
            DefaultApprovalArgumentProjector.strictDefault(),
            "phase8-jdbc-e2e");

    /** Order analysis record verified through structured-output and durable restoration. */
    record OrderAnalysis(String orderId, String verdict, int riskScore, boolean refundApproved) {
    }

    /** Two tenants with identical session/operation identifiers stay isolated through full runs. */
    @ParameterizedTest
    @ValueSource(strings = {"", POSTGRES_MODE})
    void multiTenantIsolationAcrossFullRuntime(String mode) throws Exception {
        JdbcDataSource dataSource = dataSource(mode);
        JdbcSessionStore store = store(dataSource);
        SessionKey keyA = new SessionKey("tenant-a", "user-shared", "shared-session");
        SessionKey keyB = new SessionKey("tenant-b", "user-shared", "shared-session");
        AtomicInteger executions = new AtomicInteger();
        List<String> executedScopes = Collections.synchronizedList(new ArrayList<>());
        AgentTool refund = Tools.define(
                "refund_order",
                "tenant-scoped approval refund tool",
                permissiveSchema(),
                ToolFlags.builder().requiresApproval(true).build(),
                (context, arguments, cancellation, updates) -> {
                    executions.incrementAndGet();
                    executedScopes.add(context.sessionKey().tenantId() + ":"
                            + arguments.getString("tenant"));
                    return CompletableFuture.completedFuture(ToolResult.text("refunded"));
                });
        ScriptedProvider provider = new ScriptedProvider()
                .enqueueToolCall(
                        "call-a1",
                        "refund_order",
                        JsonObject.builder().put("tenant", "a").build())
                .enqueueToolCall(
                        "call-b1",
                        "refund_order",
                        JsonObject.builder().put("tenant", "b").build())
                .enqueueText("final-a-7f3a")
                .enqueueText("final-b-9c2d");
        String runIdA;
        String runIdB;
        try (AgentRuntime runtime = baseRuntime(provider, store).tool(refund).build()) {
            AgentSession sessionA = runtime.openSession(keyA);
            AgentSession sessionB = runtime.openSession(keyB);
            AgentRun runA = sessionA.prompt(UserMessage.text("tenant-a-task"), "shared-op");
            ApprovalBatchView viewA = awaitPending(sessionA);
            awaitWaiting(runA);
            runIdA = runA.runId();

            AgentRun runB = sessionB.prompt(UserMessage.text("tenant-b-task"), "shared-op");
            ApprovalBatchView viewB = awaitPending(sessionB);
            awaitWaiting(runB);
            runIdB = runB.runId();

            assertNotEquals(runIdA, runIdB);
            assertEquals(RunState.WAITING_APPROVAL, runA.state());
            assertEquals(RunState.WAITING_APPROVAL, runB.state());
            assertEquals(0, executions.get());
            assertEquals(Optional.of(runIdA), store.findRunIdByOperationKey(keyA, "shared-op"));
            assertEquals(Optional.of(runIdB), store.findRunIdByOperationKey(keyB, "shared-op"));
            String batchIdA = viewA.batchId();
            String batchIdB = viewB.batchId();
            assertNotEquals(batchIdA, batchIdB);
            String approvalIdA = viewA.approvals().getFirst().request().approvalId();
            String approvalIdB = viewB.approvals().getFirst().request().approvalId();
            assertNotEquals(approvalIdA, approvalIdB);

            sessionA.resume(
                    new ApprovalSubmission(
                            approvalIdA,
                            viewA.expectedSessionVersion(),
                            ApprovalDecision.APPROVE,
                            "a-ok"),
                    "reviewer-a");
            AgentResult resultA = await(runA);
            assertEquals(RunState.COMPLETED, resultA.state());
            assertEquals("final-a-7f3a", resultA.finalMessage().text());
            assertEquals(1, executions.get());
            assertEquals(RunState.WAITING_APPROVAL, runB.state());
            ApprovalBatchView stillWaitingB = sessionB.pendingApprovals().orElseThrow();
            assertEquals(ApprovalStatus.PENDING, stillWaitingB.approvals().getFirst().status());
            StoredApprovalBatch storedWaitingB = store.findBatch(keyB, batchIdB).orElseThrow();
            assertEquals(ApprovalBatchStatus.WAITING, storedWaitingB.state());
            assertEquals(0L, storedWaitingB.batchVersion());

            sessionB.resume(
                    new ApprovalSubmission(
                            approvalIdB,
                            stillWaitingB.expectedSessionVersion(),
                            ApprovalDecision.APPROVE,
                            "b-ok"),
                    "reviewer-b");
            AgentResult resultB = await(runB);
            assertEquals(RunState.COMPLETED, resultB.state());
            assertEquals("final-b-9c2d", resultB.finalMessage().text());
            assertEquals(2, executions.get());
            assertEquals(List.of("tenant-a:a", "tenant-b:b"), List.copyOf(executedScopes));
            assertEquals(ApprovalBatchStatus.COMPLETED, store.findBatch(keyA, batchIdA).orElseThrow().state());
            assertEquals(ApprovalBatchStatus.COMPLETED, store.findBatch(keyB, batchIdB).orElseThrow().state());
            assertEquals(4, provider.requests().size());

            String historyA = sessionA.tree().allEntries().stream()
                    .map(entry -> entry.payload().toString())
                    .reduce("", String::concat);
            String historyB = sessionB.tree().allEntries().stream()
                    .map(entry -> entry.payload().toString())
                    .reduce("", String::concat);
            assertTrue(historyA.contains("final-a-7f3a"));
            assertFalse(historyA.contains("final-b-9c2d"));
            assertTrue(historyB.contains("final-b-9c2d"));
            assertFalse(historyB.contains("final-a-7f3a"));
            assertTrue(store.findRun(keyA, runIdB).isEmpty());
            assertTrue(store.findRun(keyB, runIdA).isEmpty());
            assertTrue(store.findBatch(keyA, batchIdB).isEmpty());
            assertTrue(store.findBatch(keyB, batchIdA).isEmpty());

            AgentResult retryA = await(sessionA.prompt(UserMessage.text("retry"), "shared-op"));
            assertEquals(runIdA, retryA.runId());
            assertEquals("final-a-7f3a", retryA.finalMessage().text());
            AgentResult retryB = await(sessionB.prompt(UserMessage.text("retry"), "shared-op"));
            assertEquals(runIdB, retryB.runId());
            assertEquals("final-b-9c2d", retryB.finalMessage().text());
            assertEquals(4, provider.requests().size());
        }

        ScriptedProvider emptyProvider = new ScriptedProvider();
        try (AgentRuntime runtime2 = baseRuntime(emptyProvider, new JdbcSessionStore(dataSource))
                .tool(refund)
                .build()) {
            AgentSession sessionA2 = runtime2.openSession(keyA);
            AgentSession sessionB2 = runtime2.openSession(keyB);
            AgentResult restoredA = await(sessionA2.prompt(UserMessage.text("retry"), "shared-op"));
            AgentResult restoredB = await(sessionB2.prompt(UserMessage.text("retry"), "shared-op"));
            assertEquals(runIdA, restoredA.runId());
            assertEquals("final-a-7f3a", restoredA.finalMessage().text());
            assertEquals(runIdB, restoredB.runId());
            assertEquals("final-b-9c2d", restoredB.finalMessage().text());
            assertTrue(emptyProvider.requests().isEmpty());
        }
    }

    /** Attachment + approval + runtime restart resumes to a typed structured Record and restores it. */
    @ParameterizedTest
    @ValueSource(strings = {"", POSTGRES_MODE})
    void attachmentApprovalRestartResumeAndStructuredRestore(String mode) throws Exception {
        JdbcDataSource dataSource = dataSource(mode);
        JdbcSessionStore store = store(dataSource);
        SessionKey key = new SessionKey(
                "tenant-structured", "user-structured", "structured-attachment-session");
        OutputContract<OrderAnalysis> contract =
                OutputContracts.forRecord("order_analysis_v1", OrderAnalysis.class);
        OrderAnalysis expected = new OrderAnalysis("O-jdbc", "refund-approved", 42, true);
        String validJson =
                "{\"orderId\":\"O-jdbc\",\"verdict\":\"refund-approved\",\"riskScore\":42,\"refundApproved\":true}";
        AtomicInteger executions = new AtomicInteger();
        byte[] png = pngBytes();
        byte[] pdf = pdfBytes();
        String pngBase64 = Base64.getEncoder().encodeToString(png);
        String pdfBase64 = Base64.getEncoder().encodeToString(pdf);
        UserMessage message = new UserMessage(
                List.of(
                        TextContent.of("Analyze the attached screenshot and receipt PDF"),
                        new ImageContent(pngBase64, "image/png"),
                        new DocumentContent(pdfBase64, "application/pdf", "receipt.pdf")),
                NOW);
        String runId;
        String batchId;
        String approvalId;
        long expectedSessionVersion;
        ScriptedProvider firstProvider = new ScriptedProvider()
                .enqueueToolCall(
                        "call-refund",
                        "refund_order",
                        JsonObject.builder().put("orderId", "O-jdbc").build());
        try (AgentRuntime runtime1 = baseRuntime(firstProvider, store)
                .tool(approvalTool("refund_order", executions))
                .outputContract(contract)
                .build()) {
            AgentSession session1 = runtime1.openSession(key);
            StructuredAgentRun<OrderAnalysis> run1 =
                    session1.promptStructured(message, contract, "jdbc-att-op");
            runId = run1.runId();
            ApprovalBatchView view = awaitPending(session1);
            awaitWaiting(run1);
            batchId = view.batchId();
            approvalId = view.approvals().getFirst().request().approvalId();
            expectedSessionVersion = view.expectedSessionVersion();
            assertEquals(0, executions.get());

            JdbcSessionStore inspector = new JdbcSessionStore(dataSource);
            List<SessionEntry> entries = inspector.loadEntries(key);
            SessionEntry userEntry = entries.stream()
                    .filter(entry -> entry.type() == EntryType.MESSAGE)
                    .filter(entry -> !MessageCodec.extractAttachmentRefs(entry.payload()).isEmpty())
                    .findFirst()
                    .orElseThrow();
            List<AttachmentRef> refs = MessageCodec.extractAttachmentRefs(userEntry.payload());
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
            String persistedPayloads = entries.stream()
                    .map(entry -> entry.payload().toString())
                    .reduce("", String::concat);
            assertFalse(persistedPayloads.contains(pngBase64));
            assertFalse(persistedPayloads.contains(pdfBase64));
            assertEquals(2, attachmentRowCount(dataSource, key));
            StoredRun waitingRun = inspector.findRun(key, runId).orElseThrow();
            assertEquals(RunState.WAITING_APPROVAL, waitingRun.state());
            assertEquals(contract.id(), waitingRun.outputContractId());
            assertEquals(contract.fingerprint(), waitingRun.outputContractFingerprint());
            StoredApprovalBatch waitingBatch = inspector.findOpenBatch(key).orElseThrow();
            assertEquals(batchId, waitingBatch.batch().batchId());
            assertEquals(ApprovalBatchStatus.WAITING, waitingBatch.state());
        }
        assertEquals(
                ApprovalBatchStatus.WAITING,
                new JdbcSessionStore(dataSource).findOpenBatch(key).orElseThrow().state());

        ScriptedProvider secondProvider = new ScriptedProvider().enqueueText(validJson);
        try (AgentRuntime runtime2 = baseRuntime(secondProvider, new JdbcSessionStore(dataSource))
                .tool(approvalTool("refund_order", executions))
                .outputContract(contract)
                .build()) {
            AgentSession session2 = runtime2.openSession(key);
            ApprovalBatchView recovered = session2.pendingApprovals().orElseThrow();
            assertEquals(batchId, recovered.batchId());
            assertEquals(runId, recovered.runId());
            assertEquals(approvalId, recovered.approvals().getFirst().request().approvalId());
            StructuredAgentRun<OrderAnalysis> restored =
                    session2.restoreStructured(runId, contract);
            assertEquals(RunState.WAITING_APPROVAL, restored.state());

            AgentRun resumed = session2.resume(
                    new ApprovalSubmission(
                            approvalId,
                            recovered.expectedSessionVersion(),
                            ApprovalDecision.APPROVE,
                            "approved after restart"),
                    "alice");
            assertEquals(runId, resumed.runId());
            AgentResult result = await(restored);
            StructuredResult<OrderAnalysis> structured = restored
                    .structuredResult()
                    .toCompletableFuture()
                    .get(10, TimeUnit.SECONDS);
            assertEquals(RunState.COMPLETED, result.state());
            assertEquals(expected, structured.value());
            assertEquals(0, structured.correctionAttempts());
            assertEquals(OutputStrategyMode.NATIVE_JSON_SCHEMA, structured.strategyUsed());
            assertEquals(1, executions.get());
            assertEquals(1, secondProvider.requests().size());
            CompletionRequest request = secondProvider.requests().getFirst();
            UserMessage materialized = request.messages().stream()
                    .filter(UserMessage.class::isInstance)
                    .map(UserMessage.class::cast)
                    .filter(user -> user.content().stream().anyMatch(ImageContent.class::isInstance))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("Materialized user message missing"));
            assertTrue(materialized.content().stream().anyMatch(block ->
                    block instanceof ImageContent image
                            && image.base64Data().equals(pngBase64)
                            && image.mimeType().equals("image/png")));
            assertTrue(materialized.content().stream().anyMatch(block ->
                    block instanceof DocumentContent document
                            && document.base64Data().equals(pdfBase64)
                            && document.mimeType().equals("application/pdf")
                            && document.fileName().equals("receipt.pdf")));
            StoredRun completed = new JdbcSessionStore(dataSource).findRun(key, runId).orElseThrow();
            assertEquals(RunState.COMPLETED, completed.state());
            assertEquals(contract.id(), completed.outputContractId());
            assertEquals(contract.fingerprint(), completed.outputContractFingerprint());
        }

        ScriptedProvider thirdProvider = new ScriptedProvider();
        try (AgentRuntime runtime3 = baseRuntime(thirdProvider, new JdbcSessionStore(dataSource))
                .tool(approvalTool("refund_order", executions))
                .outputContract(contract)
                .build()) {
            AgentSession session3 = runtime3.openSession(key);
            StructuredAgentRun<OrderAnalysis> durable =
                    session3.restoreStructured(runId, contract);
            AgentResult durableResult = await(durable);
            StructuredResult<OrderAnalysis> durableStructured = durable
                    .structuredResult()
                    .toCompletableFuture()
                    .get(10, TimeUnit.SECONDS);
            assertEquals(RunState.COMPLETED, durableResult.state());
            assertEquals(expected, durableStructured.value());
            assertEquals(0, durableStructured.correctionAttempts());
            assertEquals(OutputStrategyMode.NATIVE_JSON_SCHEMA, durableStructured.strategyUsed());
            assertTrue(thirdProvider.requests().isEmpty());
            assertEquals(1, executions.get());
        }
    }

    /** Operation-key retry after later turns and restart returns the exact historical final answer. */
    @ParameterizedTest
    @ValueSource(strings = {"", POSTGRES_MODE})
    void operationKeyRetryReturnsExactHistoricalStoredRunAnswer(String mode) throws Exception {
        JdbcDataSource dataSource = dataSource(mode);
        JdbcSessionStore store = store(dataSource);
        SessionKey key = SessionKey.of("retry-history-session");
        ScriptedProvider provider1 = new ScriptedProvider()
                .enqueueText("historical-answer")
                .enqueueText("newer-answer-1")
                .enqueueText("newer-answer-2");
        String runId1;
        StoredRun historical;
        long entriesAfterTurns;
        try (AgentRuntime runtime1 = baseRuntime(provider1, store).build()) {
            AgentSession session1 = runtime1.openSession(key);
            AgentRun first = session1.prompt(UserMessage.text("first task"), "retry-op");
            AgentResult firstResult = await(first);
            runId1 = first.runId();
            assertEquals(RunState.COMPLETED, firstResult.state());
            assertEquals("historical-answer", firstResult.finalMessage().text());
            historical = store.findRun(key, runId1).orElseThrow();
            AgentResult second = await(session1.prompt("second task"));
            assertEquals("newer-answer-1", second.finalMessage().text());
            AgentResult third = await(session1.prompt("third task"));
            assertEquals("newer-answer-2", third.finalMessage().text());
            entriesAfterTurns = store.loadEntries(key).size();
            assertEquals(6L, entriesAfterTurns);
            assertEquals(3, provider1.requests().size());
        }

        ScriptedProvider provider2 = new ScriptedProvider();
        try (AgentRuntime runtime2 = baseRuntime(provider2, new JdbcSessionStore(dataSource))
                .build()) {
            AgentSession session2 = runtime2.openSession(key);
            String treePayloads = session2.tree().allEntries().stream()
                    .map(entry -> entry.payload().toString())
                    .reduce("", String::concat);
            assertTrue(treePayloads.contains("newer-answer-2"));
            AgentRun retried = session2.prompt(UserMessage.text("retry payload"), "retry-op");
            AgentResult retriedResult = await(retried);

            assertEquals(runId1, retriedResult.runId());
            assertEquals(RunState.COMPLETED, retriedResult.state());
            assertNotNull(retriedResult.finalMessage());
            assertEquals("historical-answer", retriedResult.finalMessage().text());
            assertEquals(historical.turns(), retriedResult.turns());
            assertEquals(historical.totalUsage(), retriedResult.totalUsage());
            assertEquals(entriesAfterTurns, new JdbcSessionStore(dataSource).loadEntries(key).size());
            assertTrue(provider2.requests().isEmpty());
            AgentRun found = session2.findRun(runId1).orElseThrow();
            AgentResult foundResult = await(found);
            assertEquals("historical-answer", foundResult.finalMessage().text());
        }
    }

    /** An orphaned EXECUTING batch after a crash becomes OUTCOME_UNKNOWN and blocks replay. */
    @ParameterizedTest
    @ValueSource(strings = {"", POSTGRES_MODE})
    void orphanedExecutingBatchBlocksReplayWithRunOutcomeUnknown(String mode) throws Exception {
        JdbcDataSource dataSource = dataSource(mode);
        JdbcSessionStore store1 = store(dataSource);
        SessionKey key = new SessionKey("tenant-orphan", "user-orphan", "orphan-session");
        AtomicInteger executions = new AtomicInteger();
        AgentTool refund = approvalTool("refund_order", executions);
        ScriptedProvider provider1 = new ScriptedProvider()
                .enqueueToolCall(
                        "call-1",
                        "refund_order",
                        JsonObject.builder().put("orderId", "O-orphan").build());
        String runId;
        String batchId;
        String approvalId;
        long expectedSessionVersion;
        try (AgentRuntime runtime1 = baseRuntime(provider1, store1).tool(refund).build()) {
            AgentSession session1 = runtime1.openSession(key);
            AgentRun run1 = session1.prompt("orphan approval");
            ApprovalBatchView view = awaitPending(session1);
            awaitWaiting(run1);
            runId = run1.runId();
            batchId = view.batchId();
            approvalId = view.approvals().getFirst().request().approvalId();
            expectedSessionVersion = view.expectedSessionVersion();

            DecisionWriteResult write = store1.recordDecision(
                    key,
                    new ApprovalSubmission(
                            approvalId,
                            expectedSessionVersion,
                            ApprovalDecision.APPROVE,
                            "approved before crash"),
                    "alice",
                    NOW);
            assertTrue(write.ready());
            ApprovalClaim claim = store1.claimReadyBatch(
                            key,
                            batchId,
                            write.batch().batchVersion(),
                            "claim-crash",
                            NOW)
                    .orElseThrow();
            assertEquals("claim-crash", claim.claimId());
            StoredApprovalBatch executing = store1.findBatch(key, batchId).orElseThrow();
            assertEquals(ApprovalBatchStatus.EXECUTING, executing.state());
            assertEquals(2L, executing.batchVersion());
            assertEquals("claim-crash", executing.claimId());
            assertEquals(0, executions.get());
        }
        StoredApprovalBatch openAfterClose =
                new JdbcSessionStore(dataSource).findOpenBatch(key).orElseThrow();
        assertEquals(ApprovalBatchStatus.EXECUTING, openAfterClose.state());

        ScriptedProvider provider2 = new ScriptedProvider();
        try (AgentRuntime runtime2 = baseRuntime(provider2, new JdbcSessionStore(dataSource))
                .tool(refund)
                .build()) {
            AgentSession session2 = runtime2.openSession(key);
            JaException first = assertThrows(JaException.class, () -> session2.resume(runId));
            assertEquals(JaErrorCode.RUN_OUTCOME_UNKNOWN, first.errorCode());
            assertEquals("B0400", first.code());
            assertTrue(first.getMessage().contains(batchId));
            StoredApprovalBatch unknown =
                    new JdbcSessionStore(dataSource).findBatch(key, batchId).orElseThrow();
            assertEquals(ApprovalBatchStatus.OUTCOME_UNKNOWN, unknown.state());
            assertEquals("claim-crash", unknown.claimId());
            assertEquals(3L, unknown.batchVersion());

            JaException repeated = assertThrows(JaException.class, () -> session2.resume(runId));
            assertEquals("B0400", repeated.code());
            assertEquals(
                    3L,
                    new JdbcSessionStore(dataSource)
                            .findBatch(key, batchId)
                            .orElseThrow()
                            .batchVersion());
            JaException submitBlocked = assertThrows(
                    JaException.class,
                    () -> session2.resume(
                            new ApprovalSubmission(
                                    approvalId,
                                    expectedSessionVersion,
                                    ApprovalDecision.APPROVE,
                                    "replay attempt"),
                            "bob"));
            assertEquals("B0400", submitBlocked.code());
            assertTrue(session2.pendingApprovals().isEmpty());
            assertTrue(provider2.requests().isEmpty());
            assertEquals(0, executions.get());
            assertEquals(2, new JdbcSessionStore(dataSource).loadEntries(key).size());
        }

        ScriptedProvider provider3 = new ScriptedProvider();
        try (AgentRuntime runtime3 = baseRuntime(provider3, new JdbcSessionStore(dataSource))
                .tool(refund)
                .build()) {
            AgentSession session3 = runtime3.openSession(key);
            JaException afterRestart = assertThrows(JaException.class, () -> session3.resume(runId));
            assertEquals(JaErrorCode.RUN_OUTCOME_UNKNOWN, afterRestart.errorCode());
            assertEquals("B0400", afterRestart.code());
            assertEquals(
                    3L,
                    new JdbcSessionStore(dataSource)
                            .findBatch(key, batchId)
                            .orElseThrow()
                            .batchVersion());
            assertTrue(provider3.requests().isEmpty());
            assertEquals(0, executions.get());
        }
    }

    /** Creates a runtime builder over the supplied JDBC store with deterministic clock and policy. */
    private static AgentRuntime.Builder baseRuntime(ModelProvider provider, JdbcSessionStore store) {
        return AgentRuntime.builder()
                .model(ModelRef.mock("test-model"))
                .providerRegistry(new ProviderRegistry(List.of(provider)))
                .sessionStore(store)
                .clock(CLOCK)
                .approvalPolicy(POLICY);
    }

    /** Defines one approval-requiring tool that counts executions and returns deterministic text. */
    private static AgentTool approvalTool(String name, AtomicInteger executions) {
        return Tools.define(
                name,
                name + " approval-gated JDBC tool",
                permissiveSchema(),
                ToolFlags.builder().requiresApproval(true).build(),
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

    /** Creates an isolated in-memory H2 database with the requested compatibility mode. */
    private static JdbcDataSource dataSource(String mode) {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1" + mode);
        dataSource.setUser("sa");
        dataSource.setPassword("");
        return dataSource;
    }

    /** Installs the production schema and creates a JDBC store over the supplied data source. */
    private static JdbcSessionStore store(DataSource dataSource) {
        JdbcSessionSchema.install(dataSource);
        return new JdbcSessionStore(dataSource);
    }

    /** Counts persisted attachment rows for one full session identity. */
    private static int attachmentRowCount(DataSource dataSource, SessionKey key) throws Exception {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT COUNT(*) FROM " + JdbcSessionSchema.ATTACHMENT_TABLE
                                + " WHERE tenant_id = ? AND user_id = ? AND session_id = ?")) {
            statement.setString(1, key.tenantId());
            statement.setString(2, key.userId());
            statement.setString(3, key.sessionId());
            try (ResultSet row = statement.executeQuery()) {
                assertTrue(row.next());
                return row.getInt(1);
            }
        }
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
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (run.state() == RunState.WAITING_APPROVAL) {
                return;
            }
            sleepQuietly();
        }
        fail("Timed out waiting for WAITING_APPROVAL, state=" + run.state());
    }

    /** Waits for a terminal result with a bounded test timeout. */
    private static AgentResult await(AgentRun run) throws Exception {
        return run.result().toCompletableFuture().get(10, TimeUnit.SECONDS);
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

    /** Request-scoped scripted provider recording every request for attachment assertions. */
    private static final class ScriptedProvider implements ModelProvider {
        private final Queue<MockModelProvider> scripts = new ConcurrentLinkedQueue<>();
        private final List<CompletionRequest> requests = new CopyOnWriteArrayList<>();

        /** Adds one request script containing a single text response. */
        ScriptedProvider enqueueText(String... chunks) {
            return enqueue(new MockModelProvider().enqueueText(chunks));
        }

        /** Adds one request script containing a tool call. */
        ScriptedProvider enqueueToolCall(String id, String name, JsonObject arguments) {
            return enqueue(new MockModelProvider().enqueueToolCall(id, name, arguments));
        }

        /** Adds one fully scripted mock request. */
        ScriptedProvider enqueue(MockModelProvider provider) {
            scripts.add(provider);
            return this;
        }

        @Override
        public String api() {
            return ModelApi.MOCK;
        }

        @Override
        public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                CompletionRequest request, CancellationToken cancellation) {
            requests.add(request);
            MockModelProvider script = scripts.poll();
            if (script == null) {
                throw new IllegalStateException("Unexpected model request");
            }
            return script.stream(request, cancellation);
        }

        /** Returns a stable snapshot of captured requests. */
        List<CompletionRequest> requests() {
            return List.copyOf(requests);
        }
    }
}
