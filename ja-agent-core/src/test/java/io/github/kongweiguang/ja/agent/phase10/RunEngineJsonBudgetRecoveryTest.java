/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.phase10;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.context.CompactionOutcome;
import io.github.kongweiguang.ja.agent.context.ContextManager;
import io.github.kongweiguang.ja.agent.context.ContextPolicy;
import io.github.kongweiguang.ja.agent.context.DefaultTokenEstimator;
import io.github.kongweiguang.ja.agent.event.AgentEvent;
import io.github.kongweiguang.ja.agent.execution.ExecutionPhase;
import io.github.kongweiguang.ja.agent.execution.OutputProgress;
import io.github.kongweiguang.ja.agent.execution.PendingQueues;
import io.github.kongweiguang.ja.agent.execution.RunCheckpoint;
import io.github.kongweiguang.ja.agent.execution.TurnSnapshot;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntent;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntentState;
import io.github.kongweiguang.ja.agent.execution.internal.RunEngine;
import io.github.kongweiguang.ja.agent.execution.internal.ToolBatchExecutor;
import io.github.kongweiguang.ja.agent.execution.internal.ToolBatchPreflight;
import io.github.kongweiguang.ja.agent.governance.CostEstimator;
import io.github.kongweiguang.ja.agent.governance.ExecutionAdmissionController;
import io.github.kongweiguang.ja.agent.governance.ExecutionAdmissionPolicy;
import io.github.kongweiguang.ja.agent.governance.LoopGuardPolicy;
import io.github.kongweiguang.ja.agent.governance.RunAccounting;
import io.github.kongweiguang.ja.agent.governance.RunBudget;
import io.github.kongweiguang.ja.agent.internal.QueueDrainMode;
import io.github.kongweiguang.ja.agent.output.OutputContract;
import io.github.kongweiguang.ja.agent.output.StructuredOutputCoordinator;
import io.github.kongweiguang.ja.agent.output.StructuredOutputJson;
import io.github.kongweiguang.ja.agent.phase9.Phase9TestFixtures;
import io.github.kongweiguang.ja.agent.profile.RequestPlanner;
import io.github.kongweiguang.ja.agent.profile.RunProfile;
import io.github.kongweiguang.ja.agent.profile.RunProfileSnapshot;
import io.github.kongweiguang.ja.agent.run.AgentResult;
import io.github.kongweiguang.ja.agent.run.ExecutionFence;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.session.EntryBatch;
import io.github.kongweiguang.ja.agent.session.EntryType;
import io.github.kongweiguang.ja.agent.session.SessionEntry;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.store.StoredRun;
import io.github.kongweiguang.ja.agent.store.codec.MessageCodec;
import io.github.kongweiguang.ja.agent.store.command.CommitResult;
import io.github.kongweiguang.ja.agent.store.command.RunCommit;
import io.github.kongweiguang.ja.agent.store.command.StartRunCommand;
import io.github.kongweiguang.ja.agent.store.local.InMemoryAgentStore;
import io.github.kongweiguang.ja.agent.subrun.SubRunPolicy;
import io.github.kongweiguang.ja.agent.suspension.ApprovalPolicy;
import io.github.kongweiguang.ja.agent.suspension.AskUserTool;
import io.github.kongweiguang.ja.agent.suspension.ChildOutcomeSummary;
import io.github.kongweiguang.ja.agent.suspension.ChildWaitRequest;
import io.github.kongweiguang.ja.agent.suspension.ChildWaitResult;
import io.github.kongweiguang.ja.agent.suspension.InputRequest;
import io.github.kongweiguang.ja.agent.suspension.InputSubmission;
import io.github.kongweiguang.ja.agent.suspension.ItemState;
import io.github.kongweiguang.ja.agent.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.agent.suspension.SuspensionItem;
import io.github.kongweiguang.ja.agent.suspension.SuspensionState;
import io.github.kongweiguang.ja.agent.tool.AgentTool;
import io.github.kongweiguang.ja.agent.tool.ReplayPolicy;
import io.github.kongweiguang.ja.agent.tool.ToolCatalog;
import io.github.kongweiguang.ja.agent.tool.ToolExecutionPolicy;
import io.github.kongweiguang.ja.agent.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.tool.ToolResult;
import io.github.kongweiguang.ja.agent.tool.internal.NetworkntJsonSchemaValidator;
import io.github.kongweiguang.ja.agent.trace.ExecutionTraceBridge;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.json.JsonArray;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.json.JsonString;
import io.github.kongweiguang.ja.ai.media.AttachmentPolicy;
import io.github.kongweiguang.ja.ai.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.PromptCachePolicy;
import io.github.kongweiguang.ja.ai.model.StopReason;
import io.github.kongweiguang.ja.ai.model.TextContent;
import io.github.kongweiguang.ja.ai.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.model.ToolCall;
import io.github.kongweiguang.ja.ai.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.model.Usage;
import io.github.kongweiguang.ja.ai.model.UserMessage;
import io.github.kongweiguang.ja.ai.spi.FallbackModelRouter;
import io.github.kongweiguang.ja.ai.spi.ProviderRegistry;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Focused regression tests for P1-01 canonical JSON serialization and token estimation,
 * P1-09 {@code FINALIZE_RUN} terminal recovery invariants, and P1-11(b) pre-execution tool
 * budget reservation in {@link RunEngine}.
 *
 * @author kongweiguang
 */
