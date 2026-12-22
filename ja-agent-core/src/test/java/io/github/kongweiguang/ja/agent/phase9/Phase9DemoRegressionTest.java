/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.phase9;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.application.AgentRuntime;
import io.github.kongweiguang.ja.agent.application.AgentSession;
import io.github.kongweiguang.ja.agent.application.OutputContracts;
import io.github.kongweiguang.ja.agent.domain.execution.ExecutionPhase;
import io.github.kongweiguang.ja.agent.domain.execution.OutputProgress;
import io.github.kongweiguang.ja.agent.domain.execution.PendingQueues;
import io.github.kongweiguang.ja.agent.domain.execution.RunCheckpoint;
import io.github.kongweiguang.ja.agent.domain.execution.TurnSnapshot;
import io.github.kongweiguang.ja.agent.domain.governance.MoneyAmount;
import io.github.kongweiguang.ja.agent.domain.governance.RunAccounting;
import io.github.kongweiguang.ja.agent.domain.governance.RunBudget;
import io.github.kongweiguang.ja.agent.domain.intent.OutcomeDisposition;
import io.github.kongweiguang.ja.agent.domain.intent.OutcomeResolutionRequest;
import io.github.kongweiguang.ja.agent.domain.intent.ToolIntent;
import io.github.kongweiguang.ja.agent.domain.intent.ToolIntentState;
import io.github.kongweiguang.ja.agent.domain.output.OutputContract;
import io.github.kongweiguang.ja.agent.domain.profile.RunProfile;
import io.github.kongweiguang.ja.agent.domain.profile.RunProfileSnapshot;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.ExecutionFence;
import io.github.kongweiguang.ja.agent.domain.run.RunKey;
import io.github.kongweiguang.ja.agent.domain.run.RunOptions;
import io.github.kongweiguang.ja.agent.domain.run.RunRequest;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.CommitResult;
import io.github.kongweiguang.ja.agent.domain.session.EntryBatch;
import io.github.kongweiguang.ja.agent.domain.session.RunCommit;
import io.github.kongweiguang.ja.agent.domain.session.SessionConflictException;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.StartRunCommand;
import io.github.kongweiguang.ja.agent.domain.session.StoredRun;
import io.github.kongweiguang.ja.agent.domain.session.SuspensionSubmitResult;
import io.github.kongweiguang.ja.agent.domain.suspension.ApprovalAnswer;
import io.github.kongweiguang.ja.agent.domain.suspension.ApprovalRequest;
import io.github.kongweiguang.ja.agent.domain.suspension.InputSubmission;
import io.github.kongweiguang.ja.agent.domain.suspension.ItemState;
import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionItem;
import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionState;
import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionSubmission;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ReplayPolicy;
import io.github.kongweiguang.ja.agent.domain.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.domain.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.domain.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.agent.infrastructure.store.InMemorySessionStore;
import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.ai.domain.spi.ProviderRegistry;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Regression tests for root causes uncovered during Ja 1.0 demo integration: optional allowlisted
 * tools during suspension resume, durable {@code terminalResultJson} for typed record contracts,
 * and timestamp-independent idempotent start fingerprints.
 *
 * @author kongweiguang
 */
class Phase9DemoRegressionTest {
    /** Typed record verifying {@code terminalResultJson} is persisted for non-JsonObject contracts. */
    record IncidentSummary(String title, String severity) {
    }

