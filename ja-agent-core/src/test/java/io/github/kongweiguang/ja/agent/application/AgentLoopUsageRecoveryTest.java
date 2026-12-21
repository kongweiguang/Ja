/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.Message;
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
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.StoredRun;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.domain.tool.Tools;
import io.github.kongweiguang.ja.agent.infrastructure.store.InMemorySessionStore;
import io.github.kongweiguang.ja.agent.support.AgentTestSupport;
import io.github.kongweiguang.ja.agent.support.ScriptedMockProvider;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Verifies exact usage, turn, active-duration, and final-entry recovery across approval resume,
 * structured correction, and durable run restoration.
 *
 * @author kongweiguang
 */
class AgentLoopUsageRecoveryTest {
    private static final Instant NOW = Instant.parse("2026-09-04T10:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final Usage U1 = new Usage(100, 20, 5, 2, 4, 120);
    private static final Usage U2 = new Usage(200, 30, 6, 3, 5, 230);
    private static final Usage U3 = new Usage(300, 40, 7, 4, 6, 340);

    /** Minimal record decoded from the strict output contract. */
    record Report(String title, int count) {
    }

    /** Approval resume restores usage exactly without duplicating the suspended assistant's tokens. */
    @Test
    void usageRestoredExactlyAcrossSuspensionWithoutDuplication() throws Exception {
        AtomicInteger executions = new AtomicInteger();
        AgentTool guarded = Tools.define(
                "refund_order",
                "approval tool",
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
                .enqueue(new MockModelProvider()
                        .enqueueUsage(U1)
                        .enqueueToolCall(
                                "call-1",
                                "refund_order",
                                JsonObject.builder().put("orderId", "O-usage").build()))
                .enqueue(new MockModelProvider().enqueueUsage(U2).enqueueText("done"));
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .tool(guarded)
                .clock(CLOCK)
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun run = session.prompt("usage recovery");
            ApprovalBatchView view = awaitPending(session);
            awaitCondition(() -> run.state() == RunState.WAITING_APPROVAL, "run did not suspend");
            assertEquals(
                    U1,
                    runtime.sessionStore().findOpenBatch(session.key())
                            .orElseThrow()
                            .batch()
                            .continuation()
                            .totalUsage());

            session.resume(
                    new ApprovalSubmission(
                            view.approvals().getFirst().request().approvalId(),
                            view.expectedSessionVersion(),
                            ApprovalDecision.APPROVE,
                            "ok"),
                    "alice");
            AgentResult result = AgentTestSupport.await(run);

            assertEquals(RunState.COMPLETED, result.state());
            assertEquals(U1.plus(U2), result.totalUsage());
            assertEquals(2, result.turns());
            assertEquals(Duration.ZERO, result.duration());
            assertEquals(1, executions.get());
            assertEquals(4, result.newMessages().size());
            assertTrue(result.newMessages().get(0) instanceof UserMessage);
            assertTrue(result.newMessages().get(1) instanceof AssistantMessage);
            assertTrue(result.newMessages().get(2) instanceof ToolResultMessage);
            assertTrue(result.newMessages().get(3) instanceof AssistantMessage);

            List<AgentEvent.ModelCallEnded> calls = events(run).stream()
                    .filter(AgentEvent.ModelCallEnded.class::isInstance)
                    .map(AgentEvent.ModelCallEnded.class::cast)
                    .toList();
            assertEquals(2, calls.size());
            assertEquals(U1, calls.get(0).usage());
            assertEquals(U2, calls.get(1).usage());
            assertEquals(List.of("success", "success"),
                    calls.stream().map(AgentEvent.ModelCallEnded::outcome).toList());

            StoredRun stored = runtime.sessionStore()
                    .findRun(session.key(), run.runId())
                    .orElseThrow();
            assertEquals(RunState.COMPLETED, stored.state());
            assertEquals(U1.plus(U2), stored.totalUsage());
            assertEquals(2, stored.turns());
            assertEquals(Duration.ZERO, stored.activeDuration());
            assertNull(stored.errorCode());
            assertNull(stored.errorMessage());
            assertEquals(
                    session.tree().activePath().getLast().id(),
                    stored.finalEntryId());
        }
    }

    /** Restored completed runs decode their exact finalEntryId rather than the session's last assistant. */
    @Test
    void restoredCompletedRunUsesExactFinalEntryNotSessionLastAssistant() throws Exception {
        InMemorySessionStore store = new InMemorySessionStore();
        SessionKey key = SessionKey.of("usage-restored");
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueue(new MockModelProvider().enqueueUsage(U1).enqueueText("first-answer"))
                .enqueue(new MockModelProvider().enqueueUsage(U2).enqueueText("second-answer"))
                .enqueueError(JaException.invalidArgument("bad request"));
        String firstRunId;
        String firstEntryId;
        String firstFinalEntryId;
        StoredRun firstStored;
        StoredRun failedStored;
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .sessionStore(store)
                .clock(CLOCK)
                .build()) {
            AgentSession session = runtime.openSession(key);
            AgentResult first = AgentTestSupport.await(session.prompt("first prompt"));
            assertEquals(RunState.COMPLETED, first.state());
            firstRunId = first.runId();
            firstStored = store.findRun(key, firstRunId).orElseThrow();
            firstEntryId = firstStored.firstEntryId();
            firstFinalEntryId = firstStored.finalEntryId();
            assertNotNull(firstEntryId);
            assertNotNull(firstFinalEntryId);

            AgentResult second = AgentTestSupport.await(session.prompt("second prompt"));
            assertEquals(RunState.COMPLETED, second.state());
            assertEquals("second-answer", second.finalMessage().text());
            StoredRun secondStored = store.findRun(key, second.runId()).orElseThrow();
            assertNotEquals(firstFinalEntryId, secondStored.finalEntryId());

            AgentResult failed = AgentTestSupport.await(session.prompt("failing prompt"));
            assertEquals(RunState.FAILED, failed.state());
            failedStored = store.findRun(key, failed.runId()).orElseThrow();
            assertEquals(RunState.FAILED, failedStored.state());
            assertEquals("A0100", failedStored.errorCode());
            assertNotNull(failedStored.errorMessage());

            RestoredAgentRun restored = new RestoredAgentRun(session, firstStored);
            AgentResult restoredResult = AgentTestSupport.await(restored);
            assertEquals(RunState.COMPLETED, restoredResult.state());
            assertEquals("first-answer", restoredResult.finalMessage().text());
            assertEquals(U1, restoredResult.totalUsage());
            assertEquals(1, restoredResult.turns());
            assertEquals(firstStored.activeDuration(), restoredResult.duration());
            assertTrue(restoredResult.newMessages().isEmpty());
            assertTrue(restored.events().historySince(0).stream()
                    .map(event -> event.event())
                    .anyMatch(AgentEvent.RunCompleted.class::isInstance));

            RestoredAgentRun legacyCompleted = new RestoredAgentRun(session, firstRunId, true);
            AgentResult legacyResult = AgentTestSupport.await(legacyCompleted);
            assertEquals("first-answer", legacyResult.finalMessage().text());
            assertEquals(U1, legacyResult.totalUsage());

            RestoredAgentRun failedRestored = new RestoredAgentRun(session, failedStored);
            AgentResult failedRestoredResult = AgentTestSupport.await(failedRestored);
            assertEquals(RunState.FAILED, failedRestoredResult.state());
            assertNull(failedRestoredResult.finalMessage());
            assertEquals(failedStored.errorMessage(), failedRestoredResult.errorMessage());
            assertEquals(failedStored.totalUsage(), failedRestoredResult.totalUsage());
            assertEquals(failedStored.turns(), failedRestoredResult.turns());
            assertEquals(failedStored.activeDuration(), failedRestoredResult.duration());
            AgentEvent.RunFailed failedEvent = failedRestored.events().historySince(0).stream()
                    .map(event -> event.event())
                    .filter(AgentEvent.RunFailed.class::isInstance)
                    .map(AgentEvent.RunFailed.class::cast)
                    .findFirst()
                    .orElseThrow();
            assertEquals(JaErrorCode.INVALID_ARGUMENT, failedEvent.error().errorCode());
            assertEquals(RunState.FAILED, failedEvent.terminalState());

            RestoredAgentRun unknown = RestoredAgentRun.unknownOutcome(
                    session, "missing-run", "process crashed before terminal persistence");
            AgentResult unknownResult = AgentTestSupport.await(unknown);
            assertEquals(RunState.FAILED, unknownResult.state());
            assertEquals("process crashed before terminal persistence", unknownResult.errorMessage());
            AgentEvent.RunFailed unknownEvent = unknown.events().historySince(0).stream()
                    .map(event -> event.event())
                    .filter(AgentEvent.RunFailed.class::isInstance)
                    .map(AgentEvent.RunFailed.class::cast)
                    .findFirst()
                    .orElseThrow();
            assertEquals("B0400", unknownEvent.error().code());

            RestoredAgentRun legacyUnknown = new RestoredAgentRun(session, "legacy-run", false);
            AgentResult legacyUnknownResult = AgentTestSupport.await(legacyUnknown);
            assertEquals(RunState.FAILED, legacyUnknownResult.state());
            assertTrue(legacyUnknownResult.errorMessage().contains("unknown"));
            assertTrue(legacyUnknown.events().historySince(0).stream()
                    .map(event -> event.event())
                    .filter(AgentEvent.RunFailed.class::isInstance)
                    .map(AgentEvent.RunFailed.class::cast)
                    .allMatch(event -> event.error().code().equals("B0400")));
        }
    }

