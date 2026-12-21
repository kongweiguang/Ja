/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.stream.SequencedEvent;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchView;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalDecision;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalPolicy;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalResolution;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalView;
import io.github.kongweiguang.ja.agent.domain.approval.DefaultApprovalArgumentProjector;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.domain.tool.Tools;
import io.github.kongweiguang.ja.agent.support.AgentTestSupport;
import io.github.kongweiguang.ja.agent.support.ScriptedMockProvider;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Verifies deterministic approval expiry through the scheduler scan, lazy session reads, and the
 * exact expired boundary {@code now >= expiresAt}.
 *
 * @author kongweiguang
 */
class ApprovalExpirationTest {
    private static final Instant NOW = Instant.parse("2026-07-01T12:00:00Z");
    private static final Duration TIMEOUT = Duration.ofSeconds(60);

    /** The shared scheduler scan expires a due batch at the boundary and resumes with an error result. */
    @Test
    void schedulerScanExpiresDueBatchAndResumesWithExpiredToolResult() throws Exception {
        MutableClock clock = new MutableClock(NOW);
        AtomicInteger executions = new AtomicInteger();
        AgentTool refund = approvalTool("refund_order", executions, "refunded");
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueueToolCall(
                        "call-1",
                        "refund_order",
                        JsonObject.builder().put("orderId", "O-1").build())
                .enqueueText("done");
        try (AgentRuntime runtime = runtime(provider, refund, clock)) {
            AgentSession session = runtime.openSession();
            AgentRun run = session.prompt("please refund");
            ApprovalBatchView view = awaitPending(session);
            awaitWaiting(run);
            ApprovalView approval = view.approvals().getFirst();
            assertEquals(NOW.plus(TIMEOUT), approval.request().expiresAt());
            assertEquals(ApprovalStatus.PENDING, approval.status());

            clock.set(NOW.plusSeconds(59));
            assertTrue(session.expireApprovals(clock.instant()).isEmpty());
            assertEquals(0, runtime.expiryScheduler().scanNow());
            assertEquals(
                    ApprovalStatus.PENDING,
                    session.pendingApprovals().orElseThrow().approvals().getFirst().status());
            assertEquals(0, executions.get());

            clock.set(NOW.plus(TIMEOUT));
            assertEquals(1, runtime.expiryScheduler().scanNow());

            AgentResult result = AgentTestSupport.await(run);
            assertEquals(RunState.COMPLETED, result.state());
            assertEquals("done", result.finalMessage().text());
            assertEquals(0, executions.get());
            List<ToolResultMessage> toolResults = AgentTestSupport.toolResults(session);
            assertEquals(1, toolResults.size());
            assertTrue(toolResults.getFirst().isError());
            assertTrue(AgentTestSupport.text(toolResults.getFirst()).contains("expired"));
            assertTrue(session.pendingApprovals().isEmpty());

            AgentEvent.ApprovalResolved resolved = events(run).stream()
                    .filter(AgentEvent.ApprovalResolved.class::isInstance)
                    .map(AgentEvent.ApprovalResolved.class::cast)
                    .filter(event -> event.approval().status() == ApprovalStatus.EXPIRED)
                    .findFirst()
                    .orElseThrow();
            ApprovalResolution resolution = resolved.approval().resolution();
            assertEquals(ApprovalDecision.EXPIRED, resolution.decision());
            assertEquals("system:expiry", resolution.decidedBy());
            assertEquals("Approval timed out", resolution.reason());
            assertEquals(1L, resolved.batchVersion());
        }
    }

