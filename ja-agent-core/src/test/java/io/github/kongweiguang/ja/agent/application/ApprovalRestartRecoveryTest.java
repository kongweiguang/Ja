/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchView;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalDecision;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalPolicy;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalSubmission;
import io.github.kongweiguang.ja.agent.domain.approval.DefaultApprovalArgumentProjector;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.DecisionWriteResult;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.StoredApprovalBatch;
import io.github.kongweiguang.ja.agent.domain.session.StoredRun;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.domain.tool.Tools;
import io.github.kongweiguang.ja.agent.infrastructure.store.JsonlSessionStore;
import io.github.kongweiguang.ja.agent.support.AgentTestSupport;
import io.github.kongweiguang.ja.agent.support.ScriptedMockProvider;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies pending and ready approval batches, plus terminal runs, survive a full runtime restart
 * on the persistent JSONL store without replaying tool side effects.
 *
 * @author kongweiguang
 */
class ApprovalRestartRecoveryTest {
    private static final Instant NOW = Instant.parse("2026-10-01T16:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final ApprovalPolicy POLICY = new ApprovalPolicy(
            Duration.ofHours(1),
            DefaultApprovalArgumentProjector.strictDefault(),
            "rev-restart");

    /** A waiting batch persists across restart and resumes exactly once after a fresh approval. */
    @Test
    void pendingBatchSurvivesRestartAndResumesWithApproval(@TempDir Path directory) throws Exception {
        Path root = directory.resolve("store");
        SessionKey key = SessionKey.of("restart-pending");
        AtomicInteger executions = new AtomicInteger();
        AgentTool refund = approvalTool(executions);

        String batchId;
        String runId;
        String approvalId;
        long expectedSessionVersion;
        ScriptedMockProvider firstProvider = new ScriptedMockProvider()
                .enqueueToolCall(
                        "call-1",
                        "refund_order",
                        JsonObject.builder().put("orderId", "O-restart").build());
        try (AgentRuntime runtime1 = runtime(root, firstProvider, refund)) {
            AgentSession session1 = runtime1.openSession(key);
            AgentRun run1 = session1.prompt("start pending");
            ApprovalBatchView view = awaitPending(session1);
            awaitWaiting(run1);
            batchId = view.batchId();
            runId = view.runId();
            expectedSessionVersion = view.expectedSessionVersion();
            approvalId = view.approvals().getFirst().request().approvalId();
            assertEquals(ApprovalStatus.PENDING, view.approvals().getFirst().status());
            assertEquals(0, executions.get());
        }

        JsonlSessionStore inspector = new JsonlSessionStore(root);
        StoredApprovalBatch persisted = inspector.findOpenBatch(key).orElseThrow();
        assertEquals(ApprovalBatchStatus.WAITING, persisted.state());
        assertEquals(0L, persisted.batchVersion());
        assertEquals(batchId, persisted.batch().batchId());

        ScriptedMockProvider secondProvider = new ScriptedMockProvider()
                .enqueueText("done-after-restart");
        try (AgentRuntime runtime2 = runtime(root, secondProvider, refund)) {
            AgentSession session2 = runtime2.openSession(key);
            ApprovalBatchView recovered = session2.pendingApprovals().orElseThrow();
            assertEquals(batchId, recovered.batchId());
            assertEquals(runId, recovered.runId());
            assertEquals(0L, recovered.batchVersion());
            assertEquals(expectedSessionVersion, recovered.expectedSessionVersion());
            assertEquals(approvalId, recovered.approvals().getFirst().request().approvalId());
            assertEquals(ApprovalStatus.PENDING, recovered.approvals().getFirst().status());
            assertEquals(0, executions.get());

            AgentRun waiting = session2.resume(runId);
            assertEquals(runId, waiting.runId());
            assertEquals(RunState.WAITING_APPROVAL, waiting.state());
            assertEquals(0, executions.get());

            AgentRun resumed = session2.resume(
                    new ApprovalSubmission(
                            approvalId,
                            recovered.expectedSessionVersion(),
                            ApprovalDecision.APPROVE,
                            "ok after restart"),
                    "alice");
            AgentResult result = AgentTestSupport.await(resumed);
            assertEquals(RunState.COMPLETED, result.state());
            assertEquals("done-after-restart", result.finalMessage().text());
            assertEquals(1, executions.get());
            List<ToolResultMessage> toolResults = AgentTestSupport.toolResults(session2);
            assertEquals(1, toolResults.size());
            assertEquals("refunded", AgentTestSupport.text(toolResults.getFirst()));
            assertFalse(toolResults.getFirst().isError());
            assertTrue(session2.pendingApprovals().isEmpty());
            StoredRun storedRun = runtime2.sessionStore().findRun(key, runId).orElseThrow();
            assertEquals(RunState.COMPLETED, storedRun.state());
        }

        try (AgentRuntime runtime3 = runtime(root, new ScriptedMockProvider(), refund)) {
            AgentSession session3 = runtime3.openSession(key);
            AgentRun restored = session3.resume(runId);
            assertInstanceOf(RestoredAgentRun.class, restored);
            AgentResult result = AgentTestSupport.await(restored);
            assertEquals(RunState.COMPLETED, result.state());
            assertEquals("done-after-restart", result.finalMessage().text());
            assertEquals(1, executions.get());
            assertEquals(1, AgentTestSupport.toolResults(session3).size());
        }
    }

