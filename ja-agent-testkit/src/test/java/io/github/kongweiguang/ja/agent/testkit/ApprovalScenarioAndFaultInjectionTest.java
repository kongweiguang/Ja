/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.testkit;

import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.AgentSession;
import io.github.kongweiguang.ja.agent.event.AgentEvent;
import io.github.kongweiguang.ja.agent.execution.ExecutionPhase;
import io.github.kongweiguang.ja.agent.execution.OutputProgress;
import io.github.kongweiguang.ja.agent.execution.PendingQueues;
import io.github.kongweiguang.ja.agent.execution.RunCheckpoint;
import io.github.kongweiguang.ja.agent.execution.TurnSnapshot;
import io.github.kongweiguang.ja.agent.governance.RunAccounting;
import io.github.kongweiguang.ja.agent.profile.RunProfile;
import io.github.kongweiguang.ja.agent.profile.RunProfileSnapshot;
import io.github.kongweiguang.ja.agent.run.AgentResult;
import io.github.kongweiguang.ja.agent.run.AgentRun;
import io.github.kongweiguang.ja.agent.run.ExecutionFence;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.store.command.CommitResult;
import io.github.kongweiguang.ja.agent.session.EntryBatch;
import io.github.kongweiguang.ja.agent.store.command.RunCommit;
import io.github.kongweiguang.ja.agent.session.SessionEntry;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.store.command.StartRunCommand;
import io.github.kongweiguang.ja.agent.store.StoredRun;
import io.github.kongweiguang.ja.agent.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.agent.store.local.InMemoryAgentStore;
import io.github.kongweiguang.ja.ai.json.JsonArray;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.json.JsonString;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.TextContent;
import io.github.kongweiguang.ja.ai.model.UserMessage;
import io.github.kongweiguang.ja.ai.spi.ProviderRegistry;
import io.github.kongweiguang.ja.ai.stream.SequencedEvent;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * End-to-end tests exercising {@link ApprovalScenario} and {@link FaultInjectingStore} against a
 * real {@link AgentRuntime}.
 *
 * @author kongweiguang
 */
final class ApprovalScenarioAndFaultInjectionTest {
    private static final ModelRef MOCK_MODEL = ModelRef.mock("approval-test");

    /** Verifies {@link ApprovalScenario#approveAll} resumes a suspended run and executes the tool. */
    @Test
    void approvalScenarioApproveAllResumesAndCompletes() throws Exception {
        RecordingTool refundTool = RecordingTool.builder("refund_order")
                .requiresApproval(true)
                .returnsText("refunded:O-1")
                .build();
        ScriptedModelScenario scenario = new ScriptedModelScenario()
                .respondToolCall("c-1", "refund_order", JsonObject.builder().put("id", "O-1").build())
                .respondText("Refund completed.");

        List<AgentEvent> events;
        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(MOCK_MODEL)
                .providerRegistry(new ProviderRegistry(List.of(scenario)))
                .tool(refundTool)
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun<String> run = session.prompt("Refund O-1");

            ApprovalScenario approvals = ApprovalScenario.of(session);
            SuspensionBatch suspended = approvals.awaitSuspended(run.runId(), Duration.ofSeconds(5L));
            Assertions.assertEquals(1, suspended.items().size());
            Assertions.assertEquals(0, refundTool.invocationCount());

            approvals.approveAll(run.runId(), "alice");

            AgentResult<String> result = run.result().toCompletableFuture().get(10L, TimeUnit.SECONDS);
            events = run.events().historySince(0L).stream()
                    .map(SequencedEvent::event)
                    .toList();
            Assertions.assertEquals(RunState.COMPLETED, result.state());
            Assertions.assertEquals("Refund completed.", result.finalMessage().text());
        }

