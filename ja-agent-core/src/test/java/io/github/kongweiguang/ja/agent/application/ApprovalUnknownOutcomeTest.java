/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchView;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalDecision;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalPolicy;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalSubmission;
import io.github.kongweiguang.ja.agent.domain.approval.DefaultApprovalArgumentProjector;
import io.github.kongweiguang.ja.agent.domain.session.ApprovalClaim;
import io.github.kongweiguang.ja.agent.domain.session.DecisionWriteResult;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.StoredApprovalBatch;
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
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies a batch orphaned in {@code EXECUTING} after a crash is durably marked
 * {@code OUTCOME_UNKNOWN} and blocks all automatic replay with {@code B0400}.
 *
 * @author kongweiguang
 */
class ApprovalUnknownOutcomeTest {
    private static final Instant NOW = Instant.parse("2026-11-01T18:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final ApprovalPolicy POLICY = new ApprovalPolicy(
            Duration.ofHours(1),
            DefaultApprovalArgumentProjector.strictDefault(),
            "rev-unknown");

    /** An orphaned executing batch becomes OUTCOME_UNKNOWN and every resume/submit/abort path blocks. */
    @Test
    void orphanedExecutingBatchBecomesOutcomeUnknownAndBlocksReplay(@TempDir Path directory)
            throws Exception {
        Path root = directory.resolve("store");
        SessionKey key = SessionKey.of("unknown-outcome");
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
                        JsonObject.builder().put("orderId", "O-unknown").build());
        try (AgentRuntime runtime1 = runtime(root, firstProvider, refund)) {
            AgentSession session1 = runtime1.openSession(key);
            AgentRun run1 = session1.prompt("start unknown");
            ApprovalBatchView view = awaitPending(session1);
            awaitWaiting(run1);
            batchId = view.batchId();
            runId = view.runId();
            expectedSessionVersion = view.expectedSessionVersion();
            approvalId = view.approvals().getFirst().request().approvalId();

            DecisionWriteResult writeResult = runtime1.sessionStore().recordDecision(
                    key,
                    new ApprovalSubmission(
                            approvalId,
                            expectedSessionVersion,
                            ApprovalDecision.APPROVE,
                            "approved before crash"),
                    "alice",
                    NOW);
            assertTrue(writeResult.ready());
            ApprovalClaim claim = runtime1.sessionStore().claimReadyBatch(
                            key, batchId, writeResult.batch().batchVersion(), "claim-crash", NOW)
                    .orElseThrow();
            assertEquals("claim-crash", claim.claimId());
            StoredApprovalBatch executing =
                    runtime1.sessionStore().findBatch(key, batchId).orElseThrow();
            assertEquals(ApprovalBatchStatus.EXECUTING, executing.state());
            assertEquals(2L, executing.batchVersion());
            assertEquals("claim-crash", executing.claimId());
            assertEquals(0, executions.get());
            // Closing the runtime detaches the in-memory suspended handle without touching the store.
        }

        try (AgentRuntime runtime2 = runtime(root, new ScriptedMockProvider(), refund)) {
            AgentSession session2 = runtime2.openSession(key);

            JaException first = assertThrows(JaException.class, () -> session2.resume(runId));
            assertEquals(JaErrorCode.RUN_OUTCOME_UNKNOWN, first.errorCode());
            assertEquals("B0400", first.code());
            assertTrue(first.getMessage().contains(batchId));
            assertTrue(first.getMessage().contains("unknown side-effect outcome"));

            StoredApprovalBatch unknown =
                    runtime2.sessionStore().findBatch(key, batchId).orElseThrow();
            assertEquals(ApprovalBatchStatus.OUTCOME_UNKNOWN, unknown.state());
            assertEquals("claim-crash", unknown.claimId());
            assertEquals(3L, unknown.batchVersion());
            assertEquals(ApprovalBatchStatus.OUTCOME_UNKNOWN,
                    runtime2.sessionStore().findOpenBatch(key).orElseThrow().state());

            JaException repeated = assertThrows(JaException.class, () -> session2.resume(runId));
            assertEquals("B0400", repeated.code());
            assertEquals(
                    3L,
                    runtime2.sessionStore().findBatch(key, batchId).orElseThrow().batchVersion());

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
            JaException abortBlocked = assertThrows(
                    JaException.class,
                    () -> runtime2.approvalCoordinator().abortWaiting(session2, "cancel"));
            assertEquals("B0400", abortBlocked.code());

            assertEquals(0, executions.get());
            assertEquals(2, runtime2.sessionStore().loadEntries(key).size());
            assertEquals(2, session2.tree().activePath().size());
        }

        try (AgentRuntime runtime3 = runtime(root, new ScriptedMockProvider(), refund)) {
            AgentSession session3 = runtime3.openSession(key);
            StoredApprovalBatch unknown =
                    runtime3.sessionStore().findBatch(key, batchId).orElseThrow();
            JaException direct = assertThrows(
                    JaException.class,
                    () -> ApprovalRecovery.verifyNotOrphanedExecuting(
                            runtime3.sessionStore(), key, unknown, NOW));
            assertEquals("B0400", direct.code());
            JaException afterRestart = assertThrows(
                    JaException.class, () -> session3.resume(runId));
            assertEquals("B0400", afterRestart.code());
            assertEquals(
                    3L,
                    runtime3.sessionStore().findBatch(key, batchId).orElseThrow().batchVersion());
            assertEquals(ApprovalBatchStatus.OUTCOME_UNKNOWN, unknown.state());
            assertEquals(0, executions.get());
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

    /** Builds a runtime backed by the persistent JSONL directory with deterministic clock/policy. */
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