class RunEngineJsonBudgetRecoveryTest {
    private static final Instant BASE_TIME = Instant.parse("2026-04-01T10:00:00Z");

    /**
     * P1-01: verifies {@code ask_user} {@link InputSubmission} text is real parseable JSON
     * preserving quotes, newlines, and Chinese text instead of Java record {@code toString()}.
     */
    @Test
    void askUserSuspensionAnswerSerializesValidJsonText() {
        Phase9TestFixtures.MutableClock clock = new Phase9TestFixtures.MutableClock(BASE_TIME);
        InMemoryAgentStore store = new InMemoryAgentStore(clock);
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueText("received");
        ModelRef model = ModelRef.mock("test-model");
        SessionKey sessionKey = new SessionKey("t", "u", "s-ask-json");
        RunProfileSnapshot snapshot = defaultSnapshot(model, sessionKey, RunBudget.unlimited());

        String note = "包含\"引号\"、\n换行与中文";
        JsonObject submittedValues = JsonObject.builder()
                .put("note", note)
                .put("confirm", true)
                .build();
        CommitResult started = seedRunWithToolCalls(
                store,
                sessionKey,
                "run-ask-json",
                snapshot,
                List.of(ToolCall.of("call-ask", AskUserTool.TOOL_NAME, JsonObject.empty())),
                RunState.RUNNING,
                ExecutionPhase.PREPARE_TOOLS,
                null,
                null,
                clock);
        ToolIntent intent = preparedIntent(
                started.run().key(), "batch-ask", 0, "call-ask", AskUserTool.TOOL_NAME, "fp-ask",
                ReplayPolicy.SAFE, started.run().fence().generation(), clock.instant());
        SuspensionItem answered = new SuspensionItem(
                "item-ask",
                0,
                intent.intentId(),
                new InputRequest("Confirm", "中文说明", Phase9TestFixtures.openObjectSchema()),
                BASE_TIME.plus(Duration.ofMinutes(5L)),
                ItemState.ANSWERED,
                new InputSubmission(submittedValues),
                "user-1",
                "op-ask-1",
                BASE_TIME.plusSeconds(10L));
        SuspensionBatch batch = new SuspensionBatch(
                "batch-ask",
                started.run().key(),
                2L,
                SuspensionState.READY,
                List.of(answered),
                BASE_TIME,
                BASE_TIME.plusSeconds(10L));
        CommitResult ready = commitExecuteToolsBatch(
                store, started, "batch-ask", List.of(intent), batch, RunAccounting.ZERO, clock);

        RunEngine engine = newEngine(store, provider, clock);
        AtomicReference<AgentResult<?>> terminal = new AtomicReference<>();
        engine.advance(minimalHandle(started.run().key(), new ToolCatalog().register(AskUserTool.instance()).freeze(),
                terminal), ready.run().fence());

        assertEquals(RunState.COMPLETED, terminal.get().state());
        ToolResultMessage toolMessage = findToolResultMessages(store, sessionKey).getFirst();
        String wireText = ((TextContent) toolMessage.content().getFirst()).text();
        assertFalse(wireText.contains("JsonObject["), "Unexpected record AST leakage: " + wireText);
        JsonObject parsed = Phase9TestFixtures.jsonCodec().parseObject(wireText);
        assertEquals(note, ((JsonString) parsed.get("note")).value());
        assertEquals(submittedValues, parsed);
    }

