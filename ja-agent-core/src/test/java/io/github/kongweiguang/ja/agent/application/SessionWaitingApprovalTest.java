/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchView;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalDecision;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalSubmission;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalView;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Verifies waiting-approval session semantics: slot release, busy rejection, idempotent retries,
 * denial continuation, and abort closure of frozen tool batches.
 *
 * @author kongweiguang
 */
class SessionWaitingApprovalTest {
    /** A waiting run releases the slot, blocks conflicting work, then resumes once approved. */
    @Test
    void waitingApprovalReleasesSlotRejectsConflictingWorkAndResumes() throws Exception {
        AtomicInteger executions = new AtomicInteger();
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueueToolCall(
                        "call-1",
                        "refund_order",
                        JsonObject.builder().put("orderId", "O-1").build())
                .enqueueText("done");
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .tool(approvalTool("refund_order", executions))
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun run = session.prompt(UserMessage.text("please refund"), "wait-op");
            ApprovalBatchView view = awaitPending(session);
            awaitCondition(
                    () -> run.state() == RunState.WAITING_APPROVAL && session.activeRun().isEmpty(),
                    5_000,
                    "run did not enter waiting approval and release its execution slot");

            assertEquals(RunState.WAITING_APPROVAL, run.state());
            assertFalse(run.result().toCompletableFuture().isDone());
            long started = System.nanoTime();
            session.waitForIdle();
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            assertTrue(elapsedMillis < 1_000, "waitForIdle must return immediately while suspended");

            int entriesBeforeRetry = session.tree().allEntries().size();
            AgentRun retry = session.prompt(UserMessage.text("ignored retry payload"), "wait-op");
            assertSame(run, retry, "same operation key must return the waiting handle");
            assertEquals(entriesBeforeRetry, session.tree().allEntries().size());

            assertThrows(SessionBusyException.class, () -> session.prompt("conflicting prompt"));
            assertThrows(SessionBusyException.class, () -> session.compact());
            assertThrows(SessionBusyException.class, () -> session.branch("missing-entry"));
            assertThrows(SessionBusyException.class, () -> session.steer("conflicting steer"));
            assertThrows(SessionBusyException.class, () -> session.followUp("conflicting follow-up"));

            ApprovalView approval = view.approvals().getFirst();
            AgentRun resumed = session.resume(
                    new ApprovalSubmission(
                            approval.request().approvalId(),
                            view.expectedSessionVersion(),
                            ApprovalDecision.APPROVE,
                            "looks good"),
                    "alice");
            assertSame(run, resumed);
            AgentResult result = AgentTestSupport.await(resumed);

            assertEquals(RunState.COMPLETED, result.state());
            assertEquals("done", result.finalMessage().text());
            assertEquals(1, executions.get());
            assertTrue(session.pendingApprovals().isEmpty());
            assertTrue(session.activeRun().isEmpty());
        }
    }

    /** Denying an approval executes nothing and feeds an error tool result back to the next model turn. */
    @Test
    void deniedApprovalContinuesRunWithErrorToolResult() throws Exception {
        AtomicInteger executions = new AtomicInteger();
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueueToolCall(
                        "call-1",
                        "refund_order",
                        JsonObject.builder().put("orderId", "O-deny").build())
                .enqueueText("after-deny");
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .tool(approvalTool("refund_order", executions))
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun run = session.prompt("deny this refund");
            ApprovalBatchView view = awaitPending(session);
            ApprovalView approval = view.approvals().getFirst();

            AgentRun resumed = session.resume(
                    new ApprovalSubmission(
                            approval.request().approvalId(),
                            view.expectedSessionVersion(),
                            ApprovalDecision.DENY,
                            "not allowed"),
                    "alice");
            AgentResult result = AgentTestSupport.await(resumed);

            assertEquals(RunState.COMPLETED, result.state());
            assertEquals("after-deny", result.finalMessage().text());
            assertEquals(0, executions.get());
            List<ToolResultMessage> toolResults = AgentTestSupport.toolResults(session);
            assertEquals(1, toolResults.size());
            assertTrue(toolResults.getFirst().isError());
            assertTrue(AgentTestSupport.text(toolResults.getFirst()).contains("not allowed"));
            var storedRun = session.store().findRun(session.key(), run.runId()).orElseThrow();
            assertEquals(RunState.COMPLETED, storedRun.state());
        }
    }

    /** Aborting a waiting session cancels the batch, closes visible calls, and leaves the session reusable. */
    @Test
    void abortWaitingClosesBatchAndAllowsNextPrompt() throws Exception {
        AtomicInteger executions = new AtomicInteger();
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueueToolCall(
                        "call-1",
                        "refund_order",
                        JsonObject.builder().put("orderId", "O-abort").build())
                .enqueueText("next-done");
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .tool(approvalTool("refund_order", executions))
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun run = session.prompt(UserMessage.text("cancel this refund"), "cancel-op");
            awaitPending(session);
            awaitCondition(
                    () -> run.state() == RunState.WAITING_APPROVAL,
                    5_000,
                    "run did not reach waiting approval");

            session.abort("user cancelled");

            AgentResult result = AgentTestSupport.await(run);
            assertEquals(RunState.CANCELLED, result.state());
            assertEquals(0, executions.get());
            assertTrue(session.pendingApprovals().isEmpty());
            assertTrue(session.activeRun().isEmpty());
            assertTrue(runtime.sessionStore().findOpenBatch(session.key()).isEmpty());

            List<ToolResultMessage> toolResults = AgentTestSupport.toolResults(session);
            assertEquals(1, toolResults.size());
            assertEquals("call-1", toolResults.getFirst().toolCallId());
            assertTrue(toolResults.getFirst().isError());
            assertTrue(AgentTestSupport.text(toolResults.getFirst()).contains("cancelled"));

            AgentRun retried = session.prompt(UserMessage.text("cancel this refund"), "cancel-op");
            AgentResult retriedResult = AgentTestSupport.await(retried);
            assertEquals(RunState.CANCELLED, retriedResult.state());
            assertEquals(run.runId(), retriedResult.runId());
            assertEquals(0, executions.get());

            AgentResult next = AgentTestSupport.await(session.prompt("next prompt"));
            assertEquals(RunState.COMPLETED, next.state());
            assertEquals("next-done", next.finalMessage().text());
        }
    }

    /** Defines one approval-requiring tool which increments the execution counter and returns text. */
    private static AgentTool approvalTool(String name, AtomicInteger executions) {
        return Tools.define(
                name,
                "approval-gated test tool",
                JsonObject.builder()
                        .put("type", "object")
                        .put("properties", JsonObject.empty())
                        .put("additionalProperties", true)
                        .build(),
                ToolFlags.builder().requiresApproval(true).build(),
                (context, arguments, cancellation, updates) -> {
                    executions.incrementAndGet();
                    return CompletableFuture.completedFuture(ToolResult.text(name + "-ok"));
                });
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