        Assertions.assertEquals(1, refundTool.invocationCount());
        AgentEventAssertions.assertThat(events)
                .assertCompleted()
                .assertContainsEvent(AgentEvent.SuspensionOpened.class)
                .assertContainsEvent(AgentEvent.RunSuspended.class);
    }

    /** Verifies {@link ApprovalScenario#denyAll} resumes without executing the denied tool. */
    @Test
    void approvalScenarioDenyAllBlocksToolExecution() throws Exception {
        RecordingTool refundTool = RecordingTool.builder("refund_order")
                .requiresApproval(true)
                .returnsText("refunded:O-2")
                .build();
        ScriptedModelScenario scenario = new ScriptedModelScenario()
                .respondToolCall("c-2", "refund_order", JsonObject.builder().put("id", "O-2").build())
                .respondText("Refund was denied.");

        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(MOCK_MODEL)
                .providerRegistry(new ProviderRegistry(List.of(scenario)))
                .tool(refundTool)
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun<String> run = session.prompt("Refund O-2");

            ApprovalScenario approvals = ApprovalScenario.of(session);
            approvals.awaitSuspended(run.runId(), Duration.ofSeconds(5L));
            approvals.denyAll(run.runId(), "bob", "policy violation");

            AgentResult<String> result = run.result().toCompletableFuture().get(10L, TimeUnit.SECONDS);
            Assertions.assertEquals(RunState.COMPLETED, result.state());
            Assertions.assertEquals("Refund was denied.", result.finalMessage().text());
        }

        Assertions.assertEquals(0, refundTool.invocationCount());
    }

    /** Verifies {@link ApprovalScenario#submitInput} completes a built-in {@code ask_user} suspension. */
    @Test
    void approvalScenarioSubmitInputDrivesAskUserTool() throws Exception {
        JsonObject inputSchema = JsonObject.builder()
                .put("type", "object")
                .put("properties", JsonObject.builder()
                        .put("reason", JsonObject.builder().put("type", "string").build())
                        .build())
                .put("required", JsonArray.of(JsonString.of("reason")))
                .build();
        JsonObject askArgs = JsonObject.builder()
                .put("title", "Refund reason")
                .put("schema", inputSchema)
                .build();
        ScriptedModelScenario scenario = new ScriptedModelScenario()
                .respondToolCall("ask-1", "ask_user", askArgs)
                .respondText("Thanks for the details.");

        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(MOCK_MODEL)
                .providerRegistry(new ProviderRegistry(List.of(scenario)))
                .enableAskUserTool(true)
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun<String> run = session.prompt("I want a refund");

            ApprovalScenario approvals = ApprovalScenario.of(session);
            approvals.awaitSuspended(run.runId(), Duration.ofSeconds(5L));
            approvals.submitInput(
                    run.runId(),
                    JsonObject.builder().put("reason", "damaged item").build(),
                    "customer-1");

            AgentResult<String> result = run.result().toCompletableFuture().get(10L, TimeUnit.SECONDS);
            Assertions.assertEquals(RunState.COMPLETED, result.state());
            Assertions.assertEquals("Thanks for the details.", result.finalMessage().text());
        }
    }

    /**
     * Verifies {@link FaultInjectingStore#failOnceOnReadActive} exposes P0-1 compaction lock release:
     * a failed manual compaction immediately releases its session permit so the retry succeeds.
     */
    @Test
    void faultInjectingStoreVerifiesCompactionLockReleaseOnReadActiveFailure() throws Exception {
        FaultInjectingStore faultStore = new FaultInjectingStore(new InMemoryAgentStore());
        ScriptedModelScenario scenario = new ScriptedModelScenario().respondText("Ready.");

        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(MOCK_MODEL)
                .providerRegistry(new ProviderRegistry(List.of(scenario)))
                .store(faultStore)
                .build()) {
            AgentSession session = runtime.openSession();
            session.prompt("Hello").result().toCompletableFuture().get(10L, TimeUnit.SECONDS);

            faultStore.failOnceOnReadActive(() -> new IllegalStateException("transient read error"));
            Assertions.assertThrows(IllegalStateException.class, session::compact);
            Assertions.assertTrue(session.isIdle(), "Session permit must be released on readActive failure");

            Assertions.assertDoesNotThrow(() -> session.compact());
        }
    }

    /** Verifies before-commit skips delegate mutation while after-commit preserves persisted state. */
    @Test
    void faultInjectingStoreInjectsBeforeAndAfterCommitFaults() {
        InMemoryAgentStore delegate = new InMemoryAgentStore();
        FaultInjectingStore faultStore = new FaultInjectingStore(delegate);
        Instant t0 = ManualClock.DEFAULT_INITIAL;
        SessionKey key = SessionKey.of("s-fault");
        faultStore.create(key, "Faults", Map.of());
        RunKey runKey = RunKey.of(key, "r-fault");
        ExecutionFence fence = new ExecutionFence("owner-1", 1L, Instant.now().plusSeconds(300L));
        SessionEntry entry = SessionEntry.message(
                "e-1",
                key.sessionId(),
                null,
                1L,
                new UserMessage(List.of(TextContent.of("start")), t0),
                t0);
        RunProfileSnapshot profile = RunProfileSnapshot.fromProfile(
                RunProfile.defaults("fault-profile", MOCK_MODEL), "1.0", "fp", key);
        StoredRun initialRun = new StoredRun(
                runKey,
                RunState.ACCEPTED,
                ExecutionPhase.PREPARE_TURN,
                0L,
                fence,
                "e-1",
                null,
                profile,
                RunAccounting.ZERO,
                null,
                null,
                null,
                null,
                0,
                null,
                null,
                null,
                t0,
                t0,
                null);
        RunCheckpoint cp0 = new RunCheckpoint(
                runKey, 0L, ExecutionPhase.PREPARE_TURN, 0, "e-1", null, null,
                profile, TurnSnapshot.initial(0), RunAccounting.ZERO,
                OutputProgress.none(), PendingQueues.empty());
        CommitResult started = faultStore.start(new StartRunCommand(
                key, 0L, null, EntryBatch.single(entry), initialRun, cp0,
                "op-fault", "fp-fault", fence, List.of()));

        RunCheckpoint cp1 = new RunCheckpoint(
                runKey, 1L, ExecutionPhase.CALL_MODEL, 0, "e-1", null, null,
                profile, TurnSnapshot.initial(0), RunAccounting.ZERO,
                OutputProgress.none(), PendingQueues.empty());
        RunCommit.AdvancePhase advance = new RunCommit.AdvancePhase(
                runKey,
                started.run().revision(),
                "e-1",
                fence,
                ExecutionPhase.CALL_MODEL,
                RunState.RUNNING,
                cp1,
                List.of());

        // Before-commit fault aborts before delegate sees the write.
        faultStore.failOnceBeforeCommit(
                RunCommit.AdvancePhase.class::isInstance,
                () -> new IllegalStateException("crash before commit"));
        Assertions.assertThrows(IllegalStateException.class, () -> faultStore.commit(advance));
        Assertions.assertEquals(0L, delegate.findRun(runKey).orElseThrow().revision());

        // After-commit fault throws AFTER delegate already persisted the state transition.
        faultStore.failOnceAfterCommit(
                RunCommit.AdvancePhase.class::isInstance,
                () -> new IllegalStateException("crash after commit"));
        Assertions.assertThrows(IllegalStateException.class, () -> faultStore.commit(advance));
        Assertions.assertEquals(1L, delegate.findRun(runKey).orElseThrow().revision());
        Assertions.assertEquals(ExecutionPhase.CALL_MODEL, delegate.findRun(runKey).orElseThrow().phase());

        faultStore.clearFaults();
    }

    /**
     * Verifies before-start skips delegate persistence while after-start throws after the run is
     * durably stored, supporting ambiguous admission ({@code RUN_ADMISSION_OUTCOME_UNKNOWN}) tests.
     */
    @Test
    void faultInjectingStoreInjectsBeforeAndAfterStartFaults() {
        InMemoryAgentStore delegate = new InMemoryAgentStore();
        FaultInjectingStore faultStore = new FaultInjectingStore(delegate);
        Instant t0 = ManualClock.DEFAULT_INITIAL;
        SessionKey key = SessionKey.of("s-start-fault");
        faultStore.create(key, "Start Faults", Map.of());
        RunKey runKey = RunKey.of(key, "r-start-fault");
        ExecutionFence fence = new ExecutionFence("owner-1", 1L, Instant.now().plusSeconds(300L));
        SessionEntry entry = SessionEntry.message(
                "e-1",
                key.sessionId(),
                null,
                1L,
                new UserMessage(List.of(TextContent.of("start")), t0),
                t0);
        RunProfileSnapshot profile = RunProfileSnapshot.fromProfile(
                RunProfile.defaults("start-fault-profile", MOCK_MODEL), "1.0", "fp", key);
        StoredRun initialRun = new StoredRun(
                runKey, RunState.ACCEPTED, ExecutionPhase.PREPARE_TURN, 0L, fence,
                "e-1", null, profile, RunAccounting.ZERO,
                null, null, null, null, 0, null, null, null, t0, t0, null);
        RunCheckpoint cp0 = new RunCheckpoint(
                runKey, 0L, ExecutionPhase.PREPARE_TURN, 0, "e-1", null, null,
                profile, TurnSnapshot.initial(0), RunAccounting.ZERO,
                OutputProgress.none(), PendingQueues.empty());
        StartRunCommand command = new StartRunCommand(
                key, 0L, null, EntryBatch.single(entry), initialRun, cp0,
                "op-start-fault", "fp-start-fault", fence, List.of());

        faultStore.failOnceBeforeStart(
                ignored -> true, () -> new IllegalStateException("crash before start"));
        Assertions.assertThrows(IllegalStateException.class, () -> faultStore.start(command));
        Assertions.assertTrue(delegate.findRun(runKey).isEmpty());

        faultStore.failOnceAfterStart(
                ignored -> true, () -> new IllegalStateException("ack lost after start"));
        Assertions.assertThrows(IllegalStateException.class, () -> faultStore.start(command));
        Assertions.assertTrue(delegate.findRun(runKey).isPresent());

        faultStore.clearFaults();
    }
}