    /**
     * P1-01: verifies {@link ChildWaitResult} summary text is valid parseable JSON with escaped
     * quotes, newlines, and Chinese text instead of {@code JsonObject.toString()} AST output.
     */
    @Test
    void childWaitResultSerializesValidJsonSummaryText() {
        Phase9TestFixtures.MutableClock clock = new Phase9TestFixtures.MutableClock(BASE_TIME);
        InMemoryAgentStore store = new InMemoryAgentStore(clock);
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueText("done");
        ModelRef model = ModelRef.mock("test-model");
        SessionKey sessionKey = new SessionKey("t", "u", "s-wait-json");
        RunProfileSnapshot snapshot = defaultSnapshot(model, sessionKey, RunBudget.unlimited());

        String summaryText = "子任务\"完成\"\n结果正常";
        String errorText = "告警: \"重试\"\n已恢复";
        JsonObject childStructured = JsonObject.builder()
                .put("label", "中文标签\"A\"")
                .build();
        RunKey childKey = RunKey.of(new SessionKey("t", "u", "s-child"), "r-child-1");
        ChildWaitResult waitResult = new ChildWaitResult(
                List.of(new ChildOutcomeSummary(
                        childKey, RunState.COMPLETED, summaryText, childStructured, errorText)),
                false);

        CommitResult started = seedRunWithToolCalls(
                store,
                sessionKey,
                "run-wait-json",
                snapshot,
                List.of(ToolCall.of("call-wait", "await_children", JsonObject.empty())),
                RunState.RUNNING,
                ExecutionPhase.PREPARE_TOOLS,
                null,
                null,
                clock);
        ToolIntent intent = preparedIntent(
                started.run().key(), "batch-wait", 0, "call-wait", "await_children", "fp-wait",
                ReplayPolicy.SAFE, started.run().fence().generation(), clock.instant());
        SuspensionItem answered = new SuspensionItem(
                "item-wait",
                0,
                intent.intentId(),
                new ChildWaitRequest(List.of(childKey), true, BASE_TIME.plus(Duration.ofMinutes(5L))),
                BASE_TIME.plus(Duration.ofMinutes(5L)),
                ItemState.ANSWERED,
                waitResult,
                "runtime",
                "op-wait-1",
                BASE_TIME.plusSeconds(15L));
        SuspensionBatch batch = new SuspensionBatch(
                "batch-wait",
                started.run().key(),
                2L,
                SuspensionState.READY,
                List.of(answered),
                BASE_TIME,
                BASE_TIME.plusSeconds(15L));
        CommitResult ready = commitExecuteToolsBatch(
                store, started, "batch-wait", List.of(intent), batch, RunAccounting.ZERO, clock);

        RunEngine engine = newEngine(store, provider, clock);
        AtomicReference<AgentResult<?>> terminal = new AtomicReference<>();
        engine.advance(minimalHandle(started.run().key(), new ToolCatalog().freeze(), terminal), ready.run().fence());

        assertEquals(RunState.COMPLETED, terminal.get().state());
        ToolResultMessage toolMessage = findToolResultMessages(store, sessionKey).getFirst();
        String wireText = ((TextContent) toolMessage.content().getFirst()).text();
        assertFalse(wireText.contains("JsonObject["), "Unexpected record AST leakage: " + wireText);
        JsonObject parsed = Phase9TestFixtures.jsonCodec().parseObject(wireText);
        JsonArray outcomes = (JsonArray) parsed.get("outcomes");
        JsonObject firstOutcome = (JsonObject) outcomes.get(0);
        assertEquals(summaryText, ((JsonString) firstOutcome.get("summary")).value());
        assertNotNull(firstOutcome.get("childSessionId"));
        assertEquals(errorText, ((JsonString) firstOutcome.get("errorMessage")).value());
        assertEquals(childStructured, firstOutcome.get("structuredValue"));
    }

