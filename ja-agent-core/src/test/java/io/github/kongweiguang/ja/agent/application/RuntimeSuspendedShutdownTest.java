/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchView;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalDecision;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalSubmission;
import io.github.kongweiguang.ja.agent.domain.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunContext;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.StoredApprovalBatch;
import io.github.kongweiguang.ja.agent.domain.session.StoredRun;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.domain.tool.Tools;
import io.github.kongweiguang.ja.agent.infrastructure.store.InMemorySessionStore;
import io.github.kongweiguang.ja.agent.support.AgentTestSupport;
import io.github.kongweiguang.ja.agent.support.ScriptedMockProvider;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Verifies runtime and session shutdown semantics for suspended approval runs across restart.
 *
 * @author kongweiguang
 */
class RuntimeSuspendedShutdownTest {
    /** Runtime closure detaches a waiting run without cancelling its durable batch; restart resumes it. */
    @Test
    void runtimeClosePreservesWaitingApprovalAndResumesAfterRestart() throws Exception {
        InMemorySessionStore store = new InMemorySessionStore();
        SessionKey key = SessionKey.of("shutdown-waiting");
        AtomicInteger executions = new AtomicInteger();
        AgentTool refund = approvalTool("refund_order", executions);
        String runId;
        String approvalId;
        long expectedSessionVersion;
        try (AgentRuntime runtime1 = AgentTestSupport.runtime(
                        new ScriptedMockProvider()
                                .enqueueToolCall(
                                        "call-1",
                                        "refund_order",
                                        JsonObject.builder().put("orderId", "O-shutdown").build()))
                .sessionStore(store)
                .tool(refund)
                .build()) {
            AgentSession session = runtime1.openSession(key);
            AgentRun run = session.prompt("start approval wait");
            ApprovalBatchView view = awaitPending(session);
            awaitCondition(
                    () -> run.state() == RunState.WAITING_APPROVAL,
                    5_000,
                    "run did not reach waiting approval before shutdown");
            runId = run.runId();
            approvalId = view.approvals().getFirst().request().approvalId();
            expectedSessionVersion = view.expectedSessionVersion();
            assertEquals(2, session.tree().allEntries().size());
        }

        StoredApprovalBatch persistedBatch = store.findOpenBatch(key).orElseThrow();
        assertEquals(ApprovalBatchStatus.WAITING, persistedBatch.state());
        StoredRun persistedRun = store.findRun(key, runId).orElseThrow();
        assertEquals(RunState.WAITING_APPROVAL, persistedRun.state());
        assertEquals(2, store.loadEntries(key).size());
        assertEquals(0, executions.get());

        try (AgentRuntime runtime2 = AgentTestSupport.runtime(
                        new ScriptedMockProvider().enqueueText("done-after-restart"))
                .sessionStore(store)
                .tool(refund)
                .build()) {
            AgentSession resumedSession = runtime2.openSession(key);
            assertTrue(resumedSession.activeRun().isEmpty());
            ApprovalBatchView recovered = resumedSession.pendingApprovals().orElseThrow();
            assertEquals(approvalId, recovered.approvals().getFirst().request().approvalId());

            AgentRun resumed = resumedSession.resume(
                    new ApprovalSubmission(
                            approvalId,
                            expectedSessionVersion,
                            ApprovalDecision.APPROVE,
                            "resume after shutdown"),
                    "alice");
            assertEquals(runId, resumed.runId());
            AgentResult result = AgentTestSupport.await(resumed);
            assertEquals(RunState.COMPLETED, result.state());
            assertEquals("done-after-restart", result.finalMessage().text());
            assertEquals(1, executions.get());
            assertTrue(resumedSession.pendingApprovals().isEmpty());
            assertTrue(runtime2.sessionStore().findOpenBatch(key).isEmpty());
            List<ToolResultMessage> toolResults = AgentTestSupport.toolResults(resumedSession);
            assertEquals(1, toolResults.size());
            assertFalse(toolResults.getFirst().isError());
            assertEquals("refunded", AgentTestSupport.text(toolResults.getFirst()));
            assertEquals(
                    RunState.COMPLETED,
                    runtime2.sessionStore().findRun(key, runId).orElseThrow().state());
        }
    }

    /** Explicit session closure detaches suspended state and the same runtime facade reopens it. */
    @Test
    void sessionCloseDetachesWaitingRunWithoutCancellingDurableBatch() throws Exception {
        InMemorySessionStore store = new InMemorySessionStore();
        SessionKey key = SessionKey.of("shutdown-session-close");
        AtomicInteger executions = new AtomicInteger();
        AgentTool refund = approvalTool("refund_order", executions);
        try (AgentRuntime runtime = AgentTestSupport.runtime(
                        new ScriptedMockProvider()
                                .enqueueToolCall(
                                        "call-1",
                                        "refund_order",
                                        JsonObject.builder().put("orderId", "O-session").build())
                                .enqueueText("resumed-after-session-close"))
                .sessionStore(store)
                .tool(refund)
                .build()) {
            AgentSession session = runtime.openSession(key);
            AgentRun run = session.prompt("wait before close");
            ApprovalBatchView view = awaitPending(session);
            awaitCondition(
                    () -> run.state() == RunState.WAITING_APPROVAL,
                    5_000,
                    "run did not reach waiting approval");
            String runId = run.runId();

            session.close(Duration.ofMillis(200));

            StoredApprovalBatch persisted = store.findOpenBatch(key).orElseThrow();
            assertEquals(ApprovalBatchStatus.WAITING, persisted.state());
            assertEquals(RunState.WAITING_APPROVAL, store.findRun(key, runId).orElseThrow().state());
            assertEquals(2, store.loadEntries(key).size());
            assertEquals(0, executions.get());

            AgentSession reopened = runtime.getSession(key);
            assertNotNull(reopened);
            assertTrue(reopened.pendingApprovals().isPresent());
            AgentRun resumed = reopened.resume(
                    new ApprovalSubmission(
                            view.approvals().getFirst().request().approvalId(),
                            view.expectedSessionVersion(),
                            ApprovalDecision.APPROVE,
                            "resumed after facade close"),
                    "alice");
            AgentResult result = AgentTestSupport.await(resumed);
            assertEquals(RunState.COMPLETED, result.state());
            assertEquals("resumed-after-session-close", result.finalMessage().text());
            assertEquals(1, executions.get());
            assertTrue(reopened.pendingApprovals().isEmpty());
        }
    }

