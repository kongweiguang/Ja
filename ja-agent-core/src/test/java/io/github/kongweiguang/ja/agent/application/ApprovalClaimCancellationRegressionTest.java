/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchView;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalDecision;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalPolicy;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalSubmission;
import io.github.kongweiguang.ja.agent.domain.approval.DefaultApprovalArgumentProjector;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.ApprovalClaim;
import io.github.kongweiguang.ja.agent.domain.session.DecisionWriteResult;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.StoredApprovalBatch;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.domain.tool.Tools;
import io.github.kongweiguang.ja.agent.infrastructure.store.JsonlSessionStore;
import io.github.kongweiguang.ja.agent.support.AgentTestSupport;
import io.github.kongweiguang.ja.agent.support.ScriptedMockProvider;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression coverage for cancellation after claim acquisition but before resumed dispatch.
 *
 * @author kongweiguang
 */
class ApprovalClaimCancellationRegressionTest {
    private static final Instant NOW = Instant.parse("2026-11-01T18:00:00Z");

    /**
     * A worker which starts after cancellation must close its acquired claim without executing tools.
     *
     * <p>The direct loop invocation deterministically places cancellation between claim acquisition
     * and the {@code WAITING_APPROVAL -> RUNNING} transition, which is the former orphan window.
     */
    @Test
    void cancellationBeforeResumeTransitionReconcilesAcquiredClaim(@TempDir Path directory)
            throws Exception {
        AtomicInteger executions = new AtomicInteger();
        AgentTool tool = Tools.define(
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
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueueToolCall(
                        "call-1",
                        "refund_order",
                        JsonObject.builder().put("orderId", "O-cancel").build());
        ApprovalPolicy policy = new ApprovalPolicy(
                Duration.ofHours(1), DefaultApprovalArgumentProjector.strictDefault(), "rev-cancel");
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .sessionStore(new JsonlSessionStore(directory.resolve("store")))
                .tool(tool)
                .clock(Clock.fixed(NOW, ZoneOffset.UTC))
                .approvalPolicy(policy)
                .build()) {
            SessionKey key = SessionKey.of("cancel-before-dispatch");
            AgentSession session = runtime.openSession(key);
            AgentRun publicRun = session.prompt("start cancellation race");
            ApprovalBatchView view = awaitPending(session);
            awaitWaiting(publicRun);
            DecisionWriteResult decision = runtime.sessionStore().recordDecision(
                    key,
                    new ApprovalSubmission(
                            view.approvals().getFirst().request().approvalId(),
                            view.expectedSessionVersion(),
                            ApprovalDecision.APPROVE,
                            "approved"),
                    "alice",
                    NOW);
            ApprovalClaim claim = runtime.sessionStore().claimReadyBatch(
                            key,
                            view.batchId(),
                            decision.batch().batchVersion(),
                            "claim-before-dispatch",
                            NOW)
                    .orElseThrow();
            DefaultAgentRun run = (DefaultAgentRun) publicRun;

            // Simulate the worker being scheduled, then cancellation winning before it enters resume.
            run.requestCancellationOnly("cancel before dispatch");
            runtime.loop().resume(run, claim);

            AgentResult result = publicRun.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(RunState.CANCELLED, result.state());
            assertEquals(0, executions.get());
            assertTrue(runtime.sessionStore().findOpenBatch(key).isEmpty());
            StoredApprovalBatch closed = runtime.sessionStore()
                    .findBatch(key, view.batchId())
                    .orElseThrow();
            assertEquals(ApprovalBatchStatus.COMPLETED, closed.state());
            assertEquals(1, runtime.sessionStore().loadEntries(key).stream()
                    .filter(entry -> entry.payload() instanceof JsonObject object
                            && object.get("type") instanceof io.github.kongweiguang.ja.ai.domain.json.JsonString type
                            && "tool-result".equals(type.value()))
                    .count());
        }
    }