    /**
     * P1-01: verifies token estimation measures canonical JSON bytes instead of verbose Java
     * {@code JsonObject[fields=...]} AST representations.
     */
    @Test
    void tokenEstimatorUsesCanonicalWireJsonForToolArgumentsAndSchemas() {
        DefaultTokenEstimator estimator = new DefaultTokenEstimator();
        JsonObject args = JsonObject.builder().put("k", "v").build();
        ToolCall call = ToolCall.of("c1", "echo", args);
        AssistantMessage message = Phase9TestFixtures.assistantMessage(
                List.of(call), StopReason.TOOL_USE, Usage.ZERO, ModelRef.mock("test-model"));

        long expectedCallTokens = 4L + 2L + 6L
                + estimator.estimateText("c1")
                + estimator.estimateText("echo")
                + estimator.estimateText(StructuredOutputJson.canonical(args));
        assertEquals(expectedCallTokens, estimator.estimate(message));

        ToolDefinition definition = new ToolDefinition("echo", "desc", args);
        long expectedToolTokens = estimator.estimateText(
                "echo" + "desc" + StructuredOutputJson.canonical(args)) + 4L;
        assertEquals(expectedToolTokens, estimator.estimateTool(definition));
        assertTrue(estimator.estimateText(args.toString())
                > estimator.estimateText(StructuredOutputJson.canonical(args)));
    }

    /**
     * P1-09: verifies recovery from {@code FINALIZE_RUN} respects persisted
     * {@code CANCEL_REQUESTED} and finishes as {@code CANCELLED} rather than {@code COMPLETED}.
     */
    @Test
    void finalizeRunRecoveryRespectsCancelRequestedState() {
        Phase9TestFixtures.MutableClock clock = new Phase9TestFixtures.MutableClock(BASE_TIME);
        InMemoryAgentStore store = new InMemoryAgentStore(clock);
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider();
        ModelRef model = ModelRef.mock("test-model");
        SessionKey sessionKey = new SessionKey("t", "u", "s-rec-cancel");
        RunProfileSnapshot snapshot = defaultSnapshot(model, sessionKey, RunBudget.unlimited());

        CommitResult started = seedRunWithToolCalls(
                store,
                sessionKey,
                "run-rec-cancel",
                snapshot,
                List.of(),
                RunState.CANCEL_REQUESTED,
                ExecutionPhase.FINALIZE_RUN,
                null,
                null,
                clock);

        RunEngine engine = newEngine(store, provider, clock);
        AtomicReference<AgentResult<?>> terminal = new AtomicReference<>();
        engine.advance(minimalHandle(started.run().key(), new ToolCatalog().freeze(), terminal), started.run().fence());

        assertNotNull(terminal.get());
        assertEquals(RunState.CANCELLED, terminal.get().state());
        assertEquals(RunState.CANCELLED, store.findRun(started.run().key()).orElseThrow().state());
    }

    /**
     * P1-09: verifies recovery from {@code FINALIZE_RUN} respects a non-null persisted
     * {@code errorCode} and finishes as {@code FAILED} preserving error metadata.
     */
    @Test
    void finalizeRunRecoveryRespectsPersistedErrorCode() {
        Phase9TestFixtures.MutableClock clock = new Phase9TestFixtures.MutableClock(BASE_TIME);
        InMemoryAgentStore store = new InMemoryAgentStore(clock);
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider();
        ModelRef model = ModelRef.mock("test-model");
        SessionKey sessionKey = new SessionKey("t", "u", "s-rec-fail");
        RunProfileSnapshot snapshot = defaultSnapshot(model, sessionKey, RunBudget.unlimited());

        CommitResult started = seedRunWithToolCalls(
                store,
                sessionKey,
                "run-rec-fail",
                snapshot,
                List.of(),
                RunState.RUNNING,
                ExecutionPhase.FINALIZE_RUN,
                "PROVIDER_ERROR",
                "upstream boom",
                clock);

        RunEngine engine = newEngine(store, provider, clock);
        AtomicReference<AgentResult<?>> terminal = new AtomicReference<>();
        engine.advance(minimalHandle(started.run().key(), new ToolCatalog().freeze(), terminal), started.run().fence());

        assertNotNull(terminal.get());
        assertEquals(RunState.FAILED, terminal.get().state());
        StoredRun persisted = store.findRun(started.run().key()).orElseThrow();
        assertEquals(RunState.FAILED, persisted.state());
        assertEquals("PROVIDER_ERROR", persisted.errorCode());
        assertEquals("upstream boom", persisted.errorMessage());
    }

