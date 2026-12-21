/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.ai.infrastructure.provider.MockModelProvider;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchView;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalDecision;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalSubmission;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.output.OutputContract;
import io.github.kongweiguang.ja.agent.domain.output.OutputStrategyMode;
import io.github.kongweiguang.ja.agent.domain.output.StructuredAgentRun;
import io.github.kongweiguang.ja.agent.domain.output.StructuredResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.EntryType;
import io.github.kongweiguang.ja.agent.domain.session.MessageCodec;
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
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Verifies structured runs suspend on business-tool approvals, restore continuation metadata,
 * sanitize mixed synthetic submissions, exclude approval wait from active duration, and resume to
 * a validated typed answer.
 *
 * @author kongweiguang
 */
class AgentLoopStructuredApprovalTest {
    private static final Instant START = Instant.parse("2026-09-03T10:00:00Z");
    private static final Usage U1 = new Usage(9, 5, 0, 0, 0, 14);
    private static final Usage U2 = new Usage(13, 6, 0, 0, 0, 19);

    /** Minimal record decoded from the strict output contract. */
    record Report(String title, int count) {
    }

    /** Structured business approval suspends, excludes wait time from duration, and resumes typed. */
    @Test
    void structuredBusinessApprovalSuspendsAndResumesToValidatedAnswer() throws Exception {
        MutableClock clock = new MutableClock(START);
        AtomicInteger executions = new AtomicInteger();
        AgentTool lookup = approvalTool("approve_lookup", executions, "lookup-ok");
        OutputContract<Report> contract = OutputContracts.forRecord(
                "report_approval_v1", Report.class, OutputStrategyMode.TOOL_FALLBACK, 2);
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueue(new MockModelProvider()
                        .enqueueUsage(U1)
                        .enqueueToolCall(
                                "call-1",
                                "approve_lookup",
                                JsonObject.builder().put("orderId", "O-9").build()))
                .enqueue(new MockModelProvider()
                        .enqueueUsage(U2)
                        .enqueueToolCall(
                                "submit-2",
                                "ja_submit_output",
                                JsonObject.builder()
                                        .put("title", "approved-report")
                                        .put("count", 6)
                                        .build()));
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .tool(lookup)
                .clock(clock)
                .outputContract(contract)
                .build()) {
            AgentSession session = runtime.openSession();
            StructuredAgentRun<Report> run =
                    session.promptStructured(UserMessage.text("approve report"), contract);
            ApprovalBatchView view = awaitPending(session);
            awaitCondition(() -> run.state() == RunState.WAITING_APPROVAL, "run did not suspend");
            assertEquals(0, executions.get());

            StoredApprovalBatch storedBatch =
                    runtime.sessionStore().findOpenBatch(session.key()).orElseThrow();
            assertEquals(contract.id(), storedBatch.batch().continuation().outputContractId());
            assertEquals(contract.fingerprint(), storedBatch.batch().continuation().outputContractFingerprint());
            assertEquals(1, storedBatch.batch().continuation().turnIndex());
            assertEquals(U1, storedBatch.batch().continuation().totalUsage());
            assertEquals(Duration.ZERO, storedBatch.batch().continuation().activeDuration());

            clock.advance(Duration.ofHours(2));
            session.resume(
                    new ApprovalSubmission(
                            view.approvals().getFirst().request().approvalId(),
                            view.expectedSessionVersion(),
                            ApprovalDecision.APPROVE,
                            "approved"),
                    "alice");
            StructuredResult<Report> structured =
                    run.structuredResult().toCompletableFuture().get(5, TimeUnit.SECONDS);
            AgentResult result = AgentTestSupport.await(run);

            assertEquals(RunState.COMPLETED, result.state());
            assertEquals(new Report("approved-report", 6), structured.value());
            assertEquals(OutputStrategyMode.TOOL_FALLBACK, structured.strategyUsed());
            assertEquals(0, structured.correctionAttempts());
            assertEquals(U1.plus(U2), result.totalUsage());
            assertEquals(2, result.turns());
            assertEquals(Duration.ZERO, result.duration());
            assertEquals(1, executions.get());
            List<ToolResultMessage> toolResults = AgentTestSupport.toolResults(session);
            assertEquals(1, toolResults.size());
            assertFalse(toolResults.getFirst().isError());
            assertEquals("lookup-ok", AgentTestSupport.text(toolResults.getFirst()));

            List<AgentEvent> events = events(run);
            assertTrue(events.stream().anyMatch(event ->
                    event instanceof AgentEvent.RunResumed resumed
                            && resumed.turnIndex() == 1
                            && resumed.batchId().equals(view.batchId())));
            assertEquals(2, events.stream().filter(AgentEvent.TurnEnd.class::isInstance).count());
            assertEquals(2, events.stream().filter(AgentEvent.ModelCallStarted.class::isInstance).count());
            assertEquals(2, events.stream().filter(AgentEvent.TurnStarted.class::isInstance).count());
        }
    }

    /** A mixed business+synthetic batch persists sanitized assistant args and approval only for business. */
    @Test
    void mixedStructuredApprovalSanitizesSyntheticAndResumesOriginalOrder() throws Exception {
        AtomicInteger executions = new AtomicInteger();
        AgentTool lookup = approvalTool("approve_lookup", executions, "lookup-ok");
        OutputContract<Report> contract = OutputContracts.forRecord(
                "report_approval_mix_v1", Report.class, OutputStrategyMode.TOOL_FALLBACK, 2);
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueue(new MockModelProvider()
                        .enqueueUsage(U1)
                        .enqueueToolCall(
                                "call-1",
                                "approve_lookup",
                                JsonObject.builder().put("orderId", "O-mix").build())
                        .enqueueToolCall(
                                "call-sub",
                                "ja_submit_output",
                                JsonObject.builder()
                                        .put("title", "PREMATURE_APPROVAL_TITLE")
                                        .put("count", 1)
                                        .build()))
                .enqueue(new MockModelProvider()
                        .enqueueUsage(U2)
                        .enqueueToolCall(
                                "submit-2",
                                "ja_submit_output",
                                JsonObject.builder()
                                        .put("title", "final-after-approval")
                                        .put("count", 8)
                                        .build()));
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .tool(lookup)
                .clock(Clock.fixed(START, ZoneOffset.UTC))
                .outputContract(contract)
                .build()) {
            AgentSession session = runtime.openSession();
            StructuredAgentRun<Report> run =
                    session.promptStructured(UserMessage.text("mixed approval"), contract);
            ApprovalBatchView view = awaitPending(session);
            awaitCondition(() -> run.state() == RunState.WAITING_APPROVAL, "run did not suspend");

            assertEquals(1, view.approvals().size());
            assertEquals("approve_lookup", view.approvals().getFirst().request().toolName());
            assertEquals(0, executions.get());
            List<AssistantMessage> persisted = session.tree().activePath().stream()
                    .filter(entry -> entry.type() == EntryType.MESSAGE)
                    .map(entry -> MessageCodec.fromJson(entry.payload(), session.attachmentResolver()))
                    .filter(AssistantMessage.class::isInstance)
                    .map(AssistantMessage.class::cast)
                    .toList();
            assertEquals(1, persisted.size());
            ToolCall synthetic = persisted.getFirst().toolCalls().stream()
                    .filter(call -> call.name().equals("ja_submit_output"))
                    .findFirst()
                    .orElseThrow();
            assertEquals(JsonObject.empty(), synthetic.arguments());
            String suspendedPayloads = session.tree().activePath().stream()
                    .map(entry -> entry.payload().toString())
                    .reduce("", (left, right) -> left + right);
            assertFalse(suspendedPayloads.contains("PREMATURE_APPROVAL_TITLE"));
            assertFalse(events(run).stream().anyMatch(event ->
                    event.toString().contains("PREMATURE_APPROVAL_TITLE")));

            session.resume(
                    new ApprovalSubmission(
                            view.approvals().getFirst().request().approvalId(),
                            view.expectedSessionVersion(),
                            ApprovalDecision.APPROVE,
                            "approved"),
                    "alice");
            StructuredResult<Report> structured =
                    run.structuredResult().toCompletableFuture().get(5, TimeUnit.SECONDS);
            AgentResult result = AgentTestSupport.await(run);

            assertEquals(RunState.COMPLETED, result.state());
            assertEquals(new Report("final-after-approval", 8), structured.value());
            assertEquals(U1.plus(U2), result.totalUsage());
            assertEquals(2, result.turns());
            assertEquals(1, executions.get());
            List<ToolResultMessage> toolResults = AgentTestSupport.toolResults(session);
            assertEquals(
                    List.of("call-1", "call-sub"),
                    toolResults.stream().map(ToolResultMessage::toolCallId).toList());
            assertFalse(toolResults.get(0).isError());
            assertEquals("lookup-ok", AgentTestSupport.text(toolResults.get(0)));
            assertTrue(toolResults.get(1).isError());
            assertEquals(
                    "Complete business tools before submitting final answer",
                    AgentTestSupport.text(toolResults.get(1)));
        }
    }

    /** Denying a structured business approval closes it with an error result and still accepts final output. */
    @Test
    void deniedStructuredApprovalStillProducesValidatedAnswer() throws Exception {
        AtomicInteger executions = new AtomicInteger();
        AgentTool lookup = approvalTool("approve_lookup", executions, "must-not-run");
        OutputContract<Report> contract = OutputContracts.forRecord(
                "report_approval_deny_v1", Report.class, OutputStrategyMode.TOOL_FALLBACK, 2);
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueue(new MockModelProvider()
                        .enqueueUsage(U1)
                        .enqueueToolCall(
                                "call-1",
                                "approve_lookup",
                                JsonObject.builder().put("orderId", "O-deny").build()))
                .enqueue(new MockModelProvider()
                        .enqueueUsage(U2)
                        .enqueueToolCall(
                                "submit-2",
                                "ja_submit_output",
                                JsonObject.builder()
                                        .put("title", "denied-final")
                                        .put("count", 2)
                                        .build()));
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .tool(lookup)
                .clock(Clock.fixed(START, ZoneOffset.UTC))
                .outputContract(contract)
                .build()) {
            AgentSession session = runtime.openSession();
            StructuredAgentRun<Report> run =
                    session.promptStructured(UserMessage.text("deny structured"), contract);
            ApprovalBatchView view = awaitPending(session);
            awaitCondition(() -> run.state() == RunState.WAITING_APPROVAL, "run did not suspend");

            session.resume(
                    new ApprovalSubmission(
                            view.approvals().getFirst().request().approvalId(),
                            view.expectedSessionVersion(),
                            ApprovalDecision.DENY,
                            "denied by policy"),
                    "alice");
            StructuredResult<Report> structured =
                    run.structuredResult().toCompletableFuture().get(5, TimeUnit.SECONDS);
            AgentResult result = AgentTestSupport.await(run);

            assertEquals(RunState.COMPLETED, result.state());
            assertEquals(new Report("denied-final", 2), structured.value());
            assertEquals(0, executions.get());
            assertEquals(0, structured.correctionAttempts());
            List<ToolResultMessage> toolResults = AgentTestSupport.toolResults(session);
            assertEquals(1, toolResults.size());
            assertTrue(toolResults.getFirst().isError());
            assertTrue(AgentTestSupport.text(toolResults.getFirst()).contains("denied by policy"));
        }
    }

    /** Creates one approval-requiring tool returning fixed text when executed. */
    private static AgentTool approvalTool(
            String name, AtomicInteger executions, String resultText) {
        JsonObject schema = JsonObject.builder()
                .put("type", "object")
                .put("properties", JsonObject.empty())
                .put("additionalProperties", true)
                .build();
        return Tools.define(
                name,
                "approval structured tool",
                schema,
                ToolFlags.builder().requiresApproval(true).build(),
                (context, arguments, cancellation, updates) -> {
                    executions.incrementAndGet();
                    return CompletableFuture.completedFuture(ToolResult.text(resultText));
                });
    }

    /** Waits deterministically for the pending approval batch view. */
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

    /** Polls a condition with a bounded deadline. */
    private static void awaitCondition(java.util.function.BooleanSupplier condition, String message) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            sleepQuietly();
        }
        fail(message);
    }

    /** Sleeps briefly without leaking interruption. */
    private static void sleepQuietly() {
        try {
            Thread.sleep(5);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            fail("Polling interrupted");
        }
    }

    /** Returns retained run events in sequence order. */
    private static List<AgentEvent> events(AgentRun run) {
        return run.events().historySince(0).stream().map(event -> event.event()).toList();
    }

    /** Deterministic mutable server clock proving approval wait time is excluded from active duration. */
    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        /** Starts at one fixed instant in UTC. */
        private MutableClock(Instant start) {
            current = new AtomicReference<>(start);
        }

        /** Advances the server clock by the supplied positive duration. */
        private void advance(Duration duration) {
            current.updateAndGet(instant -> instant.plus(duration));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }
}
