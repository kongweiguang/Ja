/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchView;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalDecision;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalSubmission;
import io.github.kongweiguang.ja.agent.domain.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunContext;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.SessionBusyException;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.domain.tool.Tools;
import io.github.kongweiguang.ja.agent.support.AgentTestSupport;
import io.github.kongweiguang.ja.agent.support.ScriptedMockProvider;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Verifies the session execution slot lifecycle across active execution, waiting approval,
 * resumed execution, and idle waiting.
 *
 * @author kongweiguang
 */
class SessionExecutionSlotReleaseTest {
    /** Suspension frees the slot and approval resume reclaims it until the run becomes terminal. */
    @Test
    void activeRunSlotIsReleasedOnSuspensionAndReclaimedOnResume() throws Exception {
        AtomicInteger executions = new AtomicInteger();
        CountDownLatch toolStarted = new CountDownLatch(1);
        CountDownLatch releaseTool = new CountDownLatch(1);
        AgentTool refund = Tools.define(
                "refund_order",
                "approval-gated blocking tool",
                permissiveSchema(),
                ToolFlags.builder().requiresApproval(true).build(),
                (context, arguments, cancellation, updates) -> {
                    executions.incrementAndGet();
                    toolStarted.countDown();
                    CompletableFuture<ToolResult> result = new CompletableFuture<>();
                    Thread.ofVirtual().start(() -> {
                        await(releaseTool);
                        result.complete(ToolResult.text("refunded"));
                    });
                    return result;
                });
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueueToolCall(
                        "call-1",
                        "refund_order",
                        JsonObject.builder().put("orderId", "O-slot").build())
                .enqueueText("done");
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider).tool(refund).build()) {
            AgentSession session = runtime.openSession();
            AgentRun run = session.prompt("start blocked refund");
            ApprovalBatchView view = awaitPending(session);
            awaitCondition(
                    () -> run.state() == RunState.WAITING_APPROVAL && session.activeRun().isEmpty(),
                    5_000,
                    "waiting run must release the active slot");

            long started = System.nanoTime();
            session.waitForIdle();
            assertTrue(
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 1_000,
                    "waitForIdle must not wait while the run is suspended");

            AgentRun resumed = session.resume(
                    new ApprovalSubmission(
                            view.approvals().getFirst().request().approvalId(),
                            view.expectedSessionVersion(),
                            ApprovalDecision.APPROVE,
                            "approved"),
                    "alice");
            assertSame(run, resumed);
            assertTrue(toolStarted.await(5, TimeUnit.SECONDS), "resumed tool did not start");
            awaitCondition(
                    () -> session.activeRun().isPresent()
                            && session.activeRun().get().runId().equals(run.runId()),
                    5_000,
                    "resume must reclaim the active execution slot");
            assertThrows(SessionBusyException.class, () -> session.prompt("busy during resume"));

            CountDownLatch idleReturned = new CountDownLatch(1);
            Thread idleThread = Thread.ofVirtual().start(() -> {
                session.waitForIdle();
                idleReturned.countDown();
            });
            assertFalse(
                    idleReturned.await(150, TimeUnit.MILLISECONDS),
                    "waitForIdle must wait while the resumed run occupies the slot");

            releaseTool.countDown();
            AgentResult result = AgentTestSupport.await(run);
            assertEquals(RunState.COMPLETED, result.state());
            assertEquals("done", result.finalMessage().text());
            assertEquals(1, executions.get());
            assertTrue(idleReturned.await(5, TimeUnit.SECONDS), "waitForIdle did not observe terminal slot release");
            idleThread.join(5_000);
            assertTrue(session.activeRun().isEmpty());
            List<ToolResultMessage> toolResults = AgentTestSupport.toolResults(session);
            assertEquals(1, toolResults.size());
            assertFalse(toolResults.getFirst().isError());
        } finally {
            releaseTool.countDown();
        }
    }

    /** waitForIdle blocks while a run actively executes a model request and returns after completion. */
    @Test
    void waitForIdleWaitsForExecutingRunUntilTerminal() throws Exception {
        CountDownLatch requestStarted = new CountDownLatch(1);
        CountDownLatch releaseRequest = new CountDownLatch(1);
        AgentMiddleware blocking = new AgentMiddleware() {
            @Override
            public CompletionRequest prepareRequest(RunContext context, CompletionRequest request) {
                requestStarted.countDown();
                await(releaseRequest);
                return request;
            }
        };
        ScriptedMockProvider provider = new ScriptedMockProvider().enqueueText("completed");
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider).middleware(blocking).build()) {
            AgentSession session = runtime.openSession();
            AgentRun run = session.prompt(UserMessage.text("blocking prompt"));
            assertTrue(requestStarted.await(5, TimeUnit.SECONDS));
            assertTrue(session.activeRun().isPresent());
            assertSame(run, session.activeRun().orElseThrow());

            CountDownLatch idleReturned = new CountDownLatch(1);
            Thread idleThread = Thread.ofVirtual().start(() -> {
                session.waitForIdle();
                idleReturned.countDown();
            });
            assertFalse(
                    idleReturned.await(150, TimeUnit.MILLISECONDS),
                    "waitForIdle returned before the active run finished");

            releaseRequest.countDown();
            AgentResult result = AgentTestSupport.await(run);
            assertEquals(RunState.COMPLETED, result.state());
            assertTrue(idleReturned.await(5, TimeUnit.SECONDS), "waitForIdle did not return after completion");
            idleThread.join(5_000);
            assertTrue(session.activeRun().isEmpty());

            long started = System.nanoTime();
            session.waitForIdle();
            assertTrue(
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 1_000,
                    "idle session waitForIdle should return immediately");
        } finally {
            releaseRequest.countDown();
        }
    }

    /** Returns a permissive object schema accepting arbitrary arguments. */
    private static JsonObject permissiveSchema() {
        return JsonObject.builder()
                .put("type", "object")
                .put("properties", JsonObject.empty())
                .put("additionalProperties", true)
                .build();
    }

    /** Waits deterministically for a pending approval view to become visible. */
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
        fail(message);
    }

    /** Waits for a latch while preserving interruption as a test failure. */
    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            fail("Interrupted while waiting on latch");
        }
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
}