    /**
     * P1-11(b): verifies pre-execution tool budget reservation rejects the whole batch before
     * invoking any side-effecting tool when remaining budget is smaller than executable count,
     * leaving zero dangling {@code PREPARED} intents.
     */
    @Test
    void preExecutionToolBudgetReservationBlocksBatchWithoutSideEffects() {
        AtomicInteger sideEffects = new AtomicInteger();
        AgentTool sideEffectTool = Phase9TestFixtures.tool(
                "mutate_state",
                ToolFlags.builder().readOnly(false).replayPolicy(ReplayPolicy.NEVER).build(),
                (ctx, args) -> {
                    sideEffects.incrementAndGet();
                    return CompletableFuture.completedFuture(ToolResult.text("mutated"));
                });
        ToolCatalog catalog = new ToolCatalog().register(sideEffectTool).freeze();
        Phase9TestFixtures.MutableClock clock = new Phase9TestFixtures.MutableClock(BASE_TIME);
        InMemoryAgentStore store = new InMemoryAgentStore(clock);
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider();
        ModelRef model = ModelRef.mock("test-model");
        SessionKey sessionKey = new SessionKey("t", "u", "s-tool-budget");
        RunBudget budget = new RunBudget(null, 1, null, null, null, null, null, null);
        RunProfileSnapshot snapshot = defaultSnapshot(model, sessionKey, budget);

        CommitResult started = seedRunWithToolCalls(
                store,
                sessionKey,
                "run-tool-budget",
                snapshot,
                List.of(
                        ToolCall.of("c0", "mutate_state", JsonObject.empty()),
                        ToolCall.of("c1", "mutate_state", JsonObject.empty())),
                RunState.RUNNING,
                ExecutionPhase.PREPARE_TOOLS,
                null,
                null,
                clock);
        String fingerprint = ToolBatchPreflight.computeToolFingerprint(sideEffectTool, ApprovalPolicy.defaults());
        ToolIntent i0 = preparedIntent(
                started.run().key(), "batch-b", 0, "c0", "mutate_state", fingerprint,
                ReplayPolicy.NEVER, started.run().fence().generation(), clock.instant());
        ToolIntent i1 = preparedIntent(
                started.run().key(), "batch-b", 1, "c1", "mutate_state", fingerprint,
                ReplayPolicy.NEVER, started.run().fence().generation(), clock.instant());
        commitExecuteToolsBatch(store, started, "batch-b", List.of(i0, i1), null, RunAccounting.ZERO, clock);

        RunEngine engine = newEngine(store, provider, clock);
        AtomicReference<AgentResult<?>> terminal = new AtomicReference<>();
        engine.advance(minimalHandle(started.run().key(), catalog, terminal), started.run().fence());

        assertEquals(0, sideEffects.get(), "No side-effecting tool may run when budget is insufficient");
        assertNotNull(terminal.get());
        assertEquals(RunState.FAILED, terminal.get().state());
        assertNotNull(terminal.get().failure());
        assertEquals(JaErrorCode.BUDGET_EXCEEDED, terminal.get().failure().errorCode());
        List<ToolIntent> persistedIntents = store.findIntents(started.run().key(), "batch-b");
        assertEquals(2, persistedIntents.size());
        for (ToolIntent intent : persistedIntents) {
            assertEquals(ToolIntentState.REJECTED, intent.state());
        }
        assertEquals(2, findToolResultMessages(store, sessionKey).size());
    }

    private static RunProfileSnapshot defaultSnapshot(
            ModelRef model, SessionKey sessionKey, RunBudget budget) {
        RunProfile profile = new RunProfile(
                "default",
                "Default",
                "",
                model,
                List.of(model),
                "",
                List.of(),
                Set.of(),
                Set.of(),
                budget,
                ToolExecutionPolicy.defaults(),
                LoopGuardPolicy.defaults(),
                PromptCachePolicy.off(),
                ThinkingLevel.OFF,
                SubRunPolicy.defaults(),
                null);
        return RunProfileSnapshot.fromProfile(
                profile, "1.0", AgentRuntime.profileFingerprint(profile), sessionKey);
    }