    /** Resumes an approval batch even when profile allowlist names an unregistered optional tool. */
    @Test
    void suspensionResumesWhenProfileAllowlistContainsOptionalUnregisteredTool() throws Exception {
        AtomicInteger executions = new AtomicInteger();
        AgentTool refundTool = approvalTool("refund_order", executions);
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueToolCall(
                        "call-1",
                        "refund_order",
                        JsonObject.builder().put("orderId", "O-1").build())
                .enqueueText("refund done");
        InMemorySessionStore store = new InMemorySessionStore();
        ModelRef model = ModelRef.mock("resume-optional-tool");
        RunProfile profile = RunProfile.builder("assistant", model)
                .allowedTools(Set.of("refund_order", "optional_unregistered_skill_tool"))
                .build();

        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(model)
                .providerRegistry(new ProviderRegistry(List.of(provider)))
                .store(store)
                .tool(refundTool)
                .profile(profile)
                .defaultProfile("assistant")
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun<String> run = session.start(RunRequest.of("please refund"));
            RunKey runKey = run.runKey();

            SuspensionBatch batch = awaitOpenSuspension(session, runKey.runId());
            SuspensionSubmitResult submitted = session.submitSuspension(
                    runKey.runId(),
                    batch.batchId(),
                    new SuspensionSubmission(
                            batch.items().getFirst().itemId(),
                            batch.revision(),
                            "approve-1",
                            "operator-1",
                            new ApprovalAnswer(true, "approved")));
            assertTrue(submitted.becameReady());

            AgentResult<String> result = Phase9TestFixtures.await(run);
            assertEquals(RunState.COMPLETED, result.state());
            assertEquals(1, executions.get());
        }
    }

    /** Persists validated JSON object onto {@link StoredRun#terminalResultJson()} for record contracts. */
    @Test
    void typedRecordOutputContractPersistsTerminalResultJson() throws Exception {
        InMemorySessionStore store = new InMemorySessionStore();
        ModelRef model = ModelRef.mock("record-output");
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueText("{\"title\":\"Outage\",\"severity\":\"high\"}");
        OutputContract<IncidentSummary> contract =
                OutputContracts.forRecord("incident-summary", IncidentSummary.class);

        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(model)
                .providerRegistry(new ProviderRegistry(List.of(provider)))
                .store(store)
                .outputContract(contract)
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun<IncidentSummary> run = session.promptStructured(
                    UserMessage.text("summarize"), contract);
            AgentResult<IncidentSummary> result = Phase9TestFixtures.await(run);
            assertEquals(RunState.COMPLETED, result.state());
            assertEquals("Outage", result.value().title());

            StoredRun stored = store.findRun(run.runKey()).orElseThrow();
            assertNotNull(stored.terminalResultJson());
            assertEquals("Outage", stored.terminalResultJson().getString("title"));
            assertEquals("high", stored.terminalResultJson().getString("severity"));
        }
    }

    /** Ignores wall-clock {@link UserMessage#timestamp()} when validating idempotent start retries. */
    @Test
    void idempotentStartRetryIgnoresUserMessageTimestamp() throws Exception {
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueText("done");
        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(ModelRef.mock("idempotent-ts"))
                .providerRegistry(new ProviderRegistry(List.of(provider)))
                .build()) {
            AgentSession session = runtime.openSession();
            UserMessage first = new UserMessage(
                    List.of(TextContent.of("same prompt")), Instant.parse("2026-01-01T00:00:00Z"));
            UserMessage retry = new UserMessage(
                    List.of(TextContent.of("same prompt")), Instant.parse("2026-01-01T00:00:05Z"));

            AgentRun<String> firstRun = session.start(
                    new RunRequest<>(first, "op-same-ts", null, RunOptions.empty(), null));
            assertEquals(RunState.COMPLETED, Phase9TestFixtures.await(firstRun).state());

            AgentRun<String> replayRun = session.start(
                    new RunRequest<>(retry, "op-same-ts", null, RunOptions.empty(), null));
            assertEquals(firstRun.runKey(), replayRun.runKey());
        }
    }

    /**
     * Preserves {@code run.revision() == checkpoint.revision()} across multiple suspensions
     * ({@code ask_user} followed by approval-gated {@code refund_order}) until completion.
     */
    @Test
    void multiSuspensionPreservesRunAndCheckpointRevision() throws Exception {
        AtomicInteger executions = new AtomicInteger();
        AgentTool refundTool = approvalTool("refund_order", executions);
        JsonObject askArgs = JsonObject.builder()
                .put("title", "Provide Order ID")
                .put("description", "Which order should be refunded?")
                .put("schema", JsonObject.builder()
                        .put("type", "object")
                        .put("properties", JsonObject.builder()
                                .put("orderId", JsonObject.builder().put("type", "string").build())
                                .build())
                        .put("required", JsonArray.of(JsonString.of("orderId")))
                        .build())
                .build();
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueToolCall("call-ask", "ask_user", askArgs)
                .enqueueToolCall(
                        "call-refund",
                        "refund_order",
                        JsonObject.builder().put("orderId", "O-42").build())
                .enqueueText("multi-suspension done");
        InMemorySessionStore store = new InMemorySessionStore();
        ModelRef model = ModelRef.mock("multi-suspend");

        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(model)
                .providerRegistry(new ProviderRegistry(List.of(provider)))
                .store(store)
                .tool(refundTool)
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun<String> run = session.start(RunRequest.of("refund my order"));
            RunKey runKey = run.runKey();

            SuspensionBatch firstBatch = awaitOpenSuspension(session, runKey.runId());
            StoredRun firstStored = store.findRun(runKey).orElseThrow();
            RunCheckpoint firstCheckpoint = store.findCheckpoint(runKey).orElseThrow();
            assertEquals(firstStored.revision(), firstCheckpoint.revision());

            SuspensionSubmitResult inputSubmitted = session.submitSuspension(
                    runKey.runId(),
                    firstBatch.batchId(),
                    new SuspensionSubmission(
                            firstBatch.items().getFirst().itemId(),
                            firstBatch.revision(),
                            "input-1",
                            "user-1",
                            new InputSubmission(JsonObject.builder().put("orderId", "O-42").build())));
            assertTrue(inputSubmitted.becameReady());

            SuspensionBatch secondBatch = awaitNextOpenSuspension(
                    session, runKey.runId(), firstBatch.batchId());
            StoredRun secondStored = store.findRun(runKey).orElseThrow();
            RunCheckpoint secondCheckpoint = store.findCheckpoint(runKey).orElseThrow();
            assertEquals(secondStored.revision(), secondCheckpoint.revision());

            SuspensionSubmitResult approvalSubmitted = session.submitSuspension(
                    runKey.runId(),
                    secondBatch.batchId(),
                    new SuspensionSubmission(
                            secondBatch.items().getFirst().itemId(),
                            secondBatch.revision(),
                            "approve-2",
                            "operator-1",
                            new ApprovalAnswer(true, "approved")));
            assertTrue(approvalSubmitted.becameReady());

            AgentResult<String> result = Phase9TestFixtures.await(run);
            assertEquals(RunState.COMPLETED, result.state());
            assertEquals(1, executions.get());
        }
    }

    /**
     * Verifies {@code TERMINATE_RUN} records {@code RUN_OUTCOME_UNKNOWN} error metadata, replays
     * idempotently after terminalization, rejects mismatched operation keys, and blocks
     * {@code abort()} while in {@code OUTCOME_UNKNOWN}.
     */
    @Test
    void resolveUnknownOutcomeTerminatePopulatesErrorAndReplaysIdempotently() {
        Phase9TestFixtures.MutableClock clock =
                new Phase9TestFixtures.MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        InMemorySessionStore store = new InMemorySessionStore();
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider();

        try (AgentRuntime runtime = Phase9TestFixtures.runtime(provider)
                .store(store)
                .clock(clock)
                .build()) {
            SessionKey sessionKey = new SessionKey("tenant-a", "user-1", "unk-terminate");
            AgentSession session = runtime.openSession(sessionKey);
            RunKey runKey = seedOutcomeUnknownRun(store, runtime, sessionKey, "run-unk-term", clock);
            StoredRun unknownRun = store.findRun(runKey).orElseThrow();

            AgentRun<?> handle = session.findRun(runKey.runId()).orElseThrow();
            JaException abortError = assertThrows(JaException.class, () -> handle.abort("cancel"));
            assertEquals(JaErrorCode.RUN_OUTCOME_UNKNOWN, abortError.errorCode());

            OutcomeResolutionRequest terminateRequest = new OutcomeResolutionRequest(
                    runKey,
                    "batch-1",
                    0,
                    unknownRun.revision(),
                    OutcomeDisposition.TERMINATE_RUN,
                    "ops-admin",
                    "manual abort after audit",
                    "op-term-1",
                    null);
            CommitResult first = session.resolveUnknownOutcome(terminateRequest);
            assertEquals(RunState.FAILED, first.run().state());
            assertEquals(JaErrorCode.RUN_OUTCOME_UNKNOWN.code(), first.run().errorCode());
            assertEquals("manual abort after audit", first.run().errorMessage());

            CommitResult replay = session.resolveUnknownOutcome(terminateRequest);
            assertTrue(replay.idempotentReplay());
            assertEquals(RunState.FAILED, replay.run().state());

            OutcomeResolutionRequest conflicting = new OutcomeResolutionRequest(
                    runKey,
                    "batch-1",
                    0,
                    unknownRun.revision(),
                    OutcomeDisposition.CONFIRM_SUCCEEDED,
                    "ops-admin",
                    "conflicting replay",
                    "op-term-1",
                    ToolResult.text("ok"));
            assertThrows(
                    SessionConflictException.class,
                    () -> session.resolveUnknownOutcome(conflicting));
        }
    }

    /**
     * Verifies post-restart {@code CONFIRM_SUCCEEDED} resolution assigns a live fence, resumes to
     * completion, and replays idempotently even after the run reaches {@code COMPLETED}.
     */
    @Test
    void resolveUnknownOutcomeReplaysIdempotentlyAfterCompletion() throws Exception {
        Phase9TestFixtures.MutableClock clock =
                new Phase9TestFixtures.MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        InMemorySessionStore store = new InMemorySessionStore();
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueText("completed after confirm");

        try (AgentRuntime runtime = Phase9TestFixtures.runtime(provider)
                .store(store)
                .clock(clock)
                .build()) {
            SessionKey sessionKey = new SessionKey("tenant-a", "user-1", "unk-confirm");
            AgentSession session = runtime.openSession(sessionKey);
            RunKey runKey = seedOutcomeUnknownRun(store, runtime, sessionKey, "run-unk-confirm", clock);

            // Simulate restart after lease expiry.
            clock.advance(Duration.ofMinutes(10L));
            StoredRun unknownRun = store.findRun(runKey).orElseThrow();
            OutcomeResolutionRequest confirmRequest = new OutcomeResolutionRequest(
                    runKey,
                    "batch-1",
                    0,
                    unknownRun.revision(),
                    OutcomeDisposition.CONFIRM_SUCCEEDED,
                    "ops-admin",
                    "verified downstream",
                    "op-confirm-1",
                    ToolResult.text("confirmed"));

            CommitResult resolved = session.resolveUnknownOutcome(confirmRequest);
            assertEquals(RunState.RUNNING, resolved.run().state());
            assertNull(resolved.run().fence());

            Phase9TestFixtures.awaitUntil(
                    "confirmed run completion",
                    () -> store.findRun(runKey).map(r -> r.state() == RunState.COMPLETED).orElse(false));

            CommitResult replay = session.resolveUnknownOutcome(confirmRequest);
            assertTrue(replay.idempotentReplay());
            assertEquals(RunState.COMPLETED, replay.run().state());
        }
    }

    /** Verifies {@link RunBudget#narrow} enforces stricter caps and rejects currency mismatches. */
    @Test
    void runBudgetNarrowPreventsEscalationAndRejectsCurrencyMismatch() {
        RunBudget ceiling = RunBudget.builder()
                .maxModelCalls(5)
                .maxToolCalls(10)
                .maxTotalTokens(1_000L)
                .maxActiveDuration(Duration.ofSeconds(30L))
                .maxCost(new MoneyAmount(new BigDecimal("2.00"), "USD"))
                .build();
        RunBudget requested = RunBudget.builder()
                .maxModelCalls(10)
                .maxToolCalls(3)
                .maxActiveDuration(Duration.ofMinutes(1L))
                .maxCost(new MoneyAmount(new BigDecimal("1.50"), "USD"))
                .build();

        RunBudget narrowed = RunBudget.narrow(ceiling, requested);
        assertEquals(5, narrowed.maxModelCalls());
        assertEquals(3, narrowed.maxToolCalls());
        assertEquals(1_000L, narrowed.maxTotalTokens());
        assertEquals(Duration.ofSeconds(30L), narrowed.maxActiveDuration());
        assertEquals(0, narrowed.maxCost().amount().compareTo(new BigDecimal("1.50")));

        RunBudget eurBudget = RunBudget.builder()
                .maxCost(new MoneyAmount(new BigDecimal("1.00"), "EUR"))
                .build();
        JaException mismatch = assertThrows(
                JaException.class, () -> RunBudget.narrow(ceiling, eurBudget));
        assertEquals(JaErrorCode.INVALID_ARGUMENT, mismatch.errorCode());
    }

    /** Replays in-flight start retries without SessionBusyException and rejects conflicts. */
    @Test
    void inFlightIdempotentStartReplaysWithoutBusyAndRejectsDifferentPrompt() throws Exception {
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueText("slow response");
        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(ModelRef.mock("inflight-idempotent"))
                .providerRegistry(new ProviderRegistry(List.of(provider)))
                .build()) {
            AgentSession session = runtime.openSession();
            RunRequest<String> request = new RunRequest<>(
                    UserMessage.text("hello inflight"), "op-inflight-1", null, RunOptions.empty(), null);
            AgentRun<String> first = session.start(request);
            AgentRun<String> replay = session.start(request);
            assertEquals(first.runKey(), replay.runKey());

            RunRequest<String> conflicting = new RunRequest<>(
                    UserMessage.text("different prompt"), "op-inflight-1", null, RunOptions.empty(), null);
            assertThrows(
                    io.github.kongweiguang.ja.agent.domain.session.SessionConflictException.class,
                    () -> session.start(conflicting));

            assertEquals(RunState.COMPLETED, Phase9TestFixtures.await(first).state());
        }
    }

    private static RunKey seedOutcomeUnknownRun(
            InMemorySessionStore store,
            AgentRuntime runtime,
            SessionKey sessionKey,
            String runId,
            Phase9TestFixtures.MutableClock clock) {
        RunProfile profile = runtime.defaultProfile();
        RunProfileSnapshot snapshot = RunProfileSnapshot.fromProfile(
                profile, "1.0", AgentRuntime.profileFingerprint(profile), sessionKey);
        RunKey runKey = RunKey.of(sessionKey, runId);
        ExecutionFence initialFence = new ExecutionFence(
                "seed-owner", 1L, clock.instant().plusSeconds(60L));
        StoredRun initialRun = new StoredRun(
                runKey,
                RunState.RUNNING,
                ExecutionPhase.EXECUTE_TOOLS,
                0L,
                initialFence,
                null,
                null,
                snapshot,
                RunAccounting.ZERO,
                null,
                null,
                null,
                null,
                0,
                null,
                null,
                null,
                clock.instant(),
                clock.instant(),
                null);
        RunCheckpoint initialCheckpoint = new RunCheckpoint(
                runKey,
                0L,
                ExecutionPhase.EXECUTE_TOOLS,
                0,
                null,
                null,
                null,
                snapshot,
                TurnSnapshot.initial(0),
                RunAccounting.ZERO,
                OutputProgress.none(),
                PendingQueues.empty());
        CommitResult started = store.start(new StartRunCommand(
                sessionKey,
                0L,
                null,
                EntryBatch.of(List.of()),
                initialRun,
                initialCheckpoint,
                "seed-start-" + runId,
                "fp-" + runId,
                initialFence,
                List.of()));
        ToolIntent unknownIntent = new ToolIntent(
                runKey,
                "batch-1",
                0,
                "call-1",
                "refund",
                JsonObject.empty(),
                "fp-tool",
                ReplayPolicy.NEVER,
                "exec-" + runId,
                ToolIntentState.OUTCOME_UNKNOWN,
                1,
                initialFence.generation(),
                null,
                null,
                null,
                clock.instant());
        RunCheckpoint suspendedCheckpoint = new RunCheckpoint(
                runKey,
                started.run().revision() + 1L,
                ExecutionPhase.EXECUTE_TOOLS,
                0,
                started.session().tipEntryId(),
                null,
                "batch-1",
                snapshot,
                TurnSnapshot.initial(0),
                RunAccounting.ZERO,
                OutputProgress.none(),
                PendingQueues.empty());
        SuspensionBatch batch = new SuspensionBatch(
                "batch-1",
                runKey,
                0L,
                SuspensionState.OPEN,
                List.of(new SuspensionItem(
                        "item-1",
                        0,
                        unknownIntent.intentId(),
                        new ApprovalRequest("call-1", "refund", JsonObject.empty(), "confirm"),
                        clock.instant().plusSeconds(60L),
                        ItemState.PENDING,
                        null,
                        null,
                        null,
                        null)),
                clock.instant(),
                null);
        store.commit(new RunCommit.OpenSuspension(
                runKey,
                started.run().revision(),
                started.session().tipEntryId(),
                initialFence,
                EntryBatch.of(List.of()),
                List.of(unknownIntent),
                batch,
                suspendedCheckpoint,
                List.of()));
        store.submit(
                runKey,
                "batch-1",
                new SuspensionSubmission(
                        "item-1",
                        0L,
                        "op-approve-" + runId,
                        "operator",
                        new ApprovalAnswer(true, "approved")),
                clock.instant());
        StoredRun afterOpen = store.findRun(runKey).orElseThrow();
        ExecutionFence unknownFence = store.claim(
                runKey,
                "recovery-owner",
                clock.instant(),
                clock.instant().plusSeconds(60L)).orElseThrow();
        store.commit(new RunCommit.AdvancePhase(
                runKey,
                afterOpen.revision(),
                started.session().tipEntryId(),
                unknownFence,
                ExecutionPhase.EXECUTE_TOOLS,
                RunState.OUTCOME_UNKNOWN,
                new RunCheckpoint(
                        runKey,
                        afterOpen.revision() + 1L,
                        ExecutionPhase.EXECUTE_TOOLS,
                        0,
                        started.session().tipEntryId(),
                        null,
                        "batch-1",
                        snapshot,
                        TurnSnapshot.initial(0),
                        RunAccounting.ZERO,
                        OutputProgress.none(),
                        PendingQueues.empty()),
                List.of()));
        return runKey;
    }

    private static SuspensionBatch awaitNextOpenSuspension(
            AgentSession session, String runId, String previousBatchId)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            var batch = session.openSuspension(runId);
            if (batch.isPresent() && !batch.get().batchId().equals(previousBatchId)) {
                return batch.get();
            }
            Thread.sleep(15L);
        }
        throw new AssertionError("Next suspension batch did not open for run " + runId);
    }

    private static SuspensionBatch awaitOpenSuspension(AgentSession session, String runId)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            var batch = session.openSuspension(runId);
            if (batch.isPresent()) {
                return batch.get();
            }
            Thread.sleep(15L);
        }
        throw new AssertionError("Suspension batch did not open for run " + runId);
    }

    private static AgentTool approvalTool(String name, AtomicInteger executions) {
        return new AgentTool() {
            private final ToolDefinition definition = new ToolDefinition(
                    name,
                    "Approval-gated test tool",
                    JsonObject.builder().put("type", "object").build());

            @Override
            public ToolDefinition definition() {
                return definition;
            }

            @Override
            public ToolFlags flags() {
                return ToolFlags.builder().requiresApproval(true).concurrencySafe(false).build();
            }

            @Override
            public CompletionStage<ToolResult> execute(
                    ToolCallContext context,
                    JsonObject arguments,
                    CancellationToken cancellation,
                    ToolUpdateSink updates) {
                executions.incrementAndGet();
                return CompletableFuture.completedFuture(ToolResult.text("ok"));
            }
        };
    }
}