    /** Every correction request contributes its usage while invalid candidates stay out of history. */
    @Test
    void correctionUsageCountsAllRejectedCandidates() throws Exception {
        OutputContract<Report> contract = OutputContracts.forRecord(
                "report_usage_v1", Report.class, OutputStrategyMode.AUTO, 2);
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueue(new MockModelProvider()
                        .enqueueUsage(U1)
                        .enqueueText("{\"title\":\"BAD_A\",\"count\":\"oops\"}"))
                .enqueue(new MockModelProvider()
                        .enqueueUsage(U2)
                        .enqueueText("{\"title\":\"BAD_B\",\"count\":\"oops\"}"))
                .enqueue(new MockModelProvider()
                        .enqueueUsage(U3)
                        .enqueueText("{\"title\":\"good\",\"count\":1}"));
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .clock(CLOCK)
                .outputContract(contract)
                .build()) {
            AgentSession session = runtime.openSession();
            StructuredAgentRun<Report> run =
                    session.promptStructured(UserMessage.text("correct me"), contract);
            StructuredResult<Report> structured =
                    run.structuredResult().toCompletableFuture().get(5, TimeUnit.SECONDS);
            AgentResult result = AgentTestSupport.await(run);

            assertEquals(RunState.COMPLETED, result.state());
            assertEquals(new Report("good", 1), structured.value());
            assertEquals(2, structured.correctionAttempts());
            assertEquals(U1.plus(U2).plus(U3), result.totalUsage());
            assertEquals(3, result.turns());
            assertEquals(Duration.ZERO, result.duration());
            assertEquals(2, result.newMessages().size());
            assertTrue(result.newMessages().get(0) instanceof UserMessage);
            assertTrue(result.newMessages().get(1) instanceof AssistantMessage);

            List<SessionEntry> path = session.tree().activePath();
            assertEquals(2, path.stream().filter(entry -> entry.type() == EntryType.MESSAGE).count());
            String payloads = path.stream()
                    .map(entry -> entry.payload().toString())
                    .reduce("", (left, right) -> left + right);
            assertFalse(payloads.contains("BAD_A"));
            assertFalse(payloads.contains("BAD_B"));

            List<AgentEvent.ModelCallEnded> calls = events(run).stream()
                    .filter(AgentEvent.ModelCallEnded.class::isInstance)
                    .map(AgentEvent.ModelCallEnded.class::cast)
                    .toList();
            assertEquals(List.of(U1, U2, U3),
                    calls.stream().map(AgentEvent.ModelCallEnded::usage).toList());
            List<AgentEvent.OutputCorrectionRequested> corrections = events(run).stream()
                    .filter(AgentEvent.OutputCorrectionRequested.class::isInstance)
                    .map(AgentEvent.OutputCorrectionRequested.class::cast)
                    .toList();
            assertEquals(List.of(1, 2),
                    corrections.stream().map(AgentEvent.OutputCorrectionRequested::attempt).toList());

            StoredRun stored = runtime.sessionStore()
                    .findRun(session.key(), run.runId())
                    .orElseThrow();
            assertEquals(RunState.COMPLETED, stored.state());
            assertEquals(U1.plus(U2).plus(U3), stored.totalUsage());
            assertEquals(3, stored.turns());
            assertEquals(Duration.ZERO, stored.activeDuration());
            assertEquals(path.getLast().id(), stored.finalEntryId());
        }
    }

    /** Failed structured validation persists C0210 and restores the failure without a value. */
    @Test
    void failedStructuredRunPersistsErrorCodeAndRestoresWithoutValue() throws Exception {
        OutputContract<Report> contract = OutputContracts.forRecord(
                "report_failed_usage_v1",
                Report.class,
                OutputStrategyMode.NATIVE_JSON_SCHEMA,
                0);
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueue(new MockModelProvider()
                        .enqueueUsage(U1)
                        .enqueueText("{\"title\":\"BAD_ONLY\",\"count\":\"oops\"}"));
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .clock(CLOCK)
                .outputContract(contract)
                .build()) {
            AgentSession session = runtime.openSession();
            StructuredAgentRun<Report> run =
                    session.promptStructured(UserMessage.text("fail me"), contract);
            AgentResult result = AgentTestSupport.await(run);
            assertEquals(RunState.FAILED, result.state());
            assertEquals(U1, result.totalUsage());
            assertEquals(1, result.turns());
            assertEquals(1, result.newMessages().size());

            StoredRun stored = runtime.sessionStore()
                    .findRun(session.key(), run.runId())
                    .orElseThrow();
            assertEquals(RunState.FAILED, stored.state());
            assertEquals("C0210", stored.errorCode());
            assertEquals(U1, stored.totalUsage());
            assertEquals(1, stored.turns());

            RestoredAgentRun restored = new RestoredAgentRun(session, stored);
            AgentResult restoredResult = AgentTestSupport.await(restored);
            assertEquals(RunState.FAILED, restoredResult.state());
            assertEquals(stored.errorMessage(), restoredResult.errorMessage());
            assertEquals(U1, restoredResult.totalUsage());
            assertEquals(1, restoredResult.turns());
            AgentEvent.RunFailed failed = restored.events().historySince(0).stream()
                    .map(event -> event.event())
                    .filter(AgentEvent.RunFailed.class::isInstance)
                    .map(AgentEvent.RunFailed.class::cast)
                    .findFirst()
                    .orElseThrow();
            assertEquals(JaErrorCode.OUTPUT_VALIDATION_FAILED, failed.error().errorCode());
            StructuredResult<Report> structured =
                    run.structuredResult().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertNull(structured.value());
            assertThrows(JaException.class, structured::requireValue);
        }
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
}
