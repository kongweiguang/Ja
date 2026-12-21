/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.stream.SequencedEvent;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchView;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalDecision;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalPolicy;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalSubmission;
import io.github.kongweiguang.ja.agent.domain.approval.DefaultApprovalArgumentProjector;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.DecisionWriteResult;
import io.github.kongweiguang.ja.agent.domain.session.StoredApprovalBatch;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.domain.tool.Tools;
import io.github.kongweiguang.ja.agent.support.AgentTestSupport;
import io.github.kongweiguang.ja.agent.support.ScriptedMockProvider;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Verifies that many concurrent approval submissions or resume calls produce exactly one exclusive
 * claim winner and execute the approved frozen batch exactly once.
 *
 * @author kongweiguang
 */
class ApprovalConcurrentResumeTest {
    private static final Instant NOW = Instant.parse("2026-09-01T14:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final int CONCURRENCY = 100;

    /** 100 concurrent submissions for one approval execute the tool once and emit one resume. */
    @Test
    void concurrentSubmissionsForOneApprovalExecuteToolExactlyOnce() throws Exception {
        AtomicInteger executions = new AtomicInteger();
        AgentTool refund = approvalTool(executions);
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueueToolCall(
                        "call-1",
                        "refund_order",
                        JsonObject.builder().put("orderId", "O-concurrent").build())
                .enqueueText("done");
        try (AgentRuntime runtime = runtime(provider, refund)) {
            AgentSession session = runtime.openSession();
            AgentRun run = session.prompt("concurrent approval");
            ApprovalBatchView view = awaitPending(session);
            awaitWaiting(run);
            String approvalId = view.approvals().getFirst().request().approvalId();
            long expectedSessionVersion = view.expectedSessionVersion();

            AtomicInteger successes = new AtomicInteger();
            AtomicInteger conflicts = new AtomicInteger();
            AtomicReference<Throwable> unexpected = new AtomicReference<>();
            CountDownLatch start = new CountDownLatch(1);
            List<Thread> threads = new ArrayList<>(CONCURRENCY);
            for (int index = 0; index < CONCURRENCY; index++) {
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
            joinAll(threads);

            assertNull(unexpected.get(), "unexpected concurrent failure: " + unexpected.get());
            assertTrue(successes.get() >= 1);
            assertEquals(CONCURRENCY, successes.get() + conflicts.get());
            AgentResult result = AgentTestSupport.await(run);
            assertEquals(RunState.COMPLETED, result.state());
            assertEquals("done", result.finalMessage().text());
            assertEquals(1, executions.get());
            List<ToolResultMessage> toolResults = AgentTestSupport.toolResults(session);
            assertEquals(1, toolResults.size());
            assertEquals("refunded", AgentTestSupport.text(toolResults.getFirst()));
            assertTrue(session.pendingApprovals().isEmpty());
            assertTrue(runtime.sessionStore().findOpenBatch(session.key()).isEmpty());

            StoredApprovalBatch stored = runtime.sessionStore()
                    .findBatch(session.key(), view.batchId())
                    .orElseThrow();
            assertEquals(ApprovalBatchStatus.COMPLETED, stored.state());
            assertNotNull(stored.claimId());
            assertEquals(
                    1,
                    events(run).stream()
                            .filter(AgentEvent.RunResumed.class::isInstance)
                            .count());
            assertEquals(
                    1,
                    events(run).stream()
                            .filter(AgentEvent.ApprovalResolved.class::isInstance)
                            .count());
        }
    }

    /** 100 concurrent resume calls on a ready batch claim once and run a single execution segment. */
    @Test
    void concurrentResumeReadyCallsClaimExactlyOnce() throws Exception {
        AtomicInteger executions = new AtomicInteger();
        AgentTool refund = approvalTool(executions);
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueueToolCall(
                        "call-1",
                        "refund_order",
                        JsonObject.builder().put("orderId", "O-ready").build())
                .enqueueText("done-ready");
        try (AgentRuntime runtime = runtime(provider, refund)) {
            AgentSession session = runtime.openSession();
            AgentRun run = session.prompt("ready batch");
            ApprovalBatchView view = awaitPending(session);
            awaitWaiting(run);
            String approvalId = view.approvals().getFirst().request().approvalId();
            DecisionWriteResult writeResult = runtime.sessionStore().recordDecision(
                    session.key(),
                    new ApprovalSubmission(
                            approvalId,
                            view.expectedSessionVersion(),
                            ApprovalDecision.APPROVE,
                            "ok"),
                    "alice",
                    CLOCK.instant());
            assertTrue(writeResult.ready());

            Queue<AgentRun> returned = new ConcurrentLinkedQueue<>();
            AtomicInteger missingBatch = new AtomicInteger();
            AtomicReference<Throwable> unexpected = new AtomicReference<>();
            CountDownLatch start = new CountDownLatch(1);
            List<Thread> threads = new ArrayList<>(CONCURRENCY);
            for (int index = 0; index < CONCURRENCY; index++) {
                threads.add(Thread.ofVirtual().start(() -> {
                    awaitLatch(start);
                    try {
                        AgentRun handle = session.resume(run.runId());
                        if (handle == null) {
                            unexpected.compareAndSet(
                                    null, new AssertionError("resume returned null handle"));
                        } else {
                            returned.add(handle);
                        }
                    } catch (JaException error) {
                        if (error.errorCode() == JaErrorCode.INVALID_ARGUMENT
                                && error.getMessage() != null
                                && error.getMessage().contains("No resumable approval batch found")) {
                            // The winner may already have committed COMPLETED while the final turn is
                            // still finishing; resumeReady only restores terminal run records.
                            missingBatch.incrementAndGet();
                        } else {
                            unexpected.compareAndSet(null, error);
                        }
                    } catch (Throwable error) {
                        unexpected.compareAndSet(null, error);
                    }
                }));
            }
            start.countDown();
            joinAll(threads);

            assertNull(unexpected.get(), "unexpected concurrent resume failure: " + unexpected.get());
            assertTrue(returned.size() >= 1);
            assertEquals(CONCURRENCY, returned.size() + missingBatch.get());
            assertTrue(returned.stream().allMatch(handle -> handle.runId().equals(run.runId())));
            AgentResult result = AgentTestSupport.await(run);
            assertEquals(RunState.COMPLETED, result.state());
            assertEquals("done-ready", result.finalMessage().text());
            assertEquals(1, executions.get());
            List<ToolResultMessage> toolResults = AgentTestSupport.toolResults(session);
            assertEquals(1, toolResults.size());
            assertEquals("refunded", AgentTestSupport.text(toolResults.getFirst()));
            assertTrue(runtime.sessionStore().findOpenBatch(session.key()).isEmpty());
            assertEquals(
                    1,
                    events(run).stream()
                            .filter(AgentEvent.RunResumed.class::isInstance)
                            .count());
            AgentRun restored = session.resume(run.runId());
            assertInstanceOf(RestoredAgentRun.class, restored);
            assertEquals(RunState.COMPLETED, restored.state());
        }
    }

    /** Builds a runtime with deterministic clock and approval policy. */
    private static AgentRuntime runtime(ScriptedMockProvider provider, AgentTool tool) {
        return AgentTestSupport.runtime(provider)
                .tool(tool)
                .clock(CLOCK)
                .approvalPolicy(new ApprovalPolicy(
                        Duration.ofHours(1),
                        DefaultApprovalArgumentProjector.strictDefault(),
                        "rev-concurrent"))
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

    /** Joins every virtual thread with a bounded wait so a stuck worker fails the test. */
    private static void joinAll(List<Thread> threads) throws InterruptedException {
        for (Thread thread : threads) {
            thread.join(10_000L);
            assertFalse(thread.isAlive(), "concurrent worker did not finish");
        }
    }

    /** Awaits a start latch while preserving interruption. */
    private static void awaitLatch(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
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

    /** Returns the replayable event history of one run. */
    private static List<AgentEvent> events(AgentRun run) {
        return run.events().historySince(0).stream()
                .map(SequencedEvent::event)
                .toList();
    }
}