    /** Reading pending approvals lazily expires due batches even when the scheduler never runs. */
    @Test
    void pendingApprovalsLazilyExpiresWithoutSchedulerScan() throws Exception {
        MutableClock clock = new MutableClock(NOW);
        AtomicInteger executions = new AtomicInteger();
        AgentTool refund = approvalTool("refund_order", executions, "refunded");
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueueToolCall(
                        "call-1",
                        "refund_order",
                        JsonObject.builder().put("orderId", "O-2").build())
                .enqueueText("done-lazy");
        try (AgentRuntime runtime = runtime(provider, refund, clock)) {
            AgentSession session = runtime.openSession();
            AgentRun run = session.prompt("please refund lazily");
            awaitPending(session);
            awaitWaiting(run);

            clock.set(NOW.plus(TIMEOUT).plusMillis(1));
            assertTrue(session.pendingApprovals().isEmpty());

            AgentResult result = AgentTestSupport.await(run);
            assertEquals(RunState.COMPLETED, result.state());
            assertEquals("done-lazy", result.finalMessage().text());
            assertEquals(0, executions.get());
            List<ToolResultMessage> toolResults = AgentTestSupport.toolResults(session);
            assertEquals(1, toolResults.size());
            assertTrue(toolResults.getFirst().isError());
            assertTrue(AgentTestSupport.text(toolResults.getFirst()).contains("expired"));
            assertTrue(events(run).stream().anyMatch(event ->
                    event instanceof AgentEvent.ApprovalResolved resolved
                            && resolved.approval().status() == ApprovalStatus.EXPIRED));
        }
    }

    /** Scheduler closure is idempotent and turns subsequent scans into deterministic no-ops. */
    @Test
    void schedulerCloseIsIdempotentAndScanAfterCloseIsNoOp() {
        AgentRuntime runtime = AgentTestSupport.runtime(new ScriptedMockProvider()).build();
        try {
            ApprovalExpiryScheduler scheduler = runtime.expiryScheduler();
            scheduler.close();
            scheduler.close();
            assertEquals(0, scheduler.scanNow());
            JaException invalid = assertThrows(
                    JaException.class,
                    () -> new ApprovalExpiryScheduler(runtime, Duration.ZERO));
            assertEquals(JaErrorCode.INVALID_ARGUMENT, invalid.errorCode());
        } finally {
            runtime.close();
        }
    }

    /** Builds a runtime with the deterministic clock, short approval timeout, and one tool. */
    private static AgentRuntime runtime(
            ScriptedMockProvider provider, AgentTool tool, MutableClock clock) {
        return AgentTestSupport.runtime(provider)
                .tool(tool)
                .clock(clock)
                .approvalPolicy(new ApprovalPolicy(
                        TIMEOUT,
                        DefaultApprovalArgumentProjector.strictDefault(),
                        "rev-expiry"))
                .build();
    }

    /** Defines a tool that requires approval and counts executions. */
    private static AgentTool approvalTool(
            String name, AtomicInteger executions, String resultText) {
        return Tools.define(
                name,
                name + " description",
                JsonObject.builder()
                        .put("type", "object")
                        .put("properties", JsonObject.empty())
                        .put("additionalProperties", true)
                        .build(),
                ToolFlags.builder().requiresApproval(true).build(),
                (context, arguments, cancellation, updates) -> {
                    executions.incrementAndGet();
                    return CompletableFuture.completedFuture(ToolResult.text(resultText));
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

    /** Returns the replayable event history of one run. */
    private static List<AgentEvent> events(AgentRun run) {
        return run.events().historySince(0).stream()
                .map(SequencedEvent::event)
                .toList();
    }

    /** Deterministic mutable clock for exercising the exact expiration boundary. */
    private static final class MutableClock extends Clock {
        private volatile Instant instant;
        private final ZoneId zone;

        /** Creates a UTC clock at the supplied instant. */
        private MutableClock(Instant instant) {
            this(instant, ZoneOffset.UTC);
        }

        /** Creates a clock at the supplied instant and zone. */
        private MutableClock(Instant instant, ZoneId zone) {
            this.instant = instant;
            this.zone = zone;
        }

        /** Moves the clock to the supplied instant. */
        private void set(Instant value) {
            instant = value;
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return new MutableClock(instant, zone);
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }
}