    /** A ready batch persists across restart and is claimed and executed exactly once on resume. */
    @Test
    void readyBatchSurvivesRestartAndResumesWithoutRepeatingDecisions(@TempDir Path directory)
            throws Exception {
        Path root = directory.resolve("store");
        SessionKey key = SessionKey.of("restart-ready");
        AtomicInteger executions = new AtomicInteger();
        AgentTool refund = approvalTool(executions);

        String batchId;
        String runId;
        ScriptedMockProvider firstProvider = new ScriptedMockProvider()
                .enqueueToolCall(
                        "call-1",
                        "refund_order",
                        JsonObject.builder().put("orderId", "O-ready-restart").build());
        try (AgentRuntime runtime1 = runtime(root, firstProvider, refund)) {
            AgentSession session1 = runtime1.openSession(key);
            AgentRun run1 = session1.prompt("start ready");
            ApprovalBatchView view = awaitPending(session1);
            awaitWaiting(run1);
            batchId = view.batchId();
            runId = view.runId();
            String approvalId = view.approvals().getFirst().request().approvalId();
            DecisionWriteResult writeResult = runtime1.sessionStore().recordDecision(
                    key,
                    new ApprovalSubmission(
                            approvalId,
                            view.expectedSessionVersion(),
                            ApprovalDecision.APPROVE,
                            "pre-restart approval"),
                    "alice",
                    CLOCK.instant());
            assertTrue(writeResult.ready());
            StoredApprovalBatch ready =
                    runtime1.sessionStore().findBatch(key, batchId).orElseThrow();
            assertEquals(ApprovalBatchStatus.READY, ready.state());
            assertEquals(1L, ready.batchVersion());
            assertEquals(0, executions.get());
        }

        ScriptedMockProvider secondProvider = new ScriptedMockProvider()
                .enqueueText("done-ready-restart");
        try (AgentRuntime runtime2 = runtime(root, secondProvider, refund)) {
            AgentSession session2 = runtime2.openSession(key);
            ApprovalBatchView readyView = session2.pendingApprovals().orElseThrow();
            assertEquals(batchId, readyView.batchId());
            assertEquals(1L, readyView.batchVersion());
            assertEquals(ApprovalStatus.APPROVED, readyView.approvals().getFirst().status());
            assertEquals(
                    "alice",
                    readyView.approvals().getFirst().resolution().decidedBy());

            AgentRun resumed = session2.resume(runId);
            AgentResult result = AgentTestSupport.await(resumed);
            assertEquals(RunState.COMPLETED, result.state());
            assertEquals("done-ready-restart", result.finalMessage().text());
            assertEquals(1, executions.get());
            List<ToolResultMessage> toolResults = AgentTestSupport.toolResults(session2);
            assertEquals(1, toolResults.size());
            assertEquals("refunded", AgentTestSupport.text(toolResults.getFirst()));
            assertFalse(toolResults.getFirst().isError());
            assertTrue(session2.pendingApprovals().isEmpty());
            assertTrue(runtime2.sessionStore().findOpenBatch(key).isEmpty());
            StoredRun storedRun = runtime2.sessionStore().findRun(key, runId).orElseThrow();
            assertEquals(RunState.COMPLETED, storedRun.state());
        }
    }


    /** Waits deterministically for the run to reach the expected waiting state. */
    private static void awaitWaiting(AgentRun run) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (run.state() == RunState.WAITING_APPROVAL) {
                return;
            }
            try {
                Thread.sleep(5);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                fail("Interrupted while awaiting WAITING_APPROVAL");
            }
        }
        fail("Timed out waiting for WAITING_APPROVAL, state=" + run.state());
    }

    /** Builds a runtime backed by the same persistent JSONL directory. */
    private static AgentRuntime runtime(
            Path root, ScriptedMockProvider provider, AgentTool tool) {
        return AgentTestSupport.runtime(provider)
                .sessionStore(new JsonlSessionStore(root))
                .tool(tool)
                .clock(CLOCK)
                .approvalPolicy(POLICY)
                .build();
    }

    /** Defines one approval-requiring tool that counts executions. */
    private static AgentTool approvalTool(AtomicInteger executions) {
        return Tools.define(
                "refund_order",
                "refund an order",
                JsonObject.builder()
                        .put("type", "object")
                        .put("properties", JsonObject.empty())
                        .put("additionalProperties", true)
                        .build(),
                ToolFlags.builder().requiresApproval(true).build(),
                (context, arguments, cancellation, updates) -> {
                    executions.incrementAndGet();
                    return CompletableFuture.completedFuture(ToolResult.text("refunded"));
                });
    }

    /** Waits deterministically for the pending approval view to become visible. */
    private static ApprovalBatchView awaitPending(AgentSession session) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            Optional<ApprovalBatchView> pending = session.pendingApprovals();
            if (pending.isPresent()) {
                return pending.get();
            }
            try {
                Thread.sleep(5);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                fail("Interrupted while awaiting pending approval");
            }
        }
        fail("Timed out waiting for pending approval");
        return null;
    }
}
