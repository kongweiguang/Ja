/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.domain.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.domain.stream.EventStream;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchView;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalDecision;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalPolicy;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalSubmission;
import io.github.kongweiguang.ja.agent.domain.approval.DefaultApprovalArgumentProjector;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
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
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Real end-to-end regression test for P1-04 using a real advancing clock: a slow post-tool model
 * turn whose execution lease is continuously renewed by the live segment heartbeat CANNOT be
 * taken over by a second runtime's {@code resumeReady()} — even after the original lease deadline
 * has genuinely passed.
 *
 * <p>P2-02: This test is fully deterministic. The slow post-tool model turn is gated by
 * {@link CountDownLatch}es rather than fixed {@code Thread.sleep} delays:
 * <ol>
 *   <li>{@code postToolTurnStarted} fires when the post-tool model request begins.</li>
 *   <li>The test polls with a bounded deadline until the durable post-tool checkpoint exists
 *       AND {@code postToolTurnStarted} has fired.</li>
 *   <li>{@code releasePostToolTurn} holds the model turn open while the test verifies the
 *       heartbeat advanced the lease and Runtime B's takeover is rejected.</li>
 * </ol>
 *
 * @author kongweiguang
 */
class RunSegmentHeartbeatEndToEndTest {
    private static final long AWAIT_TIMEOUT_SECONDS = 10;