    /** A duplicate decision behind a live remote claim returns a clean non-mutating handle. */
    @Test
    void duplicateDecisionAfterRemoteClaimDoesNotFabricateUnknownOutcome(@TempDir Path directory)
            throws Exception {
        Path root = directory.resolve("remote-duplicate");
        AtomicInteger executions = new AtomicInteger();
        AgentTool tool = Tools.define(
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
        ApprovalPolicy policy = new ApprovalPolicy(
                Duration.ofHours(1), DefaultApprovalArgumentProjector.strictDefault(), "rev-duplicate");
        SessionKey key = SessionKey.of("remote-duplicate");
        String batchId;
        long batchVersion;
        ApprovalSubmission duplicate;
        try (AgentRuntime owner = AgentTestSupport.runtime(new ScriptedMockProvider()
                        .enqueueToolCall(
                                "call-1",
                                "refund_order",
                                JsonObject.builder().put("orderId", "O-duplicate").build()))
                .sessionStore(new JsonlSessionStore(root))
                .tool(tool)
                .clock(Clock.fixed(NOW, ZoneOffset.UTC))
                .approvalPolicy(policy)
                .build()) {
            AgentSession session = owner.openSession(key);
            AgentRun run = session.prompt("start remote duplicate");
            ApprovalBatchView view = awaitPending(session);
            awaitWaiting(run);
            batchId = view.batchId();
            duplicate = new ApprovalSubmission(
                    view.approvals().getFirst().request().approvalId(),
                    view.expectedSessionVersion(),
                    ApprovalDecision.APPROVE,
                    "approved");
            DecisionWriteResult decision = owner.sessionStore().recordDecision(
                    key, duplicate, "alice", NOW);
            String claimId = "claim:" + owner.instanceId() + ":" + UUID.randomUUID()
                    + ":" + NOW.toEpochMilli();
            owner.sessionStore().claimReadyBatch(
                            key, batchId, decision.batch().batchVersion(), claimId, NOW)
                    .orElseThrow();
            batchVersion = owner.sessionStore().findBatch(key, batchId).orElseThrow().batchVersion();

            try (AgentRuntime other = AgentTestSupport.runtime(new ScriptedMockProvider())
                    .sessionStore(new JsonlSessionStore(root))
                    .tool(tool)
                    .clock(Clock.fixed(NOW, ZoneOffset.UTC))
                    .approvalPolicy(policy)
                    .build()) {
                AgentSession otherSession = other.openSession(key);
                AgentRun status = otherSession.resume(duplicate, "bob");

                // P2: (a) returned handle reflects non-terminal remote execution (NOT OUTCOME_UNKNOWN)
                assertEquals(run.runId(), status.runId());
                assertEquals(RunState.RUNNING, status.state());
                assertFalse(status.result().toCompletableFuture().isDone());
                StoredApprovalBatch stored = other.sessionStore()
                        .findBatch(key, batchId)
                        .orElseThrow();
                assertEquals(ApprovalBatchStatus.EXECUTING, stored.state());
                assertEquals(batchVersion, stored.batchVersion());
                assertEquals(0, executions.get());

                // P2: (b) session.findLiveOrSuspendedRun(runId) remains empty so subsequent local
                // session activity is never blocked once the remote run completes.
                assertTrue(otherSession.findLiveOrSuspendedRun(run.runId()).isEmpty());
            }
        }
    }

    /**
     * P2 regression: Runtime A suspends a batch (caching a local WAITING_APPROVAL handle),
     * Runtime B claims and begins executing it, then a duplicate decision submitted back through
     * Runtime A must return a non-owning RUNNING handle (NOT the stale WAITING_APPROVAL handle)
     * and evict the stale suspended cache entry.
     */
    @Test
    void duplicateDecisionOnOriginRuntimeEvictsStaleSuspendedHandle(@TempDir Path directory)
            throws Exception {
        Path root = directory.resolve("stale-handle-eviction");
        AtomicInteger executions = new AtomicInteger();
        AgentTool tool = Tools.define(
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
        ApprovalPolicy policy = new ApprovalPolicy(
                Duration.ofHours(1), DefaultApprovalArgumentProjector.strictDefault(), "rev-stale");
        SessionKey key = SessionKey.of("stale-handle-eviction");
        String batchId;
        ApprovalSubmission duplicate;
        String runId;

        // Runtime A: suspend the batch, caching a local WAITING_APPROVAL handle.
        try (AgentRuntime runtimeA = AgentTestSupport.runtime(new ScriptedMockProvider()
                        .enqueueToolCall(
                                "call-1",
                                "refund_order",
                                JsonObject.builder().put("orderId", "O-stale").build()))
                .sessionStore(new JsonlSessionStore(root))
                .tool(tool)
                .clock(Clock.fixed(NOW, ZoneOffset.UTC))
                .approvalPolicy(policy)
                .build()) {
            AgentSession sessionA = runtimeA.openSession(key);
            AgentRun runA = sessionA.prompt("start stale handle test");
            runId = runA.runId();
            ApprovalBatchView view = awaitPending(sessionA);
            awaitWaiting(runA);
            batchId = view.batchId();
            duplicate = new ApprovalSubmission(
                    view.approvals().getFirst().request().approvalId(),
                    view.expectedSessionVersion(),
                    ApprovalDecision.APPROVE,
                    "approved");

            // Verify Runtime A has a cached suspended handle.
            assertTrue(sessionA.findLiveOrSuspendedRun(runId).isPresent(),
                    "Runtime A should have a cached suspended handle");

            // Runtime B: record the decision and claim the batch for execution.
            try (AgentRuntime runtimeB = AgentTestSupport.runtime(new ScriptedMockProvider())
                    .sessionStore(new JsonlSessionStore(root))
                    .tool(tool)
                    .clock(Clock.fixed(NOW, ZoneOffset.UTC))
                    .approvalPolicy(policy)
                    .build()) {
                DecisionWriteResult decision = runtimeB.sessionStore().recordDecision(
                        key, duplicate, "bob", NOW);
                String claimId = "claim:" + runtimeB.instanceId() + ":" + UUID.randomUUID()
                        + ":" + NOW.toEpochMilli();
                runtimeB.sessionStore().claimReadyBatch(
                                key, batchId, decision.batch().batchVersion(), claimId, NOW)
                        .orElseThrow();

                // Verify the batch is now EXECUTING under Runtime B's claim.
                StoredApprovalBatch executing = runtimeB.sessionStore()
                        .findBatch(key, batchId)
                        .orElseThrow();
                assertEquals(ApprovalBatchStatus.EXECUTING, executing.state());

                // P2: Submit a duplicate decision back through Runtime A. Runtime A still has its
                // stale WAITING_APPROVAL handle cached, but the batch is confirmed executing on
                // Runtime B (a different instance). The coordinator must evict the stale handle
                // and return a non-owning RUNNING remote-status handle.
                AgentRun status = sessionA.resume(duplicate, "alice");

                assertEquals(runId, status.runId());
                assertEquals(RunState.RUNNING, status.state(),
                        "Must return RUNNING remote-status handle, not stale WAITING_APPROVAL");
                assertFalse(status.result().toCompletableFuture().isDone());

                // P2: The stale suspended handle must be evicted from Runtime A's cache.
                assertTrue(sessionA.findLiveOrSuspendedRun(runId).isEmpty(),
                        "Stale suspended handle must be evicted after confirmed remote execution");

                assertEquals(0, executions.get());
            }
        }
    }

    /** Waits until the durable pending approval view is visible. */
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

    /** Waits until the public handle reaches WAITING_APPROVAL. */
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
}
