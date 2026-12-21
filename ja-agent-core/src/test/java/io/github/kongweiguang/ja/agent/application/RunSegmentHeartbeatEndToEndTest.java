/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchView;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalDecision;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalPolicy;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalSubmission;
import io.github.kongweiguang.ja.agent.domain.approval.DefaultApprovalArgumentProjector;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionStore;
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
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Real end-to-end regression test for P1-04 using a real advancing clock: a slow post-tool model
 * turn whose execution lease is continuously renewed by the live segment heartbeat CANNOT be
 * taken over by a second runtime's {@code resumeReady()} — even after the original lease deadline
 * has genuinely passed.
 *
 * <p>Unlike a fixed-clock test (which could pass without any renewal), this test:
 * <ol>
 *   <li>Uses {@link Clock#systemUTC()} with a short lease (300ms).</li>
 *   <li>Records the initial lease deadline after the post-tool checkpoint commits.</li>
 *   <li>Waits PAST the initial lease deadline (>2x the lease) while Runtime A's slow turn runs.</li>
 *   <li>Asserts the durable {@code executionLeaseExpiresAt} has genuinely advanced past the
 *       initial deadline (proving the heartbeat is actively renewing).</li>
 *   <li>Asserts Runtime B's {@code resumeReady()} is rejected after the initial deadline passed.</li>
 * </ol>
 *
 * @author kongweiguang
 */
class RunSegmentHeartbeatEndToEndTest {

    /**
     * JSONL E2E with real advancing clock: heartbeat genuinely advances the lease past the
     * initial deadline, preventing Runtime B's takeover.
     */
    @Test
    void jsonlAdvancingClockHeartbeatProtectsSlowPostToolTurn(@TempDir Path directory)
            throws Exception {
        Path root = directory.resolve("e2e-advancing-clock");
        SessionKey key = SessionKey.of("e2e-advancing-clock");
        Duration shortLease = Duration.ofMillis(300);
        Duration slowTurnDelay = Duration.ofMillis(2_000);
        AtomicInteger toolExecutions = new AtomicInteger();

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
                    toolExecutions.incrementAndGet();
                    return CompletableFuture.completedFuture(ToolResult.text("refunded"));
                });

        ApprovalPolicy policy = new ApprovalPolicy(
                Duration.ofHours(1), DefaultApprovalArgumentProjector.strictDefault(), "rev-adv");

        ScriptedMockProvider providerA = new ScriptedMockProvider()
                .enqueueToolCall(
                        "call-1",
                        "refund_order",
                        JsonObject.builder().put("orderId", "O-adv").build())
                .enqueueDelay(slowTurnDelay)
                .enqueueText("final answer");

        String runId;
        Instant initialLeaseDeadline;
        try (AgentRuntime runtimeA = AgentTestSupport.runtime(providerA)
                .sessionStore(new JsonlSessionStore(root))
                .tool(tool)
                .clock(Clock.systemUTC())
                .approvalPolicy(policy)
                .executingClaimLease(shortLease)
                .build()) {
            AgentSession sessionA = runtimeA.openSession(key);
            AgentRun runA = sessionA.prompt("start advancing clock test");
            runId = runA.runId();

            ApprovalBatchView view = awaitPending(sessionA);
            awaitWaiting(runA);

            // Approve through Runtime A. This triggers: claim -> tool exec -> completeBatch
            // (post-tool checkpoint) -> slow next model turn.
            sessionA.resume(
                    new ApprovalSubmission(
                            view.approvals().getFirst().request().approvalId(),
                            view.expectedSessionVersion(),
                            ApprovalDecision.APPROVE,
                            "approved"),
                    "alice");

            // Wait for the tool to execute and the post-tool checkpoint to commit.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (System.nanoTime() < deadline && toolExecutions.get() < 1) {
                Thread.sleep(10);
            }
            assertEquals(1, toolExecutions.get(), "Tool must execute exactly once");

            // Wait for the post-tool checkpoint and the start of the slow model turn.
            // The heartbeat should now be actively renewing the lease.
            Thread.sleep(150);

            // Record the current durable lease deadline as the "initial" deadline.
            StoredRun storedAfterCheckpoint = runtimeA.sessionStore()
                    .findRun(key, runId)
                    .orElseThrow();
            assertNotNull(storedAfterCheckpoint.executionLeaseExpiresAt(),
                    "Run must have a durable execution lease");
            initialLeaseDeadline = storedAfterCheckpoint.executionLeaseExpiresAt();

            // Wait PAST the initial lease deadline (>2x the 300ms lease = 650ms+).
            // During this time, Runtime A's slow model turn (2s) is still executing and the
            // heartbeat must keep renewing the lease.
            long waitMillis = Math.max(650L,
                    initialLeaseDeadline.toEpochMilli() - System.currentTimeMillis() + 350L);
            Thread.sleep(waitMillis);

            // Assert the durable lease has GENUINELY advanced past the initial deadline.
            // This proves the heartbeat is actively renewing — a fixed-clock test could not
            // distinguish renewal from an unelapsed clock.
            StoredRun storedAfterWait = runtimeA.sessionStore()
                    .findRun(key, runId)
                    .orElseThrow();
            Instant currentLeaseDeadline = storedAfterWait.executionLeaseExpiresAt();
            assertNotNull(currentLeaseDeadline);
            assertTrue(currentLeaseDeadline.isAfter(initialLeaseDeadline),
                    "Heartbeat must advance the durable lease past the initial deadline: "
                            + "initial=" + initialLeaseDeadline + " current=" + currentLeaseDeadline);

            // Runtime B attempts takeover AFTER the initial lease deadline has passed.
            // The live heartbeat must prevent this.
            try (AgentRuntime runtimeB = AgentTestSupport.runtime(new ScriptedMockProvider())
                    .sessionStore(new JsonlSessionStore(root))
                    .tool(tool)
                    .clock(Clock.systemUTC())
                    .approvalPolicy(policy)
                    .executingClaimLease(shortLease)
                    .build()) {
                AgentSession sessionB = runtimeB.openSession(key);
                try {
                    AgentRun statusB = sessionB.resume(runId);
                    // If a handle is returned, it must be non-owning (no local execution slot).
                    assertNotNull(statusB);
                    assertTrue(sessionB.activeRun().isEmpty(),
                            "Runtime B must not hold an active local execution slot");
                } catch (JaException expected) {
                    // Conflict/busy rejection is the expected outcome.
                    assertTrue(
                            expected.getMessage().contains("executing")
                                    || expected.getMessage().contains("ownership")
                                    || expected.getMessage().contains("remote")
                                    || expected.getMessage().contains("lease")
                                    || expected.getMessage().contains("running"),
                            "Unexpected exception: " + expected.getMessage());
                }
                assertEquals(1, toolExecutions.get(),
                        "Runtime B must not trigger duplicate tool execution");
            }

            // Let Runtime A's slow turn complete.
            AgentResult resultA = runA.result().toCompletableFuture().get(15, TimeUnit.SECONDS);
            assertEquals(RunState.COMPLETED, resultA.state());
            assertEquals(1, toolExecutions.get(), "Tool must execute exactly once total");
        }
    }

    /**
     * Regression: suspending a run while a segment heartbeat is active must NEVER cancel the
     * suspended WAITING_APPROVAL run. The suspend path stops the heartbeat under the lifecycle
     * lock before committing, and the heartbeat rejection handler checks state under the same
     * lock before concluding ownership was lost.
     */
    @Test
    void suspensionWithActiveHeartbeatNeverCancelsSuspendedRun(@TempDir Path directory)
            throws Exception {
        Path root = directory.resolve("suspension-heartbeat-race");
        SessionKey key = SessionKey.of("suspension-heartbeat-race");
        Duration shortLease = Duration.ofMillis(200);
        AtomicInteger toolExecutions = new AtomicInteger();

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
                    toolExecutions.incrementAndGet();
                    return CompletableFuture.completedFuture(ToolResult.text("refunded"));
                });

        ApprovalPolicy policy = new ApprovalPolicy(
                Duration.ofHours(1), DefaultApprovalArgumentProjector.strictDefault(), "rev-susp");

        // Provider that returns a tool call requiring approval, then would continue if resumed.
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueueToolCall(
                        "call-1",
                        "refund_order",
                        JsonObject.builder().put("orderId", "O-susp").build())
                .enqueueText("after approval");

        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .sessionStore(new JsonlSessionStore(root))
                .tool(tool)
                .clock(Clock.systemUTC())
                .approvalPolicy(policy)
                .executingClaimLease(shortLease)
                .build()) {
            AgentSession session = runtime.openSession(key);
            AgentRun run = session.prompt("start suspension race test");

            ApprovalBatchView view = awaitPending(session);
            awaitWaiting(run);

            // The run is now WAITING_APPROVAL. The segment heartbeat was stopped by the suspend
            // path before commitBatch. Wait longer than the lease to give any stray heartbeat
            // tick a chance to fire and wrongly cancel.
            Thread.sleep(500);

            // The run must still be WAITING_APPROVAL — NOT cancelled.
            assertEquals(RunState.WAITING_APPROVAL, run.state(),
                    "Suspended run must NOT be cancelled by a stray heartbeat tick");

            // Verify the durable state is also WAITING_APPROVAL.
            StoredRun durable = runtime.sessionStore().findRun(key, run.runId()).orElseThrow();
            assertEquals(RunState.WAITING_APPROVAL, durable.state());

            // Cast to verify no cancellation was requested on the local handle.
            if (run instanceof DefaultAgentRun defaultRun) {
                assertTrue(!defaultRun.cancellation().isCancelled(),
                        "Suspended run must not have cancellation requested");
            }

            assertEquals(0, toolExecutions.get(), "Tool must not have executed yet");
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