    /**
     * JSONL E2E with real advancing clock: heartbeat genuinely advances the lease past the
     * initial deadline, preventing Runtime B's takeover. The slow post-tool turn is gated by
     * latches, eliminating all fixed-delay assumptions.
     */
    @Test
    void jsonlAdvancingClockHeartbeatProtectsSlowPostToolTurn(@TempDir Path directory)
            throws Exception {
        Path root = directory.resolve("e2e-advancing-clock");
        SessionKey key = SessionKey.of("e2e-advancing-clock");
        Duration shortLease = Duration.ofMillis(300);
        AtomicInteger toolExecutions = new AtomicInteger();
        CountDownLatch postToolTurnStarted = new CountDownLatch(1);
        CountDownLatch releasePostToolTurn = new CountDownLatch(1);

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

        // Turn 1 returns the tool call immediately. Turn 2 (post-tool) signals
        // postToolTurnStarted then blocks on releasePostToolTurn before returning text.
        ScriptedMockProvider scripted = new ScriptedMockProvider()
                .enqueueToolCall(
                        "call-1",
                        "refund_order",
                        JsonObject.builder().put("orderId", "O-adv").build())
                .enqueueText("final answer");
        ModelProvider providerA = new LatchGatedProvider(
                scripted, 2, postToolTurnStarted, releasePostToolTurn);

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
            // (post-tool checkpoint) -> gated post-tool model turn.
            sessionA.resume(
                    new ApprovalSubmission(
                            view.approvals().getFirst().request().approvalId(),
                            view.expectedSessionVersion(),
                            ApprovalDecision.APPROVE,
                            "approved"),
                    "alice");

            // Poll with a bounded deadline until the tool has executed exactly once.
            awaitCondition(
                    () -> toolExecutions.get() >= 1,
                    "tool execution");
            assertEquals(1, toolExecutions.get(), "Tool must execute exactly once");

            // Poll until the durable post-tool checkpoint exists AND the gated post-tool model
            // turn has actually started. This replaces the brittle Thread.sleep(150) that
            // assumed both events completed within a fixed window.
            awaitCondition(
                    () -> postToolTurnStarted.getCount() == 0
                            && runtimeA.sessionStore()
                                    .findRun(key, runId)
                                    .map(stored -> stored.executionLeaseExpiresAt() != null)
                                    .orElse(false),
                    "durable post-tool checkpoint and post-tool turn start");

            // Record the current durable lease deadline as the "initial" deadline.
            StoredRun storedAfterCheckpoint = runtimeA.sessionStore()
                    .findRun(key, runId)
                    .orElseThrow();
            assertNotNull(storedAfterCheckpoint.executionLeaseExpiresAt(),
                    "Run must have a durable execution lease");
            initialLeaseDeadline = storedAfterCheckpoint.executionLeaseExpiresAt();

            // Poll with a bounded deadline until the real clock has genuinely passed the initial
            // lease deadline AND the durable lease has advanced past it. This proves the
            // heartbeat is actively renewing — no fixed sleep is involved.
            awaitCondition(
                    () -> {
                        if (!Clock.systemUTC().instant().isAfter(initialLeaseDeadline)) {
                            return false;
                        }
                        return runtimeA.sessionStore()
                                .findRun(key, runId)
                                .map(stored -> stored.executionLeaseExpiresAt() != null
                                        && stored.executionLeaseExpiresAt()
                                                .isAfter(initialLeaseDeadline))
                                .orElse(false);
                    },
                    "heartbeat lease renewal past initial deadline");

            // Verify the durable lease genuinely advanced past the initial deadline.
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

            // Release the gated post-tool turn and assert clean completion.
            releasePostToolTurn.countDown();
            AgentResult resultA = runA.result().toCompletableFuture().get(15, TimeUnit.SECONDS);
            assertEquals(RunState.COMPLETED, resultA.state());
            assertEquals(1, toolExecutions.get(), "Tool must execute exactly once total");
        } finally {
            // Ensure the gated turn is released even on failure so virtual threads do not leak.
            releasePostToolTurn.countDown();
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
            // path before commitBatch. Poll past the lease duration with a bounded deadline,
            // continuously verifying the run remains WAITING_APPROVAL — a stray heartbeat tick
            // must never cancel it. This replaces the fixed Thread.sleep(500).
            Instant leaseBoundary = Clock.systemUTC().instant().plus(shortLease.multipliedBy(3));
            awaitCondition(
                    () -> {
                        if (run.state() != RunState.WAITING_APPROVAL) {
                            return false;
                        }
                        return Clock.systemUTC().instant().isAfter(leaseBoundary);
                    },
                    "suspended run to remain WAITING_APPROVAL past the lease boundary");

            // Final assertions: the run must still be WAITING_APPROVAL — NOT cancelled.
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

    /**
     * Polls a condition with a bounded deadline, replacing fixed-delay assumptions.
     *
     * <p>Every scheduling assumption in this test goes through this helper: the condition itself
     * encodes the real invariant (durable checkpoint exists, latch fired, clock passed deadline,
     * lease advanced), and the bounded deadline only guards against infinite hangs.
     */
    private static void awaitCondition(BooleanSupplier condition, String description)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(AWAIT_TIMEOUT_SECONDS);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(10);
        }
        fail("Timed out waiting for: " + description);
    }

    /**
     * Decorates a {@link ModelProvider} so that one specific request index is gated by latches.
     *
     * <p>When the gated request arrives, {@code started} is counted down and the delegate call
     * blocks until {@code release} is counted down. This lets the test hold a model turn open
     * across lease-boundary assertions without any fixed sleep, then release it deterministically.
     * All other requests delegate immediately.
     */
    private static final class LatchGatedProvider implements ModelProvider {
        private final ModelProvider delegate;
        private final int gatedRequestIndex;
        private final CountDownLatch started;
        private final CountDownLatch release;
        private final AtomicInteger requestCount = new AtomicInteger();

        private LatchGatedProvider(
                ModelProvider delegate,
                int gatedRequestIndex,
                CountDownLatch started,
                CountDownLatch release) {
            this.delegate = delegate;
            this.gatedRequestIndex = gatedRequestIndex;
            this.started = started;
            this.release = release;
        }

        @Override
        public String api() {
            return delegate.api();
        }

        @Override
        public boolean supports(ModelRef model) {
            return delegate.supports(model);
        }

        @Override
        public ModelCapabilities capabilities(ModelRef model) {
            return delegate.capabilities(model);
        }

        @Override
        public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                CompletionRequest request, CancellationToken cancellation) {
            int index = requestCount.incrementAndGet();
            if (index == gatedRequestIndex) {
                started.countDown();
                try {
                    if (!release.await(AWAIT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                        throw JaException.providerError(
                                "Timed out waiting for test to release gated model turn",
                                false, null, null);
                    }
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw JaException.cancelled("Gated model turn was interrupted", error);
                }
            }
            return delegate.stream(request, cancellation);
        }
    }
}