    /** Runtime closure aborts only the executing run while preserving a sibling waiting approval. */
    @Test
    void runtimeCloseAbortsExecutingRunWhilePreservingSuspendedSession() throws Exception {
        InMemorySessionStore store = new InMemorySessionStore();
        SessionKey activeKey = SessionKey.of("shutdown-active");
        SessionKey waitingKey = SessionKey.of("shutdown-sibling-waiting");
        AtomicInteger waitingExecutions = new AtomicInteger();
        AgentTool refund = approvalTool("refund_order", waitingExecutions);
        CountDownLatch requestStarted = new CountDownLatch(1);
        CountDownLatch releaseRequest = new CountDownLatch(1);
        AgentMiddleware blocking = new AgentMiddleware() {
            @Override
            public CompletionRequest prepareRequest(RunContext context, CompletionRequest request) {
                if (!context.sessionId().equals(activeKey.sessionId())) {
                    return request;
                }
                requestStarted.countDown();
                while (true) {
                    try {
                        releaseRequest.await();
                        return request;
                    } catch (InterruptedException ignored) {
                        // Deliberately ignore interruption so only bounded shutdown timeout ends close().
                    }
                }
            }
        };
        String waitingRunId;
        String approvalId;
        long expectedSessionVersion;
        AgentRun activeRun = null;
        try (AgentRuntime runtime1 = AgentTestSupport.runtime(
                        new ScriptedMockProvider()
                                .enqueueToolCall(
                                        "call-1",
                                        "refund_order",
                                        JsonObject.builder().put("orderId", "O-wait").build())
                                .enqueueText("active-not-finished"))
                .sessionStore(store)
                .tool(refund)
                .middleware(blocking)
                .shutdownTimeout(Duration.ofMillis(200))
                .build()) {
            AgentSession waitingSession = runtime1.openSession(waitingKey);
            AgentRun waitingRun = waitingSession.prompt("waiting sibling");
            ApprovalBatchView view = awaitPending(waitingSession);
            awaitCondition(
                    () -> waitingRun.state() == RunState.WAITING_APPROVAL,
                    5_000,
                    "sibling run did not reach waiting approval");
            waitingRunId = waitingRun.runId();
            approvalId = view.approvals().getFirst().request().approvalId();
            expectedSessionVersion = view.expectedSessionVersion();

            AgentSession activeSession = runtime1.openSession(activeKey);
            activeRun = activeSession.prompt("active prompt");
            assertTrue(requestStarted.await(5, TimeUnit.SECONDS));

            long started = System.nanoTime();
            runtime1.close();
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            assertTrue(elapsedMillis >= 150, "runtime close returned before bounded deadline: " + elapsedMillis);
            assertTrue(elapsedMillis < 2_000, "runtime close exceeded bounded deadline: " + elapsedMillis);

            StoredApprovalBatch waitingBatch = store.findOpenBatch(waitingKey).orElseThrow();
            assertEquals(ApprovalBatchStatus.WAITING, waitingBatch.state());
            assertEquals(RunState.WAITING_APPROVAL, store.findRun(waitingKey, waitingRunId).orElseThrow().state());
            assertEquals(2, store.loadEntries(waitingKey).size());
            assertEquals(0, waitingExecutions.get());
        } finally {
            releaseRequest.countDown();
        }
        assertNotNull(activeRun);
        AgentResult activeResult = activeRun.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(RunState.CANCELLED, activeResult.state());

        try (AgentRuntime runtime2 = AgentTestSupport.runtime(
                        new ScriptedMockProvider().enqueueText("sibling-completed"))
                .sessionStore(store)
                .tool(refund)
                .build()) {
            AgentSession resumedSession = runtime2.openSession(waitingKey);
            AgentRun resumed = resumedSession.resume(
                    new ApprovalSubmission(
                            approvalId,
                            expectedSessionVersion,
                            ApprovalDecision.APPROVE,
                            "resume sibling"),
                    "alice");
            AgentResult result = AgentTestSupport.await(resumed);
            assertEquals(RunState.COMPLETED, result.state());
            assertEquals("sibling-completed", result.finalMessage().text());
            assertEquals(1, waitingExecutions.get());
        }
    }

    /** Defines one approval-requiring tool which returns a fixed result. */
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
                    return CompletableFuture.completedFuture(ToolResult.text("refunded"));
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
