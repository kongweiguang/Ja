/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.stream.SequencedEvent;
import io.github.kongweiguang.ja.ai.infrastructure.provider.MockModelProvider;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchView;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalDecision;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalPolicy;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalSubmission;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalView;
import io.github.kongweiguang.ja.agent.domain.approval.DefaultApprovalArgumentProjector;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.StoredRun;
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
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Verifies waiting-batch abort closes every frozen call in original order, including previously
 * approved but unexecuted calls, and stays consistent when racing an approval decision.
 *
 * @author kongweiguang
 */
class ApprovalAbortRaceTest {
    private static final Instant NOW = Instant.parse("2026-08-01T09:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    /** Aborting a partially approved batch closes all calls in original order with zero executions. */
    @Test
    void abortClosesEveryFrozenCallInOriginalOrderIncludingApprovedButUnexecuted() throws Exception {
        AtomicInteger readExecutions = new AtomicInteger();
        AtomicInteger refundExecutions = new AtomicInteger();
        AtomicInteger deleteExecutions = new AtomicInteger();
        AgentTool readOrder = tool("read_order", ToolFlags.defaults(), readExecutions, "read-ok");
        AgentTool refundOrder = tool(
                "refund_order",
                ToolFlags.builder().requiresApproval(true).build(),
                refundExecutions,
                "refund-ok");
        AgentTool deleteInvoice = tool(
                "delete_invoice",
                ToolFlags.builder().requiresApproval(true).build(),
                deleteExecutions,
                "delete-ok");
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueue(new MockModelProvider()
                        .enqueueToolCall(
                                "call-0",
                                "read_order",
                                JsonObject.builder().put("orderId", "O-0").build())
                        .enqueueToolCall(
                                "call-1",
                                "refund_order",
                                JsonObject.builder().put("orderId", "O-1").build())
                        .enqueueToolCall(
                                "call-2",
                                "delete_invoice",
                                JsonObject.builder().put("invoiceId", "I-2").build()))
                .enqueueText("after-abort");
        try (AgentRuntime runtime = runtime(provider, readOrder, refundOrder, deleteInvoice)) {
            AgentSession session = runtime.openSession();
            AgentRun run = session.prompt("process batch");
            ApprovalBatchView view = awaitPending(session);
            awaitWaiting(run);
            assertEquals(2, view.approvals().size());
            assertEquals(1, view.approvals().get(0).request().callIndex());
            assertEquals("refund_order", view.approvals().get(0).request().toolName());
            assertEquals(2, view.approvals().get(1).request().callIndex());
            assertEquals("delete_invoice", view.approvals().get(1).request().toolName());

            ApprovalView firstApproval = view.approvals().getFirst();
            AgentRun stillWaiting = session.resume(
                    new ApprovalSubmission(
                            firstApproval.request().approvalId(),
                            view.expectedSessionVersion(),
                            ApprovalDecision.APPROVE,
                            "first approved"),
                    "alice");
            assertEquals(RunState.WAITING_APPROVAL, stillWaiting.state());
            ApprovalBatchView afterOne = session.pendingApprovals().orElseThrow();
            assertEquals(1L, afterOne.batchVersion());
            assertEquals(ApprovalStatus.APPROVED, afterOne.approvals().get(0).status());
            assertEquals(ApprovalStatus.PENDING, afterOne.approvals().get(1).status());
            assertEquals(0, readExecutions.get());
            assertEquals(0, refundExecutions.get());
            assertEquals(0, deleteExecutions.get());

            session.abort("user cancelled");

            assertEquals(RunState.CANCELLED, run.state());
            AgentResult result = AgentTestSupport.await(run);
            assertEquals(RunState.CANCELLED, result.state());
            assertEquals(0, readExecutions.get());
            assertEquals(0, refundExecutions.get());
            assertEquals(0, deleteExecutions.get());
            assertTrue(session.pendingApprovals().isEmpty());
            assertTrue(session.activeRun().isEmpty());
            assertTrue(runtime.sessionStore().findOpenBatch(session.key()).isEmpty());

            List<ToolResultMessage> toolResults = AgentTestSupport.toolResults(session);
            assertEquals(
                    List.of("call-0", "call-1", "call-2"),
                    toolResults.stream().map(ToolResultMessage::toolCallId).toList());
            for (ToolResultMessage toolResult : toolResults) {
                assertTrue(toolResult.isError());
                assertTrue(AgentTestSupport.text(toolResult).contains("cancelled"));
            }
            assertTrue(run.events().historySince(0).stream()
                    .map(SequencedEvent::event)
                    .anyMatch(event -> event instanceof AgentEvent.ApprovalResolved resolved
                            && resolved.approval().status() == ApprovalStatus.APPROVED
                            && resolved.approval().resolution().decidedBy().equals("alice")));
            StoredRun storedRun = runtime.sessionStore()
                    .findRun(session.key(), run.runId())
                    .orElseThrow();
            assertEquals(RunState.CANCELLED, storedRun.state());

            AgentRun nextRun = session.prompt("next");
            AgentResult nextResult = AgentTestSupport.await(nextRun);
            assertEquals(RunState.COMPLETED, nextResult.state());
            assertEquals("after-abort", nextResult.finalMessage().text());
        }
    }

    /** Concurrent abort and DENY submission leave one terminal consistent outcome with zero execution. */
    @Test
    void concurrentAbortAndDenySubmissionLeaveConsistentTerminalState() throws Exception {
        for (int iteration = 0; iteration < 5; iteration++) {
            AtomicInteger executions = new AtomicInteger();
            AgentTool refund = tool(
                    "refund_order",
                    ToolFlags.builder().requiresApproval(true).build(),
                    executions,
                    "refund-ok");
            ScriptedMockProvider provider = new ScriptedMockProvider()
                    .enqueueToolCall(
                            "call-1",
                            "refund_order",
                            JsonObject.builder().put("orderId", "O-race").build())
                    .enqueueText("done");
            try (AgentRuntime runtime = runtime(provider, refund)) {
                AgentSession session = runtime.openSession();
                AgentRun run = session.prompt("race batch");
                ApprovalBatchView view = awaitPending(session);
                awaitWaiting(run);
                String approvalId = view.approvals().getFirst().request().approvalId();
                long expectedSessionVersion = view.expectedSessionVersion();

                AtomicReference<Throwable> unexpected = new AtomicReference<>();
                CountDownLatch start = new CountDownLatch(1);
                Thread submitThread = Thread.ofVirtual().start(() -> {
                    awaitLatch(start);
                    try {
                        session.resume(
                                new ApprovalSubmission(
                                        approvalId,
                                        expectedSessionVersion,
                                        ApprovalDecision.DENY,
                                        "not allowed"),
                                "alice");
                    } catch (JaException error) {
                        if (error.errorCode() != JaErrorCode.APPROVAL_CONFLICT
                                && error.errorCode() != JaErrorCode.APPROVAL_EXPIRED) {
                            unexpected.compareAndSet(null, error);
                        }
                    } catch (Throwable error) {
                        unexpected.compareAndSet(null, error);
                    }
                });
                Thread abortThread = Thread.ofVirtual().start(() -> {
                    awaitLatch(start);
                    try {
                        runtime.approvalCoordinator().abortWaiting(session, "race abort");
                    } catch (Throwable error) {
                        unexpected.compareAndSet(null, error);
                    }
                });
                start.countDown();
                submitThread.join(5_000L);
                abortThread.join(5_000L);

                assertFalse(submitThread.isAlive());
                assertFalse(abortThread.isAlive());
                assertNull(unexpected.get(), "unexpected race failure: " + unexpected.get());
                AgentResult result = AgentTestSupport.await(run);
                assertTrue(
                        result.state() == RunState.COMPLETED
                                || result.state() == RunState.CANCELLED,
                        "unexpected terminal state: " + result.state());
                assertEquals(0, executions.get());
                List<ToolResultMessage> toolResults = AgentTestSupport.toolResults(session);
                assertEquals(1, toolResults.size());
                assertTrue(toolResults.getFirst().isError());
                if (result.state() == RunState.COMPLETED) {
                    assertTrue(AgentTestSupport.text(toolResults.getFirst()).contains("denied"));
                } else {
                    assertTrue(AgentTestSupport.text(toolResults.getFirst()).contains("cancelled"));
                }
                assertTrue(session.pendingApprovals().isEmpty());
                assertTrue(runtime.sessionStore().findOpenBatch(session.key()).isEmpty());
            }
        }
    }

    /** Builds a runtime with deterministic clock, approval policy, and supplied tools. */
    private static AgentRuntime runtime(ScriptedMockProvider provider, AgentTool... tools) {
        AgentRuntime.Builder builder = AgentTestSupport.runtime(provider)
                .clock(CLOCK)
                .approvalPolicy(new ApprovalPolicy(
                        Duration.ofHours(1),
                        DefaultApprovalArgumentProjector.strictDefault(),
                        "rev-abort"));
        for (AgentTool tool : tools) {
            builder.tool(tool);
        }
        return builder.build();
    }

    /** Defines a tool with explicit flags and an execution counter. */
    private static AgentTool tool(
            String name, ToolFlags flags, AtomicInteger executions, String resultText) {
        return Tools.define(
                name,
                name + " description",
                JsonObject.builder()
                        .put("type", "object")
                        .put("properties", JsonObject.empty())
                        .put("additionalProperties", true)
                        .build(),
                flags,
                (context, arguments, cancellation, updates) -> {
                    executions.incrementAndGet();
                    return CompletableFuture.completedFuture(ToolResult.text(resultText));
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

    /** Awaits a latch without letting interruption escape a virtual thread silently. */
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
}