    private static ToolIntent preparedIntent(
            RunKey runKey,
            String batchId,
            int callIndex,
            String callId,
            String toolName,
            String fingerprint,
            ReplayPolicy replayPolicy,
            long generation,
            Instant now) {
        return new ToolIntent(
                runKey,
                batchId,
                callIndex,
                callId,
                toolName,
                JsonObject.empty(),
                fingerprint,
                replayPolicy,
                "ek-" + batchId + "-" + callIndex,
                ToolIntentState.PREPARED,
                0,
                generation,
                null,
                null,
                null,
                now);
    }

    private static CommitResult seedRunWithToolCalls(
            InMemoryAgentStore store,
            SessionKey sessionKey,
            String runId,
            RunProfileSnapshot snapshot,
            List<ToolCall> toolCalls,
            RunState initialState,
            ExecutionPhase initialPhase,
            String errorCode,
            String errorMessage,
            Phase9TestFixtures.MutableClock clock) {
        if (store.find(sessionKey).isEmpty()) {
            store.create(sessionKey, "Seed", Map.of());
        }
        SessionSnapshot header = store.find(sessionKey).orElseThrow();
        Instant now = clock.instant();
        String userEntryId = "user-" + runId;
        String assistantEntryId = "asst-" + runId;
        SessionEntry userEntry = SessionEntry.message(
                userEntryId, sessionKey.sessionId(), header.tipEntryId(), header.version() + 1L,
                UserMessage.text("go"), now);
        AssistantMessage assistant = Phase9TestFixtures.assistantMessage(
                toolCalls.isEmpty() ? List.of(TextContent.of("ok")) : List.copyOf(toolCalls),
                toolCalls.isEmpty() ? StopReason.STOP : StopReason.TOOL_USE,
                Usage.ZERO,
                snapshot.defaultModel());
        SessionEntry asstEntry = SessionEntry.message(
                assistantEntryId, sessionKey.sessionId(), userEntryId, header.version() + 2L,
                assistant, now);
        RunKey runKey = RunKey.of(sessionKey, runId);
        ExecutionFence fence = new ExecutionFence("owner-1", 1L, now.plus(Duration.ofMinutes(5L)));
        StoredRun run = new StoredRun(
                runKey,
                initialState,
                initialPhase,
                0L,
                fence,
                userEntryId,
                assistantEntryId,
                snapshot,
                RunAccounting.ZERO,
                null,
                null,
                null,
                null,
                0,
                errorCode,
                errorMessage,
                null,
                now,
                now,
                null);
        RunCheckpoint cp = new RunCheckpoint(
                runKey,
                0L,
                initialPhase,
                0,
                assistantEntryId,
                assistantEntryId,
                null,
                snapshot,
                TurnSnapshot.initial(0),
                RunAccounting.ZERO,
                OutputProgress.none(),
                PendingQueues.empty());
        return store.start(new StartRunCommand(
                sessionKey,
                header.version(),
                header.tipEntryId(),
                EntryBatch.of(List.of(userEntry, asstEntry)),
                run,
                cp,
                "seed-" + runId,
                "fp-" + runId,
                fence,
                List.of()));
    }

    private static CommitResult commitExecuteToolsBatch(
            InMemoryAgentStore store,
            CommitResult started,
            String batchId,
            List<ToolIntent> intents,
            SuspensionBatch suspension,
            RunAccounting accounting,
            Phase9TestFixtures.MutableClock clock) {
        RunCheckpoint cp = new RunCheckpoint(
                started.run().key(),
                started.run().revision() + 1L,
                ExecutionPhase.EXECUTE_TOOLS,
                0,
                started.session().tipEntryId(),
                started.checkpoint().assistantEntryId(),
                batchId,
                started.checkpoint().profile(),
                TurnSnapshot.initial(0),
                accounting,
                OutputProgress.none(),
                PendingQueues.empty());
        CommitResult prepared = store.commit(new RunCommit.PrepareToolBatch(
                started.run().key(),
                started.run().revision(),
                started.session().tipEntryId(),
                started.run().fence(),
                EntryBatch.of(List.of()),
                intents,
                suspension,
                suspension == null ? RunState.RUNNING : RunState.SUSPENDED,
                ExecutionPhase.EXECUTE_TOOLS,
                cp,
                List.of()));
        if (suspension == null) {
            return prepared;
        }
        ExecutionFence resumedFence = store.claim(
                started.run().key(),
                "owner-1",
                clock.instant(),
                clock.instant().plus(Duration.ofMinutes(5L))).orElseThrow();
        RunCheckpoint resumedCp = new RunCheckpoint(
                started.run().key(),
                prepared.run().revision() + 1L,
                ExecutionPhase.EXECUTE_TOOLS,
                0,
                prepared.session().tipEntryId(),
                prepared.checkpoint().assistantEntryId(),
                batchId,
                prepared.checkpoint().profile(),
                TurnSnapshot.initial(0),
                accounting,
                OutputProgress.none(),
                PendingQueues.empty());
        return store.commit(new RunCommit.AdvancePhase(
                started.run().key(),
                prepared.run().revision(),
                prepared.session().tipEntryId(),
                resumedFence,
                ExecutionPhase.EXECUTE_TOOLS,
                RunState.RUNNING,
                resumedCp,
                List.of()));
    }

    private static List<ToolResultMessage> findToolResultMessages(
            InMemoryAgentStore store, SessionKey sessionKey) {
        return store.readActive(sessionKey).activeEntries().stream()
                .filter(entry -> entry.type() == EntryType.MESSAGE)
                .map(SessionEntry::payload)
                .map(MessageCodec::fromJson)
                .filter(ToolResultMessage.class::isInstance)
                .map(ToolResultMessage.class::cast)
                .toList();
    }

    private static RunEngine newEngine(
            InMemoryAgentStore store,
            Phase9TestFixtures.ScriptedProvider provider,
            Clock clock) {
        DefaultTokenEstimator estimator = new DefaultTokenEstimator();
        ContextManager fallbackManager = new ContextManager(estimator);
        ProviderRegistry registry = new ProviderRegistry(List.of(provider));
        RequestPlanner planner = new RequestPlanner(
                registry,
                AttachmentPolicy.withDefaults(),
                estimator,
                fallbackManager,
                ContextPolicy.defaults(),
                null,
                null,
                List.of(),
                List.of(),
                FallbackModelRouter.defaults(),
                null,
                null);
        return new RunEngine(new RunEngine.Dependencies(
                store,
                store,
                store,
                registry,
                FallbackModelRouter.defaults(),
                planner,
                fallbackManager,
                (tree, policy, req, fixed, current, src, cancel) ->
                        CompactionOutcome.skipped("not needed", Usage.ZERO, Duration.ZERO),
                ContextPolicy.defaults(),
                new ToolBatchPreflight(new NetworkntJsonSchemaValidator(), List.of(), List.of()),
                new ToolBatchExecutor(),
                new StructuredOutputCoordinator(),
                List.of(),
                ApprovalPolicy.defaults(),
                CostEstimator.none(),
                new ExecutionAdmissionController(ExecutionAdmissionPolicy.defaults()),
                ExecutionTraceBridge.noop(),
                clock,
                Duration.ofMinutes(5L),
                8,
                QueueDrainMode.ONE_AT_A_TIME,
                QueueDrainMode.ONE_AT_A_TIME));
    }

    private static RunEngine.RunHandle minimalHandle(
            RunKey runKey, ToolCatalog catalog, AtomicReference<AgentResult<?>> terminal) {
        return new RunEngine.RunHandle() {
            @Override
            public RunKey runKey() {
                return runKey;
            }

            @Override
            public CancellationToken cancellation() {
                return CancellationToken.none();
            }

            @Override
            public void transitionState(RunState target) {
                // Observed by store.
            }

            @Override
            public void emit(AgentEvent event) {
                // Ignored in focused unit test.
            }

            @Override
            public void complete(AgentResult<?> result) {
                terminal.set(result);
            }

            @Override
            public List<UserMessage> drainSteering(QueueDrainMode mode) {
                return List.of();
            }

            @Override
            public List<UserMessage> drainFollowUp(QueueDrainMode mode) {
                return List.of();
            }

            @Override
            public OutputContract<?> outputContract() {
                return null;
            }

            @Override
            public ToolCatalog currentToolCatalog() {
                return catalog;
            }
        };
    }
}
