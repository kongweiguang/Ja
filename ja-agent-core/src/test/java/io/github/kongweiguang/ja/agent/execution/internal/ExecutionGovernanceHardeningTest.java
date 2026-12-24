/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.execution.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.context.CompactionOutcome;
import io.github.kongweiguang.ja.agent.context.CompactionStrategy;
import io.github.kongweiguang.ja.agent.context.ContextBudget;
import io.github.kongweiguang.ja.agent.context.ContextManager;
import io.github.kongweiguang.ja.agent.context.ContextPolicy;
import io.github.kongweiguang.ja.agent.context.DefaultTokenEstimator;
import io.github.kongweiguang.ja.agent.context.ModelSummaryGenerator;
import io.github.kongweiguang.ja.agent.context.SummaryInput;
import io.github.kongweiguang.ja.agent.context.SummaryOutput;
import io.github.kongweiguang.ja.agent.delivery.DeliveryCursor;
import io.github.kongweiguang.ja.agent.delivery.DeliverySubscription;
import io.github.kongweiguang.ja.agent.delivery.EventDelivery;
import io.github.kongweiguang.ja.agent.delivery.EventDeliveryOptions;
import io.github.kongweiguang.ja.agent.delivery.EventSink;
import io.github.kongweiguang.ja.agent.delivery.InMemoryLiveEventChannel;
import io.github.kongweiguang.ja.agent.delivery.LiveRunEvent;
import io.github.kongweiguang.ja.agent.delivery.WireFrame;
import io.github.kongweiguang.ja.agent.delivery.wire.AgentEventWireCodec;
import io.github.kongweiguang.ja.agent.event.AgentEvent;
import io.github.kongweiguang.ja.agent.execution.ExecutionPhase;
import io.github.kongweiguang.ja.agent.execution.OutputProgress;
import io.github.kongweiguang.ja.agent.execution.PendingQueues;
import io.github.kongweiguang.ja.agent.execution.RunCheckpoint;
import io.github.kongweiguang.ja.agent.execution.TurnSnapshot;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntent;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntentState;
import io.github.kongweiguang.ja.agent.governance.BudgetReservation;
import io.github.kongweiguang.ja.agent.governance.BudgetTracker;
import io.github.kongweiguang.ja.agent.governance.CostEstimator;
import io.github.kongweiguang.ja.agent.governance.CostPolicy;
import io.github.kongweiguang.ja.agent.governance.ExecutionAdmissionController;
import io.github.kongweiguang.ja.agent.governance.ExecutionAdmissionPolicy;
import io.github.kongweiguang.ja.agent.governance.MoneyAmount;
import io.github.kongweiguang.ja.agent.governance.RunAccounting;
import io.github.kongweiguang.ja.agent.governance.RunBudget;
import io.github.kongweiguang.ja.agent.run.QueueDrainMode;
import io.github.kongweiguang.ja.agent.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.output.OutputContract;
import io.github.kongweiguang.ja.agent.output.StructuredOutputCoordinator;
import io.github.kongweiguang.ja.agent.profile.BudgetReserver;
import io.github.kongweiguang.ja.agent.profile.PlannedRequest;
import io.github.kongweiguang.ja.agent.profile.RequestPlanner;
import io.github.kongweiguang.ja.agent.profile.RunProfile;
import io.github.kongweiguang.ja.agent.profile.RunProfileSnapshot;
import io.github.kongweiguang.ja.agent.profile.TurnPlanningInput;
import io.github.kongweiguang.ja.agent.run.AgentResult;
import io.github.kongweiguang.ja.agent.run.ExecutionFence;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.run.TurnContext;
import io.github.kongweiguang.ja.agent.session.EntryBatch;
import io.github.kongweiguang.ja.agent.session.SessionConflictException;
import io.github.kongweiguang.ja.agent.session.SessionEntry;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.session.SessionReadView;
import io.github.kongweiguang.ja.agent.store.JournalEvent;
import io.github.kongweiguang.ja.agent.store.JournalEventDraft;
import io.github.kongweiguang.ja.agent.store.RecoveryCursor;
import io.github.kongweiguang.ja.agent.store.RenewResult;
import io.github.kongweiguang.ja.agent.store.RunExecutionStore;
import io.github.kongweiguang.ja.agent.store.RunStatus;
import io.github.kongweiguang.ja.agent.store.StoredRun;
import io.github.kongweiguang.ja.agent.store.command.ChildRunAdmission;
import io.github.kongweiguang.ja.agent.store.command.CommitResult;
import io.github.kongweiguang.ja.agent.store.command.RunCommit;
import io.github.kongweiguang.ja.agent.store.command.StartRunCommand;
import io.github.kongweiguang.ja.agent.store.local.InMemoryAgentStore;
import io.github.kongweiguang.ja.agent.store.transition.RunTransitionRules;
import io.github.kongweiguang.ja.agent.suspension.ApprovalPolicy;
import io.github.kongweiguang.ja.agent.tool.AgentTool;
import io.github.kongweiguang.ja.agent.tool.DefaultToolOutputProjector;
import io.github.kongweiguang.ja.agent.tool.ReplayPolicy;
import io.github.kongweiguang.ja.agent.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.tool.ToolCatalog;
import io.github.kongweiguang.ja.agent.tool.ToolExecutionMode;
import io.github.kongweiguang.ja.agent.tool.ToolExecutionPolicy;
import io.github.kongweiguang.ja.agent.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.tool.ToolOrigin;
import io.github.kongweiguang.ja.agent.tool.ToolOutcomeUnknownException;
import io.github.kongweiguang.ja.agent.tool.ToolOutputProjector;
import io.github.kongweiguang.ja.agent.tool.ToolResult;
import io.github.kongweiguang.ja.agent.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.agent.tool.internal.NetworkntJsonSchemaValidator;
import io.github.kongweiguang.ja.agent.trace.ExecutionTraceBridge;
import io.github.kongweiguang.ja.agent.trace.OperationalMetrics;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JacksonJsonCodec;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.media.AttachmentPolicy;
import io.github.kongweiguang.ja.ai.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.model.AttachmentLimits;
import io.github.kongweiguang.ja.ai.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.model.ModelApi;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.StopReason;
import io.github.kongweiguang.ja.ai.model.TextContent;
import io.github.kongweiguang.ja.ai.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.model.ToolCall;
import io.github.kongweiguang.ja.ai.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.model.Usage;
import io.github.kongweiguang.ja.ai.model.UserMessage;
import io.github.kongweiguang.ja.ai.spi.FallbackModelRouter;
import io.github.kongweiguang.ja.ai.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.spi.ProviderRegistry;
import io.github.kongweiguang.ja.ai.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.stream.CancellationTokenSource;
import io.github.kongweiguang.ja.ai.stream.DefaultEventStream;
import io.github.kongweiguang.ja.ai.stream.EventStream;
import io.github.kongweiguang.ja.ai.stream.ModelEventSink;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;

/**
 * Focused Wave 2B unit tests covering {@link BudgetTracker} cost-policy reservation enforcement,
 * {@link ToolOrigin} authorization and drift rejection across {@link RequestPlanner},
 * {@link ToolBatchPreflight}, and {@link ToolBatchExecutor}, pre-start cancellation blocking, and
 * {@link ModelSummaryGenerator} {@link ModelEventSink} + immediate cancellation behavior.
 *
 * @author kongweiguang
 */
class ExecutionGovernanceHardeningTest {
    private static final Instant BASE_TIME = Instant.parse("2026-12-22T12:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(BASE_TIME, ZoneOffset.UTC);

    /** AI-06: REQUIRE_PRICING (and any maxCost budget) fails fast when model pricing is absent. */
    @Test
    void budgetTrackerFailsFastWhenPricingMissingUnderRequirePricing() {
        ModelRef model = ModelRef.mock("unpriced-model");
        RunBudget maxCostBudget = RunBudget.builder()
                .maxCost(new MoneyAmount(new BigDecimal("1.00"), "USD"))
                .build();
        BudgetTracker maxCostTracker = new BudgetTracker(
                maxCostBudget, RunAccounting.ZERO, CostEstimator.none(), FIXED_CLOCK, BASE_TIME);
        JaException missingMaxCost = assertThrows(
                JaException.class, () -> maxCostTracker.reserveModel(model, 100L, 50L));
        assertEquals(JaErrorCode.BUDGET_EXCEEDED, missingMaxCost.errorCode());
        assertTrue(missingMaxCost.getMessage().contains("unpriced-model"));

        RunBudget explicitPolicyBudget = RunBudget.builder()
                .costPolicy(CostPolicy.REQUIRE_PRICING)
                .build();
        BudgetTracker explicitTracker = new BudgetTracker(
                explicitPolicyBudget, RunAccounting.ZERO, CostEstimator.none(), FIXED_CLOCK, BASE_TIME);
        JaException missingPolicy = assertThrows(
                JaException.class, () -> explicitTracker.reserveModel(model, 100L, 50L));
        assertEquals(JaErrorCode.BUDGET_EXCEEDED, missingPolicy.errorCode());
    }

    /** AI-06: concurrent active reservations sum reservedCost and release idempotently. */
    @Test
    void budgetTrackerTracksConcurrentReservedCostAndReleasesIdempotently() {
        ModelRef model = ModelRef.mock("priced-model");
        RunBudget budget = RunBudget.builder()
                .maxCost(new MoneyAmount(new BigDecimal("1.00"), "USD"))
                .build();
        CostEstimator estimator = (ref, usage) ->
                Optional.of(new MoneyAmount(new BigDecimal("0.60"), "USD"));
        BudgetTracker tracker = new BudgetTracker(
                budget, RunAccounting.ZERO, estimator, FIXED_CLOCK, BASE_TIME);

        BudgetReservation r1 = tracker.reserveModel(model, 100L, 50L);
        assertEquals(0, new BigDecimal("0.60").compareTo(tracker.reservedCost().amount()));

        JaException exceeded = assertThrows(
                JaException.class, () -> tracker.reserveModel(model, 100L, 50L));
        assertEquals(JaErrorCode.BUDGET_EXCEEDED, exceeded.errorCode());

        tracker.release(r1);
        tracker.release(r1);
        assertNull(tracker.reservedCost());

        BudgetReservation r2 = tracker.reserveModel(model, 100L, 50L);
        assertEquals(0, new BigDecimal("0.60").compareTo(tracker.reservedCost().amount()));
        tracker.settle(r2, model, new Usage(50L, 25L, 0L, 0L, 0L, 75L), 1, 0);
        assertNull(tracker.reservedCost());
        assertThrows(JaException.class, () -> tracker.reserveModel(model, 100L, 50L));
    }

    /** EXT-01: custom-named MCP tool cannot bypass mcpServerIds in RequestPlanner or ToolBatchPreflight. */
    @Test
    void customNamedMcpToolIsBlockedByAuthoritativeOrigin() {
        ModelRef model = ModelRef.mock("planner-model");
        SessionKey sessionKey = new SessionKey("t", "u", "s-origin");
        RunKey runKey = RunKey.of(sessionKey, "r-origin");
        InMemoryAgentStore store = new InMemoryAgentStore(FIXED_CLOCK);
        store.create(sessionKey, "Origin Test", Map.of());
        SessionReadView readView = store.readActive(sessionKey);

        AgentTool allowedMcp = toolWithOrigin(
                "custom_allowed_name", ToolOrigin.mcp("srv-allowed", "remote_ok"));
        AgentTool deniedMcp = toolWithOrigin(
                "custom_disguised_name", ToolOrigin.mcp("srv-denied", "remote_bad"));
        ToolCatalog catalog = new ToolCatalog().register(allowedMcp).register(deniedMcp).freeze();

        RunProfile profile = RunProfile.builder("p", model)
                .mcpServerIds(Set.of("srv-allowed"))
                .build();
        RunProfileSnapshot snapshot = RunProfileSnapshot.fromProfile(
                profile, "1.0", "fp-p", sessionKey);

        ModelProvider stubProvider = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                throw new AssertionError("Should not call stream");
            }
        };
        RequestPlanner planner = new RequestPlanner(
                new ProviderRegistry(List.of(stubProvider)),
                new AttachmentPolicy(AttachmentLimits.defaults()),
                new DefaultTokenEstimator(),
                new ContextManager(new DefaultTokenEstimator()),
                ContextPolicy.defaults(),
                null,
                null,
                List.of(),
                List.of(),
                null,
                null,
                null);
        TurnContext turnContext = new TurnContext(
                sessionKey, runKey, 0, model, ThinkingLevel.OFF, Usage.ZERO, Usage.ZERO, "p", null, List.of());

        PlannedRequest planned = planner.prepare(new TurnPlanningInput(
                turnContext,
                snapshot,
                readView,
                catalog,
                "sys",
                List.of(),
                List.of(),
                null,
                null,
                null,
                null,
                0L,
                CancellationToken.none()));
        assertEquals(Set.of("custom_allowed_name"), planned.executableTools());

        ToolBatchPreflight preflight = new ToolBatchPreflight(
                new NetworkntJsonSchemaValidator(),
                ApprovalPolicy.defaults(),
                List.of(),
                List.of(),
                java.time.Clock.fixed(BASE_TIME, java.time.ZoneOffset.UTC),
                (ToolCall ignored) -> java.util.Optional.empty());
        AssistantMessage assistant = new AssistantMessage(
                List.of(
                        ToolCall.of("c1", "custom_allowed_name", JsonObject.empty()),
                        ToolCall.of("c2", "custom_disguised_name", JsonObject.empty())),
                ModelApi.MOCK,
                "mock",
                "planner-model",
                null,
                Usage.ZERO,
                StopReason.TOOL_USE,
                null,
                BASE_TIME,
                Duration.ZERO);
        PreparedToolBatch prepared = preflight.prepare(
                runKey, snapshot, catalog, assistant, "batch-1", CancellationToken.none());
        assertEquals(ToolIntentState.PREPARED, prepared.intents().get(0).state());
        assertEquals(ToolOrigin.mcp("srv-allowed", "remote_ok"), prepared.intents().get(0).origin());
        assertEquals(ToolIntentState.REJECTED, prepared.intents().get(1).state());
        assertEquals(ToolOrigin.mcp("srv-denied", "remote_bad"), prepared.intents().get(1).origin());
    }

    /** EXT-01: changing ToolOrigin invalidates the tool fingerprint and blocks execution. */
    @Test
    void toolOriginDriftRejectsPreparedIntent() {
        AgentTool original = toolWithOrigin("fetch", ToolOrigin.mcp("srv-a", "fetch"));
        AgentTool drifted = toolWithOrigin("fetch", ToolOrigin.mcp("srv-b", "fetch"));
        assertNotEquals(
                ToolBatchPreflight.computeToolFingerprint(original, ApprovalPolicy.defaults()),
                ToolBatchPreflight.computeToolFingerprint(drifted, ApprovalPolicy.defaults()));

        SessionKey sessionKey = new SessionKey("t", "u", "s-drift");
        RunKey runKey = RunKey.of(sessionKey, "r-drift");
        ToolBatchPreflight preflight = new ToolBatchPreflight(
                new NetworkntJsonSchemaValidator(),
                ApprovalPolicy.defaults(),
                List.of(),
                List.of(),
                java.time.Clock.fixed(BASE_TIME, java.time.ZoneOffset.UTC),
                (ToolCall ignored) -> java.util.Optional.empty());
        RunProfileSnapshot snapshot = RunProfileSnapshot.fromProfile(
                RunProfile.builder("p", ModelRef.mock("m")).build(), "1.0", "fp", sessionKey);
        AssistantMessage assistant = new AssistantMessage(
                List.of(ToolCall.of("c1", "fetch", JsonObject.empty())),
                ModelApi.MOCK,
                "mock",
                "m",
                null,
                Usage.ZERO,
                StopReason.TOOL_USE,
                null,
                BASE_TIME,
                Duration.ZERO);
        ToolIntent prepared = preflight.prepare(
                        runKey,
                        snapshot,
                        new ToolCatalog().register(original).freeze(),
                        assistant,
                        "batch-drift",
                        CancellationToken.none())
                .intents()
                .getFirst();

        ToolBatchExecutor executor = new ToolBatchExecutor();
        ToolBatchExecutor.BatchOutcome outcome = executor.execute(
                runKey,
                List.of(prepared),
                new ToolCatalog().register(drifted).freeze(),
                ToolExecutionPolicy.defaults(),
                CancellationToken.none(),
                true,
                event -> {},
                ToolBatchExecutor.IntentLifecycleListener.noop());
        assertEquals(ToolIntentState.REJECTED, outcome.intents().getFirst().state());
        assertEquals(ToolOrigin.mcp("srv-a", "fetch"), outcome.intents().getFirst().origin());
    }

    /** RT-03: CANCELLED thrown by onRunning closes PREPARED intent as CANCELLED without invoking tool. */
    @Test
    void cancelledOnRunningClosesPreparedIntentWithoutSideEffects() {
        AtomicInteger invoked = new AtomicInteger();
        AgentTool tool = new AgentTool() {
            @Override
            public ToolDefinition definition() {
                return new ToolDefinition("side_effect", "desc", JsonObject.builder().put("type", "object").build());
            }

            @Override
            public ToolFlags flags() {
                return ToolFlags.builder().readOnly(false).replayPolicy(ReplayPolicy.NEVER).build();
            }

            @Override
            public CompletionStage<ToolResult> execute(
                    ToolCallContext context,
                    JsonObject arguments,
                    CancellationToken cancellation,
                    ToolUpdateSink updates) {
                invoked.incrementAndGet();
                return CompletableFuture.completedFuture(ToolResult.text("ran"));
            }
        };
        RunKey runKey = RunKey.of(new SessionKey("t", "u", "s-cancel"), "r-cancel");
        ToolIntent intent = new ToolIntent(
                runKey,
                "b1",
                0,
                "c1",
                "side_effect",
                JsonObject.empty(),
                ToolBatchPreflight.computeToolFingerprint(tool, ApprovalPolicy.defaults()),
                ReplayPolicy.NEVER,
                "exec-1",
                ToolIntentState.PREPARED,
                0,
                0L,
                null,
                null,
                null,
                BASE_TIME,
                ToolOrigin.local());

        ToolBatchExecutor.IntentLifecycleListener cancellingListener =
                new ToolBatchExecutor.IntentLifecycleListener() {
                    @Override
                    public void onRunning(ToolIntent runningIntent, int attempt) {
                        throw JaException.cancelled("Cancellation intent recorded");
                    }

                    @Override
                    public void onOutcome(ToolIntent updatedIntent) {
                        // Recorded.
                    }
                };
        ToolBatchExecutor.BatchOutcome outcome = new ToolBatchExecutor().execute(
                runKey,
                List.of(intent),
                new ToolCatalog().register(tool).freeze(),
                ToolExecutionPolicy.defaults(),
                CancellationToken.none(),
                true,
                event -> {},
                cancellingListener);
        assertEquals(0, invoked.get());
        assertEquals(ToolIntentState.CANCELLED, outcome.intents().getFirst().state());
    }

    /** AI-05: ModelSummaryGenerator consumes ModelEventSink Done message and aborts promptly on cancel. */
    @Test
    void modelSummaryGeneratorUsesSinkAndHonorsCancellationWithoutHanging() {
        ModelProvider sinkProvider = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                AssistantMessage done = new AssistantMessage(
                        List.of(TextContent.of("## Goal\nsink-summary")),
                        ModelApi.MOCK,
                        "mock",
                        "m",
                        null,
                        new Usage(10, 5, 0, 0, 0, 15),
                        StopReason.STOP,
                        null,
                        BASE_TIME,
                        Duration.ZERO);
                sink.accept(new AssistantMessageEvent.Done(StopReason.STOP, done));
                DefaultEventStream<AssistantMessageEvent, AssistantMessage> stream =
                        new DefaultEventStream<>();
                stream.complete(done);
                return stream;
            }
        };
        ModelSummaryGenerator generator = new ModelSummaryGenerator(
                sinkProvider, ModelRef.mock("m"), ThinkingLevel.OFF);
        SummaryOutput output = generator.summarize(
                new SummaryInput(null, List.of(UserMessage.text("hello")), 200, 2_000),
                CancellationToken.none());
        assertEquals("model", output.strategy());
        assertEquals("## Goal\nsink-summary", output.summary());
        assertEquals(15L, output.usage().totalTokens());

        ModelProvider hangingProvider = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                return new DefaultEventStream<>();
            }
        };
        ModelSummaryGenerator hangingGenerator = new ModelSummaryGenerator(
                hangingProvider, ModelRef.mock("m"), ThinkingLevel.OFF);
        try (CancellationTokenSource cts = new CancellationTokenSource()) {
            Thread.ofVirtual().start(() -> {
                try {
                    Thread.sleep(50L);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                cts.cancel("deadline exceeded");
            });
            JaException cancelled = assertThrows(
                    JaException.class,
                    () -> hangingGenerator.summarize(
                            new SummaryInput(null, List.of(UserMessage.text("hang")), 200, 2_000),
                            cts));
            assertEquals(JaErrorCode.CANCELLED, cancelled.errorCode());
            assertFalse(cancelled.getMessage().isBlank());
        }
    }

    /** P0-03: throwing outputProjector must never overwrite a succeeded business tool intent as FAILED. */
    @Test
    void throwingOutputProjectorPreservesSucceededToolIntentAndReceipt() {
        AtomicInteger ledger = new AtomicInteger();
        AgentTool refundTool = sideEffectTool("refund_order", ledger, "receipt-123");
        ToolIntent intent = preparedIntent(
                RunKey.of(new SessionKey("t", "u", "s-proj"), "r-proj"),
                "b-proj",
                refundTool,
                "exec-proj-1");
        ToolOutputProjector throwingProjector = (ctx, tool, result) -> {
            throw new IllegalStateException("projector boom");
        };
        ToolBatchExecutor executor = new ToolBatchExecutor(
                throwingProjector,
                ApprovalPolicy.defaults(),
                List.of(),
                ExecutionTraceBridge.noop(),
                null,
                FIXED_CLOCK);

        List<AgentEvent> emitted = new ArrayList<>();
        AtomicReference<ToolIntent> persistedOutcome = new AtomicReference<>();
        ToolBatchExecutor.BatchOutcome outcome = executor.execute(
                intent.run(),
                List.of(intent),
                new ToolCatalog().register(refundTool).freeze(),
                ToolExecutionPolicy.defaults(),
                CancellationToken.none(),
                true,
                (AgentEvent event) -> emitted.add(event),
                recordingOutcomeListener(persistedOutcome));

        assertEquals(1, ledger.get());
        assertEquals(ToolIntentState.SUCCEEDED, outcome.intents().getFirst().state());
        assertEquals(ToolIntentState.SUCCEEDED, persistedOutcome.get().state());
        assertEquals("exec-proj-1", persistedOutcome.get().executionKey());
        assertFalse(persistedOutcome.get().result().isError());
        assertEquals("receipt-123", persistedOutcome.get().result().text());
        assertFalse(outcome.messages().getFirst().isError());
        String modelMessageText = ((TextContent) outcome.messages().getFirst().content().getFirst()).text();
        assertTrue(modelMessageText.contains("exec-proj-1"));
        assertFalse(modelMessageText.contains("receipt-123"));
        AgentEvent.ToolExecutionEnd endEvent = emitted.stream()
                .filter(AgentEvent.ToolExecutionEnd.class::isInstance)
                .map(AgentEvent.ToolExecutionEnd.class::cast)
                .findFirst()
                .orElseThrow();
        assertFalse(endEvent.result().isError());
        assertEquals("exec-proj-1", endEvent.executionKey());
    }

    /** P0-03: throwing afterToolCall middleware must never overwrite a succeeded business tool intent as FAILED. */
    @Test
    void throwingAfterToolCallMiddlewarePreservesSucceededToolIntentAndReceipt() {
        AtomicInteger ledger = new AtomicInteger();
        AgentTool refundTool = sideEffectTool("charge_card", ledger, "receipt-456");
        ToolIntent intent = preparedIntent(
                RunKey.of(new SessionKey("t", "u", "s-mw"), "r-mw"),
                "b-mw",
                refundTool,
                "exec-mw-1");
        AgentMiddleware throwingMiddleware = new AgentMiddleware() {
            @Override
            public ToolResult afterToolCall(
                    ToolCallContext context, AgentTool tool, JsonObject arguments, ToolResult result) {
                throw new IllegalStateException("afterToolCall boom");
            }
        };
        ToolBatchExecutor executor = new ToolBatchExecutor(
                new DefaultToolOutputProjector(),
                ApprovalPolicy.defaults(),
                List.of(throwingMiddleware),
                ExecutionTraceBridge.noop(),
                null,
                FIXED_CLOCK);

        AtomicReference<ToolIntent> persistedOutcome = new AtomicReference<>();
        ToolBatchExecutor.BatchOutcome outcome = executor.execute(
                intent.run(),
                List.of(intent),
                new ToolCatalog().register(refundTool).freeze(),
                ToolExecutionPolicy.defaults(),
                CancellationToken.none(),
                true,
                event -> {},
                recordingOutcomeListener(persistedOutcome));

        assertEquals(1, ledger.get());
        assertEquals(ToolIntentState.SUCCEEDED, outcome.intents().getFirst().state());
        assertEquals(ToolIntentState.SUCCEEDED, persistedOutcome.get().state());
        assertEquals("exec-mw-1", persistedOutcome.get().executionKey());
        assertFalse(persistedOutcome.get().result().isError());
        assertEquals("receipt-456", persistedOutcome.get().result().text());
        assertFalse(outcome.messages().getFirst().isError());
    }

    /** P1-05: RUNTIME_SHUTDOWN preserves recoverable state while USER_CANCEL commits CANCELLED. */
    @Test
    void runtimeShutdownDoesNotCommitCancelledWhileUserCancelDoes() {
        InMemoryAgentStore shutdownStore = new InMemoryAgentStore(FIXED_CLOCK);
        SessionKey shutdownSession = new SessionKey("t", "u", "s-shutdown");
        RunKey shutdownRunKey = RunKey.of(shutdownSession, "r-shutdown");
        ExecutionFence shutdownFence = startAcceptedRun(
                shutdownStore, shutdownSession, shutdownRunKey, ModelRef.mock("m"), RunBudget.unlimited());
        RunEngine engine = newSimpleRunEngine(
                shutdownStore,
                neverCalledProvider(),
                ContextPolicy.defaults(),
                noOpCompaction(),
                OperationalMetrics.noop());
        AtomicReference<AgentResult<?>> shutdownResult = new AtomicReference<>();
        try (CancellationTokenSource shutdownCancel = new CancellationTokenSource()) {
            shutdownCancel.cancel("Runtime shutting down");
            RunEngine.RunHandle handle = testHandle(
                    shutdownRunKey,
                    new ToolCatalog().freeze(),
                    shutdownResult,
                    shutdownCancel,
                    RunEngine.StopCause.RUNTIME_SHUTDOWN);
            engine.advance(new ExecutionSegment(handle, shutdownFence, null, null, null));
        }
        assertNull(shutdownResult.get());
        assertEquals(RunState.ACCEPTED, shutdownStore.findRun(shutdownRunKey).orElseThrow().state());

        InMemoryAgentStore runningStore = new InMemoryAgentStore(FIXED_CLOCK);
        SessionKey runningSession = new SessionKey("t", "u", "s-shutdown-running");
        RunKey runningRunKey = RunKey.of(runningSession, "r-shutdown-running");
        ExecutionFence runningFence = startAcceptedRun(
                runningStore, runningSession, runningRunKey, ModelRef.mock("m"), RunBudget.unlimited());
        RunEngine runningEngine = newSimpleRunEngine(
                runningStore,
                neverCalledProvider(),
                ContextPolicy.defaults(),
                noOpCompaction(),
                OperationalMetrics.noop());
        AtomicReference<AgentResult<?>> runningResult = new AtomicReference<>();
        AtomicReference<RunEngine.StopCause> stopCause =
                new AtomicReference<>(RunEngine.StopCause.NONE);
        try (CancellationTokenSource shutdownCancel = new CancellationTokenSource()) {
            RunEngine.RunHandle handle = new RunEngine.RunHandle() {
                @Override
                public RunKey runKey() {
                    return runningRunKey;
                }

                @Override
                public CancellationToken cancellation() {
                    return shutdownCancel;
                }

                @Override
                public RunEngine.StopCause stopCause() {
                    return stopCause.get();
                }

                @Override
                public void transitionState(RunState target) {
                    if (target == RunState.RUNNING) {
                        stopCause.set(RunEngine.StopCause.RUNTIME_SHUTDOWN);
                        shutdownCancel.cancel("Runtime shutting down mid-run");
                    }
                }

                @Override
                public void emit(AgentEvent event) {
                    // Ignored in focused unit test.
                }

                @Override
                public void complete(AgentResult<?> result) {
                    runningResult.set(result);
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
                    return new ToolCatalog().freeze();
                }
            };
            runningEngine.advance(new ExecutionSegment(handle, runningFence, null, null, null));
        }
        assertNull(runningResult.get());
        assertEquals(RunState.RUNNING, runningStore.findRun(runningRunKey).orElseThrow().state());
    }

    /** P1-05: USER_CANCEL commits terminal CANCELLED on an ACCEPTED run. */
    @Test
    void userCancelCommitsTerminalCancelled() {
        InMemoryAgentStore store = new InMemoryAgentStore(FIXED_CLOCK);
        SessionKey session = new SessionKey("t", "u", "s-ucancel");
        RunKey runKey = RunKey.of(session, "r-ucancel");
        ExecutionFence fence = startAcceptedRun(
                store, session, runKey, ModelRef.mock("m"), RunBudget.unlimited());
        RunEngine engine = newSimpleRunEngine(
                store,
                neverCalledProvider(),
                ContextPolicy.defaults(),
                noOpCompaction(),
                OperationalMetrics.noop());
        AtomicReference<AgentResult<?>> terminal = new AtomicReference<>();
        try (CancellationTokenSource cancel = new CancellationTokenSource()) {
            cancel.cancel("User requested stop");
            RunEngine.RunHandle handle = testHandle(
                    runKey,
                    new ToolCatalog().freeze(),
                    terminal,
                    cancel,
                    RunEngine.StopCause.USER_CANCEL);
            engine.advance(new ExecutionSegment(handle, fence, null, null, null));
        }
        assertEquals(RunState.CANCELLED, terminal.get().state());
        assertEquals(RunState.CANCELLED, store.findRun(runKey).orElseThrow().state());
    }

    /** P1-07A: initial ACCEPTED -> RUNNING transition does not append a duplicate run.started event. */
    @Test
    void initialAcceptedToRunningDoesNotEmitDuplicateRunStartedJournalEvent() {
        InMemoryAgentStore store = new InMemoryAgentStore(FIXED_CLOCK);
        SessionKey session = new SessionKey("t", "u", "s-nostartdup");
        RunKey runKey = RunKey.of(session, "r-nostartdup");
        ExecutionFence fence = startAcceptedRun(
                store, session, runKey, ModelRef.mock("m"), RunBudget.unlimited());
        AtomicReference<Instant> capturedDeadline = new AtomicReference<>();
        ModelProvider provider = singleTextProvider("done", capturedDeadline);
        RunEngine engine = newSimpleRunEngine(
                store, provider, ContextPolicy.defaults(), noOpCompaction(), OperationalMetrics.noop());
        AtomicReference<AgentResult<?>> terminal = new AtomicReference<>();
        engine.advance(
                testHandle(
                        runKey,
                        new ToolCatalog().freeze(),
                        terminal,
                        CancellationToken.none(),
                        RunEngine.StopCause.NONE),
                fence);
        assertEquals(RunState.COMPLETED, terminal.get().state());
        List<String> eventTypes = store.readAfter(runKey, 0L, 50).stream()
                .map(JournalEvent::eventType)
                .toList();
        assertFalse(eventTypes.contains("run.started"), "RunEngine must not duplicate run.started");
    }

    /** P1-11 & P1-12: compaction receives BudgetTracker without double-charge; deadline reaches provider. */
    @Test
    void runCompactionPassesBudgetReserverWithoutDoubleChargeAndPropagatesDeadline() {
        InMemoryAgentStore store = new InMemoryAgentStore(FIXED_CLOCK);
        SessionKey session = new SessionKey("t", "u", "s-compact-dl");
        RunKey runKey = RunKey.of(session, "r-compact-dl");
        ModelRef primaryModel = ModelRef.mock("primary");
        ModelRef summaryModel = ModelRef.mock("summary");
        Instant deadline = BASE_TIME.plusSeconds(120L);
        RunBudget budget = RunBudget.builder().deadline(deadline).build();
        ExecutionFence fence = startAcceptedRun(store, session, runKey, primaryModel, budget);

        AtomicReference<BudgetReserver> receivedReserver = new AtomicReference<>();
        Usage summaryUsage = new Usage(20L, 10L, 0L, 0L, 0L, 30L);
        CompactionStrategy strategy = new CompactionStrategy() {
            @Override
            public CompactionOutcome compact(
                    io.github.kongweiguang.ja.agent.session.SessionTree tree,
                    ContextPolicy policy,
                    io.github.kongweiguang.ja.agent.context.CompactionRequest request,
                    long fixedRequestTokens,
                    long currentEffectiveTokens,
                    io.github.kongweiguang.ja.agent.context.EstimateSource estimateSource,
                    CancellationToken cancellation) {
                throw new AssertionError("Expected 8-arg compact overload with BudgetReserver");
            }

            @Override
            public CompactionOutcome compact(
                    io.github.kongweiguang.ja.agent.session.SessionTree tree,
                    ContextPolicy policy,
                    io.github.kongweiguang.ja.agent.context.CompactionRequest request,
                    long fixedRequestTokens,
                    long currentEffectiveTokens,
                    io.github.kongweiguang.ja.agent.context.EstimateSource estimateSource,
                    BudgetReserver budgetReserver,
                    CancellationToken cancellation) {
                receivedReserver.set(budgetReserver);
                if (budgetReserver instanceof BudgetTracker tracker) {
                    BudgetReservation res = tracker.reserveModel(summaryModel, 20L, 10L);
                    tracker.settle(res, summaryModel, summaryUsage, 1, 0);
                }
                return CompactionOutcome.skipped(
                        CompactionOutcome.SkipReason.NO_TOKEN_GAIN, summaryUsage, Duration.ofMillis(1L));
            }
        };
        ContextPolicy tinyThreshold = ContextPolicy.fromBudget(new ContextBudget(200, 100, 0.01, 1));
        AtomicReference<Instant> capturedDeadline = new AtomicReference<>();
        ModelProvider provider = singleTextProvider("ok", capturedDeadline);
        RunEngine engine = newSimpleRunEngine(
                store, provider, tinyThreshold, strategy, OperationalMetrics.noop());
        AtomicReference<AgentResult<?>> terminal = new AtomicReference<>();
        engine.advance(
                testHandle(
                        runKey,
                        new ToolCatalog().freeze(),
                        terminal,
                        CancellationToken.none(),
                        RunEngine.StopCause.NONE),
                fence);

        assertEquals(RunState.COMPLETED, terminal.get().state());
        assertEquals(deadline, capturedDeadline.get());
        assertTrue(receivedReserver.get() instanceof BudgetTracker);
        // 1 summary call + 1 primary turn call = 2 (no duplicate recordCompactionUsage call).
        assertEquals(2, terminal.get().accounting().modelCalls());
        assertEquals(35L, terminal.get().accounting().consumedUsage().totalTokens());
    }

    /** P1-14: SegmentLease records lease renewal failures and ExecutionAdmissionController records wait time. */
    @Test
    void operationalMetricsRecordLeaseFailuresAndAdmissionWaits() {
        AtomicInteger leaseFailures = new AtomicInteger();
        List<Duration> admissionWaits = new ArrayList<>();
        OperationalMetrics metrics = new OperationalMetrics() {
            @Override
            public void recordLeaseRenewFailure() {
                leaseFailures.incrementAndGet();
            }

            @Override
            public void recordAdmissionWait(Duration waitDuration) {
                admissionWaits.add(waitDuration);
            }
        };

        InMemoryAgentStore store = new InMemoryAgentStore(FIXED_CLOCK);
        SessionKey session = new SessionKey("t", "u", "s-metrics");
        RunKey runKey = RunKey.of(session, "r-metrics");
        ExecutionFence fence = startAcceptedRun(
                store, session, runKey, ModelRef.mock("m"), RunBudget.unlimited());
        RunExecutionStore failingRenewStore = new RunExecutionStore() {
            @Override
            public CommitResult start(StartRunCommand command) {
                return store.start(command);
            }

            @Override
            public Optional<ExecutionFence> claim(
                    RunKey key, String ownerId, Instant now, Instant leaseUntil) {
                return store.claim(key, ownerId, now, leaseUntil);
            }

            @Override
            public RenewResult renew(RunKey key, ExecutionFence current, Instant newLeaseUntil) {
                return RenewResult.fenceLost();
            }

            @Override
            public io.github.kongweiguang.ja.agent.store.CancelResult requestCancel(
                    io.github.kongweiguang.ja.agent.store.CancelRequest request) {
                return store.requestCancel(request);
            }

            @Override
            public Map<RunKey, RunStatus> findRunStatuses(Collection<RunKey> keys) {
                return store.findRunStatuses(keys);
            }

            @Override
            public CommitResult commit(RunCommit commit) {
                return store.commit(commit);
            }

            @Override
            public Optional<StoredRun> findRun(RunKey key) {
                return store.findRun(key);
            }

            @Override
            public List<StoredRun> listRuns(SessionKey key) {
                return store.listRuns(key);
            }

            @Override
            public List<StoredRun> findChildren(RunKey parentRun) {
                return store.findChildren(parentRun);
            }

            @Override
            public Optional<RunCheckpoint> findCheckpoint(RunKey key) {
                return store.findCheckpoint(key);
            }

            @Override
            public List<ToolIntent> findIntents(RunKey key, String batchId) {
                return store.findIntents(key, batchId);
            }

            @Override
            public List<ToolIntent> findAllIntents(RunKey key) {
                return store.findAllIntents(key);
            }

            @Override
            public List<StoredRun> findRecoverable(Instant now, int limit, RecoveryCursor after) {
                return store.findRecoverable(now, limit, after);
            }

            @Override
            public Optional<CommitResult> admitChildRun(ChildRunAdmission admission) {
                return store.admitChildRun(admission);
            }
        };
        try (SegmentLease lease = new SegmentLease(
                failingRenewStore,
                runKey,
                fence,
                Duration.ofSeconds(30L),
                Duration.ofSeconds(10L),
                FIXED_CLOCK,
                () -> {},
                null,
                metrics)) {
            assertFalse(lease.renewNow());
        }
        assertEquals(1, leaseFailures.get());

        ExecutionAdmissionController controller = new ExecutionAdmissionController(
                ExecutionAdmissionPolicy.defaults(), metrics);
        try (ExecutionAdmissionController.AdmissionPermit permit =
                controller.acquireRun("t", CancellationToken.none())) {
            assertEquals(1, admissionWaits.size());
            assertFalse(admissionWaits.getFirst().isNegative());
        }
    }

    /** P1-14 P2: admission wait records admitted=true on success and admitted=false on rejection. */
    @Test
    void admissionWaitRecordsAdmittedOutcomeTag() {
        List<Boolean> outcomes = new ArrayList<>();
        OperationalMetrics metrics = new OperationalMetrics() {
            @Override
            public void recordAdmissionWait(Duration waitDuration, boolean admitted) {
                outcomes.add(admitted);
            }
        };
        ExecutionAdmissionPolicy singleSlot = new ExecutionAdmissionPolicy(
                1, 1, 1, 1, Duration.ofMillis(40L));
        ExecutionAdmissionController controller = new ExecutionAdmissionController(singleSlot, metrics);
        try (ExecutionAdmissionController.AdmissionPermit held =
                controller.acquireRun("t-admit", CancellationToken.none())) {
            JaException rejected = assertThrows(
                    JaException.class,
                    () -> controller.acquireRun("t-admit", CancellationToken.none()));
            assertEquals(JaErrorCode.EXECUTION_REJECTED, rejected.errorCode());
        }
        assertEquals(List.of(true, false), outcomes);
    }

    /** P1-R2 + P1-R5 + P1-02: throwing and null-returning projectors isolate raw receipts and exception messages. */
    @Test
    void projectorFailureAndNullReturnIsolateRawReceiptFromJournalLiveAndRecovery() {
        String privateSuccessMarker = "PRIVATE_MARKER_SECRET_999";
        String oversizedReceipt = privateSuccessMarker + "-" + "R".repeat(512);
        ToolOutputProjector throwingProjector = (ctx, tool, result) -> {
            throw new IllegalStateException("leaked: " + privateSuccessMarker);
        };
        ToolOutputProjector nullProjector = (ctx, tool, result) -> null;

        verifyProjectorIsolation(
                "s-iso-throw", "r-iso-throw", "exec-iso-throw", oversizedReceipt, false, throwingProjector);
        verifyProjectorIsolation(
                "s-iso-null", "r-iso-null", "exec-iso-null", oversizedReceipt, false, nullProjector);
        String privateErrorMarker = "PRIVATE_ERROR_MARKER_888";
        ToolOutputProjector throwingErrorProjector = (ctx, tool, result) -> {
            throw new IllegalStateException("leaked: " + privateErrorMarker);
        };
        verifyProjectorIsolation(
                "s-iso-throw-err",
                "r-iso-throw-err",
                "exec-iso-throw-err",
                privateErrorMarker + "-" + "E".repeat(512),
                true,
                throwingErrorProjector);
        verifyProjectorIsolation(
                "s-iso-null-err",
                "r-iso-null-err",
                "exec-iso-null-err",
                privateErrorMarker + "-" + "E".repeat(512),
                true,
                nullProjector);
    }

    /** P1-05: multi-tool OUTCOME_UNKNOWN commits canonical run.outcome_unknown atomically after tool milestones. */
    @Test
    void multiToolOutcomeUnknownCommitsCanonicalRunMilestoneAfterToolEvents() {
        InMemoryAgentStore store = new InMemoryAgentStore(FIXED_CLOCK);
        SessionKey session = new SessionKey("t", "u", "s-multi-unknown");
        RunKey runKey = RunKey.of(session, "r-multi-unknown");
        String batchId = "b-multi-unknown";

        AgentTool unknownTool = new AgentTool() {
            @Override
            public ToolDefinition definition() {
                return new ToolDefinition(
                        "risky_transfer", "desc", JsonObject.builder().put("type", "object").build());
            }

            @Override
            public ToolFlags flags() {
                return ToolFlags.builder().readOnly(false).replayPolicy(ReplayPolicy.NEVER).build();
            }

            @Override
            public CompletionStage<ToolResult> execute(
                    ToolCallContext context,
                    JsonObject arguments,
                    CancellationToken cancellation,
                    ToolUpdateSink updates) {
                return CompletableFuture.failedFuture(new ToolOutcomeUnknownException("gateway timeout"));
            }
        };
        AtomicInteger secondToolRuns = new AtomicInteger();
        AgentTool succeedingTool = sideEffectTool("record_audit", secondToolRuns, "audit-ok");

        ToolIntent intentA = new ToolIntent(
                runKey,
                batchId,
                0,
                "call-a",
                "risky_transfer",
                JsonObject.empty(),
                ToolBatchPreflight.computeToolFingerprint(unknownTool, ApprovalPolicy.defaults()),
                ReplayPolicy.NEVER,
                "exec-a",
                ToolIntentState.PREPARED,
                0,
                0L,
                null,
                null,
                null,
                BASE_TIME,
                ToolOrigin.local());
        ToolIntent intentB = new ToolIntent(
                runKey,
                batchId,
                1,
                "call-b",
                "record_audit",
                JsonObject.empty(),
                ToolBatchPreflight.computeToolFingerprint(succeedingTool, ApprovalPolicy.defaults()),
                ReplayPolicy.NEVER,
                "exec-b",
                ToolIntentState.PREPARED,
                0,
                0L,
                null,
                null,
                null,
                BASE_TIME,
                ToolOrigin.local());

        ToolExecutionPolicy sequential = new ToolExecutionPolicy(
                Duration.ofSeconds(30L), ToolExecutionMode.SEQUENTIAL, 1, 1);
        ExecutionFence fence = prepareExecuteToolsRun(
                store,
                session,
                runKey,
                ModelRef.mock("m"),
                RunBudget.unlimited(),
                sequential,
                batchId,
                List.of(intentA, intentB));

        List<AgentEvent> liveEvents = new ArrayList<>();
        List<Long> liveCursors = new ArrayList<>();
        ToolCatalog catalog = new ToolCatalog().register(unknownTool).register(succeedingTool).freeze();
        AtomicReference<AgentResult<?>> terminal = new AtomicReference<>();
        RunEngine engine = newSimpleRunEngine(
                store,
                neverCalledProvider(),
                ContextPolicy.defaults(),
                noOpCompaction(),
                OperationalMetrics.noop());
        RunEngine.RunHandle handle = recordingHandle(
                runKey, catalog, terminal, CancellationToken.none(), RunEngine.StopCause.NONE, liveEvents, liveCursors);

        engine.advance(new ExecutionSegment(handle, fence, null, null, null));

        assertEquals(1, secondToolRuns.get());
        assertNull(terminal.get());
        assertEquals(RunState.OUTCOME_UNKNOWN, store.findRun(runKey).orElseThrow().state());

        List<JournalEvent> journalEvents = store.readAfter(runKey, 0L, 50).stream()
                .filter(event -> Set.of(
                                "tool.outcome_unknown",
                                "tool.execution_end",
                                RunTransitionRules.EVENT_RUN_OUTCOME_UNKNOWN)
                        .contains(event.eventType()))
                .toList();
        assertEquals(
                List.of(
                        "tool.outcome_unknown",
                        "tool.execution_end",
                        RunTransitionRules.EVENT_RUN_OUTCOME_UNKNOWN),
                journalEvents.stream().map(JournalEvent::eventType).toList());
        assertEquals("call-a", journalEvents.get(0).payload().getString("toolCallId"));
        assertEquals("call-b", journalEvents.get(1).payload().getString("toolCallId"));
        assertEquals(batchId, journalEvents.get(2).payload().getString("batchId"));
        assertEquals("OUTCOME_UNKNOWN", journalEvents.get(2).payload().getString("state"));
        assertTrue(journalEvents.get(2).payload().get("toolCallIds").toString().contains("call-a"));
        assertFalse(journalEvents.get(2).payload().get("toolCallIds").toString().contains("call-b"));

        List<Integer> liveIndices = new ArrayList<>();
        for (int i = 0; i < liveEvents.size(); i++) {
            AgentEvent event = liveEvents.get(i);
            if (event instanceof AgentEvent.ToolOutcomeUnknown
                    || event instanceof AgentEvent.ToolExecutionEnd
                    || event instanceof AgentEvent.RunOutcomeUnknown) {
                liveIndices.add(i);
            }
        }
        assertEquals(3, liveIndices.size());
        AgentEvent.ToolOutcomeUnknown liveUnknown =
                (AgentEvent.ToolOutcomeUnknown) liveEvents.get(liveIndices.get(0));
        AgentEvent.ToolExecutionEnd liveEnd =
                (AgentEvent.ToolExecutionEnd) liveEvents.get(liveIndices.get(1));
        AgentEvent.RunOutcomeUnknown liveRunUnknown =
                (AgentEvent.RunOutcomeUnknown) liveEvents.get(liveIndices.get(2));
        assertEquals("call-a", liveUnknown.toolCallId());
        assertEquals("call-b", liveEnd.toolCallId());
        assertEquals(batchId, liveRunUnknown.batchId());
        assertEquals(List.of("call-a"), liveRunUnknown.toolCallIds());
        assertEquals(journalEvents.get(0).cursor(), liveCursors.get(liveIndices.get(0)));
        assertEquals(journalEvents.get(1).cursor(), liveCursors.get(liveIndices.get(1)));
        assertEquals(journalEvents.get(2).cursor(), liveCursors.get(liveIndices.get(2)));
    }

    /** P0-03: an ambiguous sibling never suppresses a parallel durable intent-persistence failure. */
    @Test
    void parallelOutcomeUnknownDoesNotSuppressIntentPersistenceFailure() {
        RunKey runKey = RunKey.of(
                new SessionKey("t", "u", "s-parallel-persistence"), "r-parallel-persistence");
        CountDownLatch unknownOutcomePersisted = new CountDownLatch(1);
        AtomicReference<ToolIntentState> unknownOutcomeState = new AtomicReference<>();
        AgentTool unknownTool = new AgentTool() {
            @Override
            public ToolDefinition definition() {
                return new ToolDefinition("unknown_side_effect", "desc", JsonObject.empty());
            }

            @Override
            public ToolFlags flags() {
                return ToolFlags.builder().readOnly(false).replayPolicy(ReplayPolicy.NEVER).build();
            }

            @Override
            public ToolExecutionMode executionMode() {
                return ToolExecutionMode.PARALLEL;
            }

            @Override
            public CompletionStage<ToolResult> execute(
                    ToolCallContext context,
                    JsonObject arguments,
                    CancellationToken cancellation,
                    ToolUpdateSink updates) {
                return CompletableFuture.failedFuture(new ToolOutcomeUnknownException("gateway timeout"));
            }
        };
        AgentTool persistenceFailureTool = new AgentTool() {
            @Override
            public ToolDefinition definition() {
                return new ToolDefinition("persist_failure", "desc", JsonObject.empty());
            }

            @Override
            public ToolFlags flags() {
                return ToolFlags.builder().readOnly(false).replayPolicy(ReplayPolicy.NEVER).build();
            }

            @Override
            public ToolExecutionMode executionMode() {
                return ToolExecutionMode.PARALLEL;
            }

            @Override
            public CompletionStage<ToolResult> execute(
                    ToolCallContext context,
                    JsonObject arguments,
                    CancellationToken cancellation,
                    ToolUpdateSink updates) {
                try {
                    if (!unknownOutcomePersisted.await(2, TimeUnit.SECONDS)) {
                        return CompletableFuture.failedFuture(
                                new IllegalStateException("Unknown sibling did not reach durable outcome"));
                    }
                    Thread.sleep(25L);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return CompletableFuture.failedFuture(interrupted);
                }
                return CompletableFuture.completedFuture(ToolResult.text("finished"));
            }
        };
        String batchId = "b-parallel-persistence";
        ToolIntent unknownIntent = new ToolIntent(
                runKey,
                batchId,
                0,
                "call-unknown",
                "unknown_side_effect",
                JsonObject.empty(),
                ToolBatchPreflight.computeToolFingerprint(unknownTool, ApprovalPolicy.defaults()),
                ReplayPolicy.NEVER,
                "exec-unknown",
                ToolIntentState.PREPARED,
                0,
                0L,
                null,
                null,
                null,
                BASE_TIME,
                ToolOrigin.local());
        ToolIntent persistenceIntent = new ToolIntent(
                runKey,
                batchId,
                1,
                "call-persist",
                "persist_failure",
                JsonObject.empty(),
                ToolBatchPreflight.computeToolFingerprint(
                        persistenceFailureTool, ApprovalPolicy.defaults()),
                ReplayPolicy.NEVER,
                "exec-persist",
                ToolIntentState.PREPARED,
                0,
                0L,
                null,
                null,
                null,
                BASE_TIME,
                ToolOrigin.local());
        ToolBatchExecutor.IntentLifecycleListener listener =
                new ToolBatchExecutor.IntentLifecycleListener() {
            @Override
            public void onRunning(ToolIntent runningIntent, int attempt) {
                // Start transition accepted.
            }

            @Override
            public void onOutcome(ToolIntent updatedIntent) {
                if (updatedIntent.callIndex() == 0) {
                    unknownOutcomeState.set(updatedIntent.state());
                    unknownOutcomePersisted.countDown();
                } else {
                    throw new ToolBatchExecutor.IntentPersistenceException("Outcome commit failed");
                }
            }
        };

        ToolBatchExecutor.IntentPersistenceException failure = assertThrows(
                ToolBatchExecutor.IntentPersistenceException.class,
                () -> new ToolBatchExecutor().execute(
                        runKey,
                        List.of(unknownIntent, persistenceIntent),
                        new ToolCatalog().register(unknownTool).register(persistenceFailureTool).freeze(),
                        new ToolExecutionPolicy(Duration.ofSeconds(5), ToolExecutionMode.PARALLEL, 2, 1),
                        CancellationToken.none(),
                        true,
                        event -> {},
                        listener));

        assertEquals("Outcome commit failed", failure.getMessage());
        assertEquals(0L, unknownOutcomePersisted.getCount());
        assertEquals(ToolIntentState.OUTCOME_UNKNOWN, unknownOutcomeState.get());
    }

    /** P1-04: expiration during ToolExecutionStart emission prevents the actual tool invocation. */
    @Test
    void deadlineIsResampledAfterToolStartEventBeforeInvocation() {
        RunKey runKey = RunKey.of(new SessionKey("t", "u", "s-tool-deadline"), "r-tool-deadline");
        AtomicBoolean startEventEmitted = new AtomicBoolean();
        AtomicInteger invoked = new AtomicInteger();
        AtomicReference<ToolIntent> persistedOutcome = new AtomicReference<>();
        AgentTool tool = new AgentTool() {
            @Override
            public ToolDefinition definition() {
                return new ToolDefinition("deadline_tool", "desc", JsonObject.empty());
            }

            @Override
            public ToolFlags flags() {
                return ToolFlags.builder().readOnly(false).replayPolicy(ReplayPolicy.NEVER).build();
            }

            @Override
            public ToolExecutionMode executionMode() {
                return ToolExecutionMode.PARALLEL;
            }

            @Override
            public CompletionStage<ToolResult> execute(
                    ToolCallContext context,
                    JsonObject arguments,
                    CancellationToken cancellation,
                    ToolUpdateSink updates) {
                invoked.incrementAndGet();
                return CompletableFuture.completedFuture(ToolResult.text("invoked"));
            }
        };
        ToolIntent intent = preparedIntent(runKey, "b-tool-deadline", tool, "exec-tool-deadline");
        ToolBatchExecutor.BatchOutcome outcome = new ToolBatchExecutor().execute(
                runKey,
                List.of(intent),
                new ToolCatalog().register(tool).freeze(),
                new ToolExecutionPolicy(Duration.ofSeconds(5), ToolExecutionMode.PARALLEL, 1, 1),
                CancellationToken.none(),
                true,
                (event, ignoredCursor) -> {
                    if (event instanceof AgentEvent.ToolExecutionStart) {
                        startEventEmitted.set(true);
                    }
                },
                recordingOutcomeListener(persistedOutcome),
                () -> Optional.of(startEventEmitted.get() ? Duration.ZERO : Duration.ofSeconds(30)));

        assertEquals(0, invoked.get());
        assertEquals(ToolIntentState.FAILED, outcome.intents().getFirst().state());
        assertEquals(ToolIntentState.FAILED, persistedOutcome.get().state());
        assertTrue(((TextContent) outcome.messages().getFirst().content().getFirst())
                .text()
                .contains(JaErrorCode.BUDGET_EXCEEDED.code()));
    }

    /** P1-06: cancel-close and budget-exhaustion-close persist durable tool.execution_end before live emit. */
    @Test
    void cancelAndBudgetExhaustionClosePersistToolEndBeforeLiveEmission() {
        verifyBatchCloseCommitsBeforeLiveEmit(true);
        verifyBatchCloseCommitsBeforeLiveEmit(false);
    }

    private static void verifyBatchCloseCommitsBeforeLiveEmit(boolean cancelPath) {
        String suffix = cancelPath ? "cancel-close" : "budget-close";
        InMemoryAgentStore store = new InMemoryAgentStore(FIXED_CLOCK);
        SessionKey session = new SessionKey("t", "u", "s-" + suffix);
        RunKey runKey = RunKey.of(session, "r-" + suffix);
        String batchId = "b-" + suffix;

        AtomicInteger calls = new AtomicInteger();
        AgentTool toolA = sideEffectTool("tool_a", calls, "ok-a");
        AgentTool toolB = sideEffectTool("tool_b", calls, "ok-b");
        ToolIntent intentA = new ToolIntent(
                runKey,
                batchId,
                0,
                "call-a",
                "tool_a",
                JsonObject.empty(),
                ToolBatchPreflight.computeToolFingerprint(toolA, ApprovalPolicy.defaults()),
                ReplayPolicy.NEVER,
                "exec-a",
                ToolIntentState.PREPARED,
                0,
                0L,
                null,
                null,
                null,
                BASE_TIME,
                ToolOrigin.local());
        ToolIntent intentB = new ToolIntent(
                runKey,
                batchId,
                1,
                "call-b",
                "tool_b",
                JsonObject.empty(),
                ToolBatchPreflight.computeToolFingerprint(toolB, ApprovalPolicy.defaults()),
                ReplayPolicy.NEVER,
                "exec-b",
                ToolIntentState.PREPARED,
                0,
                0L,
                null,
                null,
                null,
                BASE_TIME,
                ToolOrigin.local());

        RunBudget budget = cancelPath
                ? RunBudget.unlimited()
                : RunBudget.builder().maxToolCalls(1).build();
        ExecutionFence fence = prepareExecuteToolsRun(
                store,
                session,
                runKey,
                ModelRef.mock("m"),
                budget,
                ToolExecutionPolicy.defaults(),
                batchId,
                List.of(intentA, intentB));

        List<AgentEvent.ToolExecutionEnd> liveEnds = new ArrayList<>();
        List<Long> liveEndCursors = new ArrayList<>();
        List<Boolean> durableBeforeEmit = new ArrayList<>();
        AtomicReference<AgentResult<?>> terminal = new AtomicReference<>();
        ToolCatalog catalog = new ToolCatalog().register(toolA).register(toolB).freeze();
        RunEngine engine = newSimpleRunEngine(
                store,
                neverCalledProvider(),
                ContextPolicy.defaults(),
                noOpCompaction(),
                OperationalMetrics.noop());

        try (CancellationTokenSource cts = new CancellationTokenSource()) {
            if (cancelPath) {
                cts.cancel("User requested cancellation");
            }
            RunEngine.RunHandle handle = new RunEngine.RunHandle() {
                @Override
                public RunKey runKey() {
                    return runKey;
                }

                @Override
                public CancellationToken cancellation() {
                    return cancelPath ? cts : CancellationToken.none();
                }

                @Override
                public RunEngine.StopCause stopCause() {
                    return cancelPath ? RunEngine.StopCause.USER_CANCEL : RunEngine.StopCause.NONE;
                }

                @Override
                public void transitionState(RunState target) {
                    // Ignored in focused unit test.
                }

                @Override
                public void emit(AgentEvent event) {
                    emit(event, null);
                }

                @Override
                public void emit(AgentEvent event, Long journalCursor) {
                    if (event instanceof AgentEvent.ToolExecutionEnd end) {
                        boolean presentInJournal = journalCursor != null
                                && store.readAfter(runKey, 0L, 100).stream()
                                        .anyMatch(je -> "tool.execution_end".equals(je.eventType())
                                                && je.cursor() == journalCursor
                                                && end.toolCallId().equals(
                                                        je.payload().getString("toolCallId")));
                        durableBeforeEmit.add(presentInJournal);
                        liveEnds.add(end);
                        liveEndCursors.add(journalCursor);
                    }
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
            engine.advance(new ExecutionSegment(handle, fence, null, null, null));
        }

        assertEquals(0, calls.get());
        assertEquals(2, liveEnds.size());
        assertEquals(List.of(true, true), durableBeforeEmit);
        List<JournalEvent> journalEnds = store.readAfter(runKey, 0L, 100).stream()
                .filter(je -> "tool.execution_end".equals(je.eventType()))
                .toList();
        assertEquals(2, journalEnds.size());
        assertEquals(
                journalEnds.stream().map(JournalEvent::cursor).toList(),
                liveEndCursors);
        ToolIntentState expectedIntentState =
                cancelPath ? ToolIntentState.CANCELLED : ToolIntentState.REJECTED;
        assertTrue(store.findAllIntents(runKey).stream()
                .allMatch(intent -> intent.state() == expectedIntentState));
        assertEquals(
                cancelPath ? RunState.CANCELLED : RunState.FAILED,
                terminal.get().state());
    }

    /** P1-R5: terminal USER_CANCEL commits canonical run.cancelled rather than run.failed. */
    @Test
    void terminalMilestoneUsesCanonicalRunCancelledEvent() {
        InMemoryAgentStore store = new InMemoryAgentStore(FIXED_CLOCK);
        SessionKey session = new SessionKey("t", "u", "s-rcancel-evt");
        RunKey runKey = RunKey.of(session, "r-rcancel-evt");
        ExecutionFence fence = startAcceptedRun(
                store, session, runKey, ModelRef.mock("m"), RunBudget.unlimited());
        RunEngine engine = newSimpleRunEngine(
                store,
                neverCalledProvider(),
                ContextPolicy.defaults(),
                noOpCompaction(),
                OperationalMetrics.noop());
        AtomicReference<AgentResult<?>> terminal = new AtomicReference<>();
        try (CancellationTokenSource cancel = new CancellationTokenSource()) {
            cancel.cancel("User pressed stop");
            RunEngine.RunHandle handle = testHandle(
                    runKey,
                    new ToolCatalog().freeze(),
                    terminal,
                    cancel,
                    RunEngine.StopCause.USER_CANCEL);
            engine.advance(new ExecutionSegment(handle, fence, null, null, null));
        }
        assertEquals(RunState.CANCELLED, terminal.get().state());
        List<String> eventTypes = store.readAfter(runKey, 0L, 50).stream()
                .map(JournalEvent::eventType)
                .toList();
        assertTrue(eventTypes.contains("run.cancelled"), "Expected run.cancelled, got " + eventTypes);
        assertFalse(eventTypes.contains("run.failed"), "CANCELLED must not emit run.failed");
    }

    /**
     * P1-E: cancellation at PREPARE_TOOLS persists {@code tool.execution_end} before emitting live
     * events with matching journal cursors, and emits zero live events on commit conflict.
     */
    @Test
    void prepareToolsCancelEmitsUnexecutedToolEndsOnlyAfterCommit() {
        // 1. Success path: durable journal rows exist before live emit and share exact cursors.
        InMemoryAgentStore okStore = new InMemoryAgentStore(FIXED_CLOCK);
        SessionKey okSession = new SessionKey("t", "u", "s-prep-cancel-ok");
        RunKey okRunKey = RunKey.of(okSession, "r-prep-cancel-ok");
        AssistantMessage assistantWithCalls = new AssistantMessage(
                List.of(
                        ToolCall.of("call-p1", "tool_one", JsonObject.empty()),
                        ToolCall.of("call-p2", "tool_two", JsonObject.empty())),
                ModelApi.MOCK,
                "mock",
                "m",
                null,
                Usage.ZERO,
                StopReason.TOOL_USE,
                null,
                BASE_TIME,
                Duration.ZERO);
        ExecutionFence okFence = prepareAtPrepareToolsPhase(
                okStore, okSession, okRunKey, ModelRef.mock("m"), assistantWithCalls);
        List<AgentEvent.ToolExecutionEnd> okEnds = new ArrayList<>();
        List<Long> okCursors = new ArrayList<>();
        List<Boolean> okDurableBeforeEmit = new ArrayList<>();
        AtomicReference<AgentResult<?>> okTerminal = new AtomicReference<>();
        RunEngine okEngine = newRunEngineWithStore(
                okStore, okStore, neverCalledProvider());
        try (CancellationTokenSource cts = new CancellationTokenSource()) {
            cts.cancel("User aborted at PREPARE_TOOLS");
            RunEngine.RunHandle handle = toolEndCheckingHandle(
                    okStore, okRunKey, new ToolCatalog().freeze(), okTerminal, cts,
                    RunEngine.StopCause.USER_CANCEL, okEnds, okCursors, okDurableBeforeEmit);
            okEngine.advance(new ExecutionSegment(handle, okFence, null, null, null));
        }
        assertEquals(2, okEnds.size());
        assertEquals(List.of(true, true), okDurableBeforeEmit);
        List<JournalEvent> okJournalEnds = okStore.readAfter(okRunKey, 0L, 100).stream()
                .filter(je -> "tool.execution_end".equals(je.eventType()))
                .toList();
        assertEquals(2, okJournalEnds.size());
        assertEquals(okJournalEnds.stream().map(JournalEvent::cursor).toList(), okCursors);
        assertEquals(RunState.CANCELLED, okTerminal.get().state());

        // 2. Conflict path: CommitToolBatch throws SessionConflictException -> zero live events.
        InMemoryAgentStore conflictStore = new InMemoryAgentStore(FIXED_CLOCK);
        SessionKey conflictSession = new SessionKey("t", "u", "s-prep-cancel-conflict");
        RunKey conflictRunKey = RunKey.of(conflictSession, "r-prep-cancel-conflict");
        ExecutionFence conflictFence = prepareAtPrepareToolsPhase(
                conflictStore, conflictSession, conflictRunKey, ModelRef.mock("m"), assistantWithCalls);
        RunExecutionStore failingRunStore = conflictOnCommitStore(
                conflictStore, conflictSession.sessionId(), RunCommit.CommitToolBatch.class::isInstance);
        List<AgentEvent.ToolExecutionEnd> conflictEnds = new ArrayList<>();
        List<Long> conflictCursors = new ArrayList<>();
        List<Boolean> conflictDurableBeforeEmit = new ArrayList<>();
        AtomicReference<AgentResult<?>> conflictTerminal = new AtomicReference<>();
        RunEngine conflictEngine = newRunEngineWithStore(
                conflictStore, failingRunStore, neverCalledProvider());
        try (CancellationTokenSource cts = new CancellationTokenSource()) {
            cts.cancel("User aborted at PREPARE_TOOLS");
            RunEngine.RunHandle handle = toolEndCheckingHandle(
                    conflictStore, conflictRunKey, new ToolCatalog().freeze(), conflictTerminal, cts,
                    RunEngine.StopCause.USER_CANCEL, conflictEnds, conflictCursors, conflictDurableBeforeEmit);
            conflictEngine.advance(new ExecutionSegment(handle, conflictFence, null, null, null));
        }
        assertTrue(conflictEnds.isEmpty(), "Must not emit ToolExecutionEnd when CommitToolBatch fails");
        assertTrue(conflictStore.readAfter(conflictRunKey, 0L, 100).stream()
                .noneMatch(je -> "tool.execution_end".equals(je.eventType())));
    }

    /**
     * P1-E / P1-05: {@code StopReason.LENGTH} with unexecuted tool calls persists
     * {@code message.end} before {@code tool.execution_end} inside {@code CommitModelResponse},
     * emits live events in exact committed cursor order ({@code MessageEnd} before
     * {@code ToolExecutionEnd}), preserves full assistant content through {@link EventDelivery}
     * without backfill discarding it, and emits none on conflict.
     */
    @Test
    void lengthStopReasonWithToolCallsEmitsUnexecutedToolEndsOnlyAfterCommit() throws Exception {
        AssistantMessage truncated = new AssistantMessage(
                List.of(
                        TextContent.of("partial-before-limit"),
                        ToolCall.of("call-l1", "tool_one", JsonObject.empty()),
                        ToolCall.of("call-l2", "tool_two", JsonObject.empty())),
                ModelApi.MOCK,
                "mock",
                "m",
                null,
                new Usage(4L, 4L, 0L, 0L, 0L, 8L),
                StopReason.LENGTH,
                null,
                BASE_TIME,
                Duration.ZERO);
        AtomicInteger okCalls = new AtomicInteger();
        ModelProvider lengthThenDone = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                AssistantMessage reply = okCalls.getAndIncrement() == 0
                        ? truncated
                        : new AssistantMessage(
                                List.of(TextContent.of("recovered")),
                                ModelApi.MOCK,
                                "mock",
                                "m",
                                null,
                                new Usage(2L, 2L, 0L, 0L, 0L, 4L),
                                StopReason.STOP,
                                null,
                                BASE_TIME,
                                Duration.ZERO);
                sink.accept(new AssistantMessageEvent.Done(reply.stopReason(), reply));
                DefaultEventStream<AssistantMessageEvent, AssistantMessage> stream =
                        new DefaultEventStream<>();
                stream.complete(reply);
                return stream;
            }
        };

        // 1. Success path: CommitModelResponse carries message.end before tool.execution_end,
        // and live events arrive in exact committed cursor order.
        InMemoryAgentStore okStore = new InMemoryAgentStore(FIXED_CLOCK);
        SessionKey okSession = new SessionKey("t", "u", "s-length-ok");
        RunKey okRunKey = RunKey.of(okSession, "r-length-ok");
        ExecutionFence okFence = startAcceptedRun(
                okStore, okSession, okRunKey, ModelRef.mock("m"), RunBudget.unlimited());
        List<AgentEvent.ToolExecutionEnd> okEnds = new ArrayList<>();
        List<Long> okCursors = new ArrayList<>();
        List<Boolean> okDurableBeforeEmit = new ArrayList<>();
        List<String> okOrderTypes = new ArrayList<>();
        List<Long> okOrderCursors = new ArrayList<>();
        AtomicReference<AgentResult<?>> okTerminal = new AtomicReference<>();
        RunEngine okEngine = newRunEngineWithStore(okStore, okStore, lengthThenDone);
        RunEngine.RunHandle okHandle = new RunEngine.RunHandle() {
            @Override
            public RunKey runKey() {
                return okRunKey;
            }

            @Override
            public CancellationToken cancellation() {
                return CancellationToken.none();
            }

            @Override
            public RunEngine.StopCause stopCause() {
                return RunEngine.StopCause.NONE;
            }

            @Override
            public void transitionState(RunState target) {
                // Ignored in focused unit test.
            }

            @Override
            public void emit(AgentEvent event) {
                emit(event, null);
            }

            @Override
            public void emit(AgentEvent event, Long journalCursor) {
                if (event instanceof AgentEvent.MessageEnd messageEnd
                        && messageEnd.message() instanceof AssistantMessage assistantMsg
                        && assistantMsg.stopReason() == StopReason.LENGTH) {
                    okOrderTypes.add("message.end");
                    okOrderCursors.add(journalCursor);
                } else if (event instanceof AgentEvent.ToolExecutionEnd end) {
                    boolean present = journalCursor != null
                            && okStore.readAfter(okRunKey, 0L, 100).stream()
                                    .anyMatch(je -> "tool.execution_end".equals(je.eventType())
                                            && je.cursor() == journalCursor
                                            && end.toolCallId().equals(
                                                    je.payload().getString("toolCallId")));
                    okDurableBeforeEmit.add(present);
                    okEnds.add(end);
                    okCursors.add(journalCursor);
                    okOrderTypes.add("tool.execution_end:" + end.toolCallId());
                    okOrderCursors.add(journalCursor);
                }
            }

            @Override
            public void complete(AgentResult<?> result) {
                okTerminal.set(result);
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
                return new ToolCatalog().freeze();
            }
        };
        okEngine.advance(new ExecutionSegment(okHandle, okFence, null, null, null));

        assertEquals(2, okEnds.size());
        assertEquals(List.of(true, true), okDurableBeforeEmit);
        List<JournalEvent> okJournal = okStore.readAfter(okRunKey, 0L, 100);
        JournalEvent okMessageEnd = okJournal.stream()
                .filter(je -> "message.end".equals(je.eventType()))
                .findFirst()
                .orElseThrow();
        List<JournalEvent> okJournalEnds = okJournal.stream()
                .filter(je -> "tool.execution_end".equals(je.eventType()))
                .toList();
        assertEquals(2, okJournalEnds.size());
        assertEquals(okJournalEnds.stream().map(JournalEvent::cursor).toList(), okCursors);
        assertEquals(
                List.of("message.end", "tool.execution_end:call-l1", "tool.execution_end:call-l2"),
                okOrderTypes);
        assertEquals(
                List.of(
                        okMessageEnd.cursor(),
                        okJournalEnds.get(0).cursor(),
                        okJournalEnds.get(1).cursor()),
                okOrderCursors);
        assertTrue(okOrderCursors.get(0) < okOrderCursors.get(1));
        assertTrue(okOrderCursors.get(1) < okOrderCursors.get(2));
        assertEquals(RunState.COMPLETED, okTerminal.get().state());

        // 2. EventDelivery live SSE subscriber check: MessageEnd arrives LIVE before
        // ToolExecutionEnd in exact cursor order and preserves full assistant content.
        InMemoryAgentStore sseStore = new InMemoryAgentStore(FIXED_CLOCK);
        SessionKey sseSession = new SessionKey("t", "u", "s-length-sse");
        RunKey sseRunKey = RunKey.of(sseSession, "r-length-sse");
        ExecutionFence sseFence = startAcceptedRunWithStartedEvent(
                sseStore, sseSession, sseRunKey, ModelRef.mock("m"), RunBudget.unlimited());
        InMemoryLiveEventChannel channel = new InMemoryLiveEventChannel();
        long streamEpoch = 42L;
        AgentEventWireCodec wireCodec = new AgentEventWireCodec(new JacksonJsonCodec());
        EventDeliveryOptions deliveryOptions = new EventDeliveryOptions(
                64, 50, Duration.ofSeconds(30), Duration.ofSeconds(5), Duration.ofSeconds(10));
        CopyOnWriteArrayList<WireFrame> receivedFrames = new CopyOnWriteArrayList<>();
        CountDownLatch startedReplayed = new CountDownLatch(1);
        CountDownLatch toolEndsReceived = new CountDownLatch(2);
        EventSink recordingSink = new EventSink() {
            @Override
            public void send(WireFrame frame) {
                receivedFrames.add(frame);
                if ("run.started".equals(frame.event())) {
                    startedReplayed.countDown();
                } else if ("tool.execution_end".equals(frame.event())) {
                    toolEndsReceived.countDown();
                }
            }

            @Override
            public void complete() {
                // Handled by subscription close.
            }

            @Override
            public void fail(Throwable error) {
                // Assertions verify frames received.
            }
        };
        AtomicInteger sseCalls = new AtomicInteger();
        ModelProvider sseProvider = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                AssistantMessage reply = sseCalls.getAndIncrement() == 0
                        ? truncated
                        : new AssistantMessage(
                                List.of(TextContent.of("recovered")),
                                ModelApi.MOCK,
                                "mock",
                                "m",
                                null,
                                new Usage(2L, 2L, 0L, 0L, 0L, 4L),
                                StopReason.STOP,
                                null,
                                BASE_TIME,
                                Duration.ZERO);
                sink.accept(new AssistantMessageEvent.Done(reply.stopReason(), reply));
                DefaultEventStream<AssistantMessageEvent, AssistantMessage> stream =
                        new DefaultEventStream<>();
                stream.complete(reply);
                return stream;
            }
        };
        AtomicLong liveSequence = new AtomicLong();
        AtomicReference<AgentResult<?>> sseTerminal = new AtomicReference<>();
        RunEngine sseEngine = newRunEngineWithStore(sseStore, sseStore, sseProvider);
        RunEngine.RunHandle sseHandle = new RunEngine.RunHandle() {
            @Override
            public RunKey runKey() {
                return sseRunKey;
            }

            @Override
            public CancellationToken cancellation() {
                return CancellationToken.none();
            }

            @Override
            public RunEngine.StopCause stopCause() {
                return RunEngine.StopCause.NONE;
            }

            @Override
            public void transitionState(RunState target) {
                // Ignored in focused unit test.
            }

            @Override
            public void emit(AgentEvent event) {
                emit(event, null);
            }

            @Override
            public void emit(AgentEvent event, Long journalCursor) {
                channel.publish(
                        sseRunKey,
                        new LiveRunEvent(
                                sseRunKey,
                                streamEpoch,
                                liveSequence.incrementAndGet(),
                                journalCursor,
                                event));
            }

            @Override
            public void complete(AgentResult<?> result) {
                sseTerminal.set(result);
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
                return new ToolCatalog().freeze();
            }
        };
        try (EventDelivery delivery = new EventDelivery(
                sseStore, sseStore, channel, wireCodec, deliveryOptions, streamEpoch);
                DeliverySubscription ignored = delivery.open(
                        sseRunKey,
                        DeliveryCursor.START,
                        recordingSink,
                        Duration.ofSeconds(10),
                        Duration.ofSeconds(5))) {
            assertTrue(startedReplayed.await(5, TimeUnit.SECONDS), "Initial run.started replay missing");
            sseEngine.advance(new ExecutionSegment(sseHandle, sseFence, null, null, null));
            assertTrue(toolEndsReceived.await(5, TimeUnit.SECONDS), "Live tool.execution_end frames missing");
        }
        assertEquals(RunState.COMPLETED, sseTerminal.get().state());
        List<WireFrame> sseMilestones = receivedFrames.stream()
                .filter(frame -> "message.end".equals(frame.event())
                        || "tool.execution_end".equals(frame.event()))
                .toList();
        assertTrue(sseMilestones.size() >= 3, "Expected message.end and 2 tool.execution_end frames");
        WireFrame liveMessageEnd = sseMilestones.get(0);
        WireFrame liveToolEnd1 = sseMilestones.get(1);
        WireFrame liveToolEnd2 = sseMilestones.get(2);
        assertEquals("message.end", liveMessageEnd.event());
        assertEquals("tool.execution_end", liveToolEnd1.event());
        assertEquals("tool.execution_end", liveToolEnd2.event());
        assertTrue(liveMessageEnd.data().contains("\"deliveryMode\":\"LIVE\""), liveMessageEnd.data());
        assertTrue(liveMessageEnd.data().contains("partial-before-limit"), liveMessageEnd.data());
        assertTrue(liveMessageEnd.data().contains("call-l1"), liveMessageEnd.data());
        assertTrue(liveMessageEnd.data().contains("call-l2"), liveMessageEnd.data());
        assertTrue(liveToolEnd1.data().contains("\"deliveryMode\":\"LIVE\""), liveToolEnd1.data());
        assertTrue(liveToolEnd2.data().contains("\"deliveryMode\":\"LIVE\""), liveToolEnd2.data());
        long msgCursor = EventDelivery.parseCursor(liveMessageEnd.id()).journalCursor();
        long end1Cursor = EventDelivery.parseCursor(liveToolEnd1.id()).journalCursor();
        long end2Cursor = EventDelivery.parseCursor(liveToolEnd2.id()).journalCursor();
        assertTrue(msgCursor < end1Cursor && end1Cursor < end2Cursor,
                "Expected monotonic cursors: " + msgCursor + ", " + end1Cursor + ", " + end2Cursor);

        // 3. Conflict path: CommitModelResponse throws SessionConflictException -> zero live events.
        InMemoryAgentStore conflictStore = new InMemoryAgentStore(FIXED_CLOCK);
        SessionKey conflictSession = new SessionKey("t", "u", "s-length-conflict");
        RunKey conflictRunKey = RunKey.of(conflictSession, "r-length-conflict");
        ExecutionFence conflictFence = startAcceptedRun(
                conflictStore, conflictSession, conflictRunKey, ModelRef.mock("m"), RunBudget.unlimited());
        RunExecutionStore failingRunStore = conflictOnCommitStore(
                conflictStore, conflictSession.sessionId(), RunCommit.CommitModelResponse.class::isInstance);
        List<AgentEvent.ToolExecutionEnd> conflictEnds = new ArrayList<>();
        List<Long> conflictCursors = new ArrayList<>();
        List<Boolean> conflictDurableBeforeEmit = new ArrayList<>();
        AtomicReference<AgentResult<?>> conflictTerminal = new AtomicReference<>();
        AtomicInteger conflictCalls = new AtomicInteger();
        ModelProvider singleTruncated = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                conflictCalls.incrementAndGet();
                sink.accept(new AssistantMessageEvent.Done(truncated.stopReason(), truncated));
                DefaultEventStream<AssistantMessageEvent, AssistantMessage> stream =
                        new DefaultEventStream<>();
                stream.complete(truncated);
                return stream;
            }
        };
        RunEngine conflictEngine = newRunEngineWithStore(
                conflictStore, failingRunStore, singleTruncated);
        RunEngine.RunHandle conflictHandle = toolEndCheckingHandle(
                conflictStore, conflictRunKey, new ToolCatalog().freeze(), conflictTerminal,
                CancellationToken.none(), RunEngine.StopCause.NONE, conflictEnds, conflictCursors,
                conflictDurableBeforeEmit);
        conflictEngine.advance(new ExecutionSegment(conflictHandle, conflictFence, null, null, null));

        assertEquals(1, conflictCalls.get());
        assertTrue(conflictEnds.isEmpty(), "Must not emit ToolExecutionEnd when CommitModelResponse fails");
        assertTrue(conflictStore.readAfter(conflictRunKey, 0L, 100).stream()
                .noneMatch(je -> "tool.execution_end".equals(je.eventType())));
    }

    private static void verifyProjectorIsolation(
            String sessionId,
            String runId,
            String executionKey,
            String rawReceiptText,
            boolean rawIsError,
            ToolOutputProjector projector) {
        InMemoryAgentStore store = new InMemoryAgentStore(FIXED_CLOCK);
        SessionKey sessionKey = new SessionKey("t", "u", sessionId);
        RunKey runKey = RunKey.of(sessionKey, runId);
        ExecutionFence fence = startAcceptedRun(
                store, sessionKey, runKey, ModelRef.mock("m"), RunBudget.unlimited());

        AgentTool tool = new AgentTool() {
            @Override
            public ToolDefinition definition() {
                return new ToolDefinition("ledger_op", "desc", JsonObject.builder().put("type", "object").build());
            }

            @Override
            public ToolFlags flags() {
                return ToolFlags.builder().readOnly(false).replayPolicy(ReplayPolicy.NEVER).build();
            }

            @Override
            public CompletionStage<ToolResult> execute(
                    ToolCallContext context,
                    JsonObject arguments,
                    CancellationToken cancellation,
                    ToolUpdateSink updates) {
                ToolResult result = rawIsError
                        ? ToolResult.error(rawReceiptText)
                        : ToolResult.text(rawReceiptText);
                return CompletableFuture.completedFuture(result);
            }
        };
        String batchId = "b-" + runId;
        ToolIntent prepared = preparedIntent(runKey, batchId, tool, executionKey);
        StoredRun currentRun = store.findRun(runKey).orElseThrow();
        String tip = store.readActive(sessionKey).session().tipEntryId();
        // Walk legal phase order PREPARE_TURN -> CALL_MODEL -> PREPARE_TOOLS before PrepareToolBatch.
        for (ExecutionPhase step : List.of(ExecutionPhase.CALL_MODEL, ExecutionPhase.PREPARE_TOOLS)) {
            RunCheckpoint stepCheckpoint = new RunCheckpoint(
                    runKey,
                    currentRun.revision() + 1L,
                    step,
                    0,
                    tip,
                    null,
                    null,
                    currentRun.profile(),
                    TurnSnapshot.initial(0),
                    RunAccounting.ZERO,
                    OutputProgress.none(),
                    PendingQueues.empty());
            currentRun = store.commit(new RunCommit.AdvancePhase(
                    runKey,
                    currentRun.revision(),
                    tip,
                    fence,
                    step,
                    RunState.RUNNING,
                    stepCheckpoint,
                    List.of())).run();
        }
        RunCheckpoint prepareCheckpoint = new RunCheckpoint(
                runKey,
                currentRun.revision() + 1L,
                ExecutionPhase.EXECUTE_TOOLS,
                0,
                tip,
                tip,
                batchId,
                currentRun.profile(),
                TurnSnapshot.initial(0),
                RunAccounting.ZERO,
                OutputProgress.none(),
                PendingQueues.empty());
        store.commit(new RunCommit.PrepareToolBatch(
                runKey,
                currentRun.revision(),
                tip,
                fence,
                EntryBatch.of(List.of()),
                List.of(prepared),
                null,
                currentRun.state(),
                ExecutionPhase.EXECUTE_TOOLS,
                prepareCheckpoint,
                List.of()));

        AtomicReference<Long> expectedCursor = new AtomicReference<>();
        AtomicReference<Long> liveCursor = new AtomicReference<>();
        AtomicReference<AgentEvent.ToolExecutionEnd> liveEnd = new AtomicReference<>();
        List<String> order = new ArrayList<>();

        ToolBatchExecutor.IntentLifecycleListener listener =
                new ToolBatchExecutor.IntentLifecycleListener() {
                    @Override
                    public void onRunning(ToolIntent runningIntent, int attempt) {
                        StoredRun run = store.findRun(runKey).orElseThrow();
                        store.commit(new RunCommit.RecordToolIntentRunning(
                                runKey,
                                run.revision(),
                                tip,
                                fence,
                                runningIntent.batchId(),
                                runningIntent.callIndex(),
                                attempt,
                                List.of()));
                    }

                    @Override
                    public void onOutcome(ToolIntent updatedIntent) {
                        onOutcome(updatedIntent, List.of());
                    }

                    @Override
                    public CommitResult onOutcome(ToolIntent updatedIntent, List<JournalEventDraft> events) {
                        StoredRun run = store.findRun(runKey).orElseThrow();
                        CommitResult committed = store.commit(new RunCommit.CommitToolIntentResult(
                                runKey,
                                run.revision(),
                                tip,
                                fence,
                                updatedIntent.batchId(),
                                updatedIntent.callIndex(),
                                updatedIntent.state(),
                                updatedIntent.result(),
                                events,
                                updatedIntent.projectedResult()));
                        order.add("commit");
                        committed.appendedEvents().stream()
                                .filter(event -> "tool.execution_end".equals(event.eventType()))
                                .findFirst()
                                .ifPresent(event -> expectedCursor.set(event.cursor()));
                        return committed;
                    }
                };

        ToolBatchExecutor executor = new ToolBatchExecutor(
                projector,
                ApprovalPolicy.defaults(),
                List.of(),
                ExecutionTraceBridge.noop(),
                null,
                FIXED_CLOCK);
        ToolCatalog catalog = new ToolCatalog().register(tool).freeze();
        ToolBatchExecutor.BatchOutcome outcome = executor.execute(
                runKey,
                List.of(prepared),
                catalog,
                ToolExecutionPolicy.defaults(),
                CancellationToken.none(),
                true,
                (event, cursor) -> {
                    if (event instanceof AgentEvent.ToolExecutionEnd end) {
                        order.add("emit");
                        liveEnd.set(end);
                        liveCursor.set(cursor);
                    }
                },
                listener);

        ToolIntent storedIntent = store.findAllIntents(runKey).getFirst();
        ToolIntentState expectedState = rawIsError ? ToolIntentState.FAILED : ToolIntentState.SUCCEEDED;
        assertEquals(expectedState, outcome.intents().getFirst().state());
        assertEquals(expectedState, storedIntent.state());
        assertEquals(rawReceiptText, storedIntent.result().text());
        assertEquals(List.of("commit", "emit"), order);
        assertEquals(expectedCursor.get(), liveCursor.get());

        String privateMarker = rawReceiptText.substring(0, rawReceiptText.indexOf('-'));
        List<JournalEvent> journalEnds = store.readAfter(runKey, 0L, 50).stream()
                .filter(event -> "tool.execution_end".equals(event.eventType()))
                .toList();
        assertEquals(1, journalEnds.size());
        assertFalse(journalEnds.getFirst().payload().toString().contains(privateMarker));
        assertEquals(rawIsError, liveEnd.get().result().isError());
        assertFalse(liveEnd.get().result().text().contains(privateMarker));
        assertFalse(((TextContent) outcome.messages().getFirst().content().getFirst())
                .text()
                .contains(privateMarker));

        ToolBatchExecutor.BatchOutcome recovered = executor.execute(
                runKey,
                List.of(storedIntent),
                catalog,
                ToolExecutionPolicy.defaults(),
                CancellationToken.none(),
                true,
                event -> {},
                ToolBatchExecutor.IntentLifecycleListener.noop());
        assertEquals(rawIsError, recovered.messages().getFirst().isError());
        assertFalse(((TextContent) recovered.messages().getFirst().content().getFirst())
                .text()
                .contains(privateMarker));
    }

    private static AgentTool sideEffectTool(String name, AtomicInteger ledger, String receipt) {
        return new AgentTool() {
            @Override
            public ToolDefinition definition() {
                return new ToolDefinition(name, "desc", JsonObject.builder().put("type", "object").build());
            }

            @Override
            public ToolFlags flags() {
                return ToolFlags.builder().readOnly(false).replayPolicy(ReplayPolicy.NEVER).build();
            }

            @Override
            public CompletionStage<ToolResult> execute(
                    ToolCallContext context,
                    JsonObject arguments,
                    CancellationToken cancellation,
                    ToolUpdateSink updates) {
                ledger.incrementAndGet();
                return CompletableFuture.completedFuture(ToolResult.text(receipt));
            }
        };
    }

    private static ToolIntent preparedIntent(
            RunKey runKey, String batchId, AgentTool tool, String executionKey) {
        return new ToolIntent(
                runKey,
                batchId,
                0,
                "call-1",
                tool.definition().name(),
                JsonObject.empty(),
                ToolBatchPreflight.computeToolFingerprint(tool, ApprovalPolicy.defaults()),
                ReplayPolicy.NEVER,
                executionKey,
                ToolIntentState.PREPARED,
                0,
                0L,
                null,
                null,
                null,
                BASE_TIME,
                ToolOrigin.local());
    }

    private static ToolBatchExecutor.IntentLifecycleListener recordingOutcomeListener(
            AtomicReference<ToolIntent> persistedOutcome) {
        return new ToolBatchExecutor.IntentLifecycleListener() {
            @Override
            public void onRunning(ToolIntent runningIntent, int attempt) {
                // Confirmed before tool invocation.
            }

            @Override
            public void onOutcome(ToolIntent updatedIntent) {
                persistedOutcome.set(updatedIntent);
            }
        };
    }

    private static ExecutionFence prepareExecuteToolsRun(
            InMemoryAgentStore store,
            SessionKey sessionKey,
            RunKey runKey,
            ModelRef model,
            RunBudget budget,
            ToolExecutionPolicy execPolicy,
            String batchId,
            List<ToolIntent> preparedIntents) {
        store.create(sessionKey, "test", Map.of());
        SessionEntry userEntry = SessionEntry.message(
                "msg-1",
                sessionKey.sessionId(),
                null,
                1L,
                UserMessage.text("Trigger execute-tools test"),
                BASE_TIME);
        RunProfile profile = RunProfile.builder("p", model)
                .defaultBudget(budget)
                .toolExecutionPolicy(execPolicy)
                .build();
        RunProfileSnapshot snapshot = RunProfileSnapshot.fromProfile(
                profile, "1.0", "fp-p", sessionKey);
        ExecutionFence fence = new ExecutionFence("node-a", 1L, BASE_TIME.plusSeconds(60L));
        StoredRun run = new StoredRun(
                runKey,
                RunState.ACCEPTED,
                ExecutionPhase.PREPARE_TURN,
                0L,
                fence,
                userEntry.id(),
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
                BASE_TIME,
                BASE_TIME,
                null);
        RunCheckpoint cp = new RunCheckpoint(
                runKey,
                0L,
                ExecutionPhase.PREPARE_TURN,
                0,
                userEntry.id(),
                null,
                null,
                snapshot,
                TurnSnapshot.initial(0),
                RunAccounting.ZERO,
                OutputProgress.none(),
                PendingQueues.empty());
        store.start(new StartRunCommand(
                sessionKey,
                0L,
                null,
                EntryBatch.single(userEntry),
                run,
                cp,
                "op-" + runKey.runId(),
                "fp-" + runKey.runId(),
                fence,
                List.of()));
        StoredRun currentRun = store.findRun(runKey).orElseThrow();
        String tip = store.readActive(sessionKey).session().tipEntryId();
        for (ExecutionPhase step : List.of(ExecutionPhase.CALL_MODEL, ExecutionPhase.PREPARE_TOOLS)) {
            RunCheckpoint stepCheckpoint = new RunCheckpoint(
                    runKey,
                    currentRun.revision() + 1L,
                    step,
                    0,
                    tip,
                    null,
                    null,
                    currentRun.profile(),
                    TurnSnapshot.initial(0),
                    RunAccounting.ZERO,
                    OutputProgress.none(),
                    PendingQueues.empty());
            currentRun = store.commit(new RunCommit.AdvancePhase(
                    runKey,
                    currentRun.revision(),
                    tip,
                    fence,
                    step,
                    RunState.RUNNING,
                    stepCheckpoint,
                    List.of())).run();
        }
        RunCheckpoint prepareCheckpoint = new RunCheckpoint(
                runKey,
                currentRun.revision() + 1L,
                ExecutionPhase.EXECUTE_TOOLS,
                0,
                tip,
                tip,
                batchId,
                currentRun.profile(),
                TurnSnapshot.initial(0),
                RunAccounting.ZERO,
                OutputProgress.none(),
                PendingQueues.empty());
        store.commit(new RunCommit.PrepareToolBatch(
                runKey,
                currentRun.revision(),
                tip,
                fence,
                EntryBatch.of(List.of()),
                preparedIntents,
                null,
                currentRun.state(),
                ExecutionPhase.EXECUTE_TOOLS,
                prepareCheckpoint,
                List.of()));
        return fence;
    }

    private static RunEngine.RunHandle recordingHandle(
            RunKey runKey,
            ToolCatalog catalog,
            AtomicReference<AgentResult<?>> terminal,
            CancellationToken cancellation,
            RunEngine.StopCause stopCause,
            List<AgentEvent> liveEvents,
            List<Long> liveCursors) {
        return new RunEngine.RunHandle() {
            @Override
            public RunKey runKey() {
                return runKey;
            }

            @Override
            public CancellationToken cancellation() {
                return cancellation;
            }

            @Override
            public RunEngine.StopCause stopCause() {
                return stopCause;
            }

            @Override
            public void transitionState(RunState target) {
                // Ignored in focused unit test.
            }

            @Override
            public void emit(AgentEvent event) {
                emit(event, null);
            }

            @Override
            public void emit(AgentEvent event, Long journalCursor) {
                liveEvents.add(event);
                liveCursors.add(journalCursor);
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

    private static ExecutionFence startAcceptedRun(
            InMemoryAgentStore store,
            SessionKey sessionKey,
            RunKey runKey,
            ModelRef model,
            RunBudget budget) {
        store.create(sessionKey, "test", Map.of());
        SessionEntry userEntry = SessionEntry.message(
                "msg-1",
                sessionKey.sessionId(),
                null,
                1L,
                UserMessage.text("Trigger test prompt for compaction and deadline checks"),
                BASE_TIME);
        RunProfile profile = RunProfile.builder("p", model).defaultBudget(budget).build();
        RunProfileSnapshot snapshot = RunProfileSnapshot.fromProfile(
                profile, "1.0", "fp-p", sessionKey);
        ExecutionFence fence = new ExecutionFence("node-a", 1L, BASE_TIME.plusSeconds(60L));
        StoredRun run = new StoredRun(
                runKey,
                RunState.ACCEPTED,
                ExecutionPhase.PREPARE_TURN,
                0L,
                fence,
                userEntry.id(),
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
                BASE_TIME,
                BASE_TIME,
                null);
        RunCheckpoint cp = new RunCheckpoint(
                runKey,
                0L,
                ExecutionPhase.PREPARE_TURN,
                0,
                userEntry.id(),
                null,
                null,
                snapshot,
                TurnSnapshot.initial(0),
                RunAccounting.ZERO,
                OutputProgress.none(),
                PendingQueues.empty());
        store.start(new StartRunCommand(
                sessionKey,
                0L,
                null,
                EntryBatch.single(userEntry),
                run,
                cp,
                "op-" + runKey.runId(),
                "fp-" + runKey.runId(),
                fence,
                List.of()));
        return fence;
    }

    private static ExecutionFence startAcceptedRunWithStartedEvent(
            InMemoryAgentStore store,
            SessionKey sessionKey,
            RunKey runKey,
            ModelRef model,
            RunBudget budget) {
        store.create(sessionKey, "test", Map.of());
        SessionEntry userEntry = SessionEntry.message(
                "msg-1",
                sessionKey.sessionId(),
                null,
                1L,
                UserMessage.text("Trigger test prompt for live EventDelivery checks"),
                BASE_TIME);
        RunProfile profile = RunProfile.builder("p", model).defaultBudget(budget).build();
        RunProfileSnapshot snapshot = RunProfileSnapshot.fromProfile(
                profile, "1.0", "fp-p", sessionKey);
        ExecutionFence fence = new ExecutionFence("node-a", 1L, BASE_TIME.plusSeconds(60L));
        StoredRun run = new StoredRun(
                runKey,
                RunState.ACCEPTED,
                ExecutionPhase.PREPARE_TURN,
                0L,
                fence,
                userEntry.id(),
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
                BASE_TIME,
                BASE_TIME,
                null);
        RunCheckpoint cp = new RunCheckpoint(
                runKey,
                0L,
                ExecutionPhase.PREPARE_TURN,
                0,
                userEntry.id(),
                null,
                null,
                snapshot,
                TurnSnapshot.initial(0),
                RunAccounting.ZERO,
                OutputProgress.none(),
                PendingQueues.empty());
        store.start(new StartRunCommand(
                sessionKey,
                0L,
                null,
                EntryBatch.single(userEntry),
                run,
                cp,
                "op-" + runKey.runId(),
                "fp-" + runKey.runId(),
                fence,
                List.of(new JournalEventDraft("run.started", null, JsonObject.empty()))));
        return fence;
    }

    private static ExecutionFence prepareAtPrepareToolsPhase(
            InMemoryAgentStore store,
            SessionKey sessionKey,
            RunKey runKey,
            ModelRef model,
            AssistantMessage assistantMessage) {
        ExecutionFence fence = startAcceptedRun(
                store, sessionKey, runKey, model, RunBudget.unlimited());
        StoredRun currentRun = store.findRun(runKey).orElseThrow();
        String tip = store.readActive(sessionKey).session().tipEntryId();
        RunCheckpoint callModelCp = new RunCheckpoint(
                runKey,
                currentRun.revision() + 1L,
                ExecutionPhase.CALL_MODEL,
                0,
                tip,
                null,
                null,
                currentRun.profile(),
                TurnSnapshot.initial(0),
                RunAccounting.ZERO,
                OutputProgress.none(),
                PendingQueues.empty());
        currentRun = store.commit(new RunCommit.AdvancePhase(
                runKey,
                currentRun.revision(),
                tip,
                fence,
                ExecutionPhase.CALL_MODEL,
                RunState.RUNNING,
                callModelCp,
                List.of())).run();
        SessionEntry assistantEntry = SessionEntry.message(
                "asst-" + runKey.runId(),
                sessionKey.sessionId(),
                tip,
                2L,
                assistantMessage,
                BASE_TIME);
        RunCheckpoint prepareToolsCp = new RunCheckpoint(
                runKey,
                currentRun.revision() + 1L,
                ExecutionPhase.PREPARE_TOOLS,
                0,
                assistantEntry.id(),
                assistantEntry.id(),
                null,
                currentRun.profile(),
                TurnSnapshot.initial(0),
                RunAccounting.ZERO,
                OutputProgress.none(),
                PendingQueues.empty());
        store.commit(new RunCommit.CommitModelResponse(
                runKey,
                currentRun.revision(),
                tip,
                fence,
                EntryBatch.single(assistantEntry),
                RunState.RUNNING,
                ExecutionPhase.PREPARE_TOOLS,
                prepareToolsCp,
                RunAccounting.ZERO,
                List.of()));
        return fence;
    }

    private static RunExecutionStore conflictOnCommitStore(
            InMemoryAgentStore delegate,
            String sessionId,
            Predicate<RunCommit> shouldConflict) {
        return (RunExecutionStore) Proxy.newProxyInstance(
                RunExecutionStore.class.getClassLoader(),
                new Class<?>[] {RunExecutionStore.class},
                (proxy, method, args) -> {
                    if ("commit".equals(method.getName())
                            && args != null
                            && args.length == 1
                            && args[0] instanceof RunCommit commit
                            && shouldConflict.test(commit)) {
                        throw new SessionConflictException(sessionId, "Simulated CAS conflict");
                    }
                    try {
                        return method.invoke(delegate, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    private static RunEngine.RunHandle toolEndCheckingHandle(
            InMemoryAgentStore store,
            RunKey runKey,
            ToolCatalog catalog,
            AtomicReference<AgentResult<?>> terminal,
            CancellationToken cancellation,
            RunEngine.StopCause stopCause,
            List<AgentEvent.ToolExecutionEnd> liveEnds,
            List<Long> liveEndCursors,
            List<Boolean> durableBeforeEmit) {
        return new RunEngine.RunHandle() {
            @Override
            public RunKey runKey() {
                return runKey;
            }

            @Override
            public CancellationToken cancellation() {
                return cancellation;
            }

            @Override
            public RunEngine.StopCause stopCause() {
                return stopCause;
            }

            @Override
            public void transitionState(RunState target) {
                // Ignored in focused unit test.
            }

            @Override
            public void emit(AgentEvent event) {
                emit(event, null);
            }

            @Override
            public void emit(AgentEvent event, Long journalCursor) {
                if (event instanceof AgentEvent.ToolExecutionEnd end) {
                    boolean present = journalCursor != null
                            && store.readAfter(runKey, 0L, 100).stream()
                                    .anyMatch(je -> "tool.execution_end".equals(je.eventType())
                                            && je.cursor() == journalCursor
                                            && end.toolCallId().equals(
                                                    je.payload().getString("toolCallId")));
                    durableBeforeEmit.add(present);
                    liveEnds.add(end);
                    liveEndCursors.add(journalCursor);
                }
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

    private static RunEngine newRunEngineWithStore(
            InMemoryAgentStore store,
            RunExecutionStore runStore,
            ModelProvider provider) {
        DefaultTokenEstimator estimator = new DefaultTokenEstimator();
        ContextManager contextManager = new ContextManager(estimator);
        ProviderRegistry registry = new ProviderRegistry(List.of(provider));
        RequestPlanner planner = new RequestPlanner(
                registry,
                AttachmentPolicy.withDefaults(),
                estimator,
                contextManager,
                ContextPolicy.defaults(),
                null,
                null,
                List.of(),
                List.of(),
                FallbackModelRouter.defaults(),
                null,
                null);
        return new RunEngine(
                new RunEngine.Dependencies(
                        store,
                        runStore,
                        store,
                        registry,
                        FallbackModelRouter.defaults(),
                        planner,
                        contextManager,
                        noOpCompaction(),
                        ContextPolicy.defaults(),
                        new ToolBatchPreflight(new NetworkntJsonSchemaValidator(), List.of(), List.of()),
                        new ToolBatchExecutor(),
                        new StructuredOutputCoordinator(),
                        List.of(),
                        ApprovalPolicy.defaults(),
                        CostEstimator.none(),
                        new ExecutionAdmissionController(
                                ExecutionAdmissionPolicy.defaults(), OperationalMetrics.noop()),
                        ExecutionTraceBridge.noop(),
                        FIXED_CLOCK,
                        Duration.ofMinutes(5L),
                        8,
                        QueueDrainMode.ONE_AT_A_TIME,
                        QueueDrainMode.ONE_AT_A_TIME),
                null,
                OperationalMetrics.noop());
    }

    private static RunEngine newSimpleRunEngine(
            InMemoryAgentStore store,
            ModelProvider provider,
            ContextPolicy contextPolicy,
            CompactionStrategy compactionStrategy,
            OperationalMetrics metrics) {
        DefaultTokenEstimator estimator = new DefaultTokenEstimator();
        ContextManager contextManager = new ContextManager(estimator);
        ProviderRegistry registry = new ProviderRegistry(List.of(provider));
        RequestPlanner planner = new RequestPlanner(
                registry,
                AttachmentPolicy.withDefaults(),
                estimator,
                contextManager,
                contextPolicy,
                null,
                null,
                List.of(),
                List.of(),
                FallbackModelRouter.defaults(),
                null,
                null);
        return new RunEngine(
                new RunEngine.Dependencies(
                        store,
                        store,
                        store,
                        registry,
                        FallbackModelRouter.defaults(),
                        planner,
                        contextManager,
                        compactionStrategy,
                        contextPolicy,
                        new ToolBatchPreflight(new NetworkntJsonSchemaValidator(), List.of(), List.of()),
                        new ToolBatchExecutor(),
                        new StructuredOutputCoordinator(),
                        List.of(),
                        ApprovalPolicy.defaults(),
                        CostEstimator.none(),
                        new ExecutionAdmissionController(ExecutionAdmissionPolicy.defaults(), metrics),
                        ExecutionTraceBridge.noop(),
                        FIXED_CLOCK,
                        Duration.ofMinutes(5L),
                        8,
                        QueueDrainMode.ONE_AT_A_TIME,
                        QueueDrainMode.ONE_AT_A_TIME),
                null,
                metrics);
    }

    private static CompactionStrategy noOpCompaction() {
        return (tree, policy, req, fixed, current, src, cancel) ->
                CompactionOutcome.skipped("not needed", Usage.ZERO, Duration.ZERO);
    }

    private static ModelProvider neverCalledProvider() {
        return new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                throw new AssertionError("Provider should not be called");
            }
        };
    }

    private static ModelProvider singleTextProvider(
            String text, AtomicReference<Instant> capturedDeadline) {
        return new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                capturedDeadline.set(request.deadline());
                AssistantMessage done = new AssistantMessage(
                        List.of(TextContent.of(text)),
                        ModelApi.MOCK,
                        "mock",
                        request.model().model(),
                        null,
                        new Usage(3L, 2L, 0L, 0L, 0L, 5L),
                        StopReason.STOP,
                        null,
                        BASE_TIME,
                        Duration.ZERO);
                sink.accept(new AssistantMessageEvent.Done(StopReason.STOP, done));
                DefaultEventStream<AssistantMessageEvent, AssistantMessage> stream =
                        new DefaultEventStream<>();
                stream.complete(done);
                return stream;
            }
        };
    }

    private static RunEngine.RunHandle testHandle(
            RunKey runKey,
            ToolCatalog catalog,
            AtomicReference<AgentResult<?>> terminal,
            CancellationToken cancellation,
            RunEngine.StopCause stopCause) {
        return new RunEngine.RunHandle() {
            @Override
            public RunKey runKey() {
                return runKey;
            }

            @Override
            public CancellationToken cancellation() {
                return cancellation;
            }

            @Override
            public RunEngine.StopCause stopCause() {
                return stopCause;
            }

            @Override
            public void transitionState(RunState target) {
                // Ignored in focused unit test.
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

    private static AgentTool toolWithOrigin(String name, ToolOrigin origin) {
        return new AgentTool() {
            @Override
            public ToolDefinition definition() {
                return new ToolDefinition(name, "desc", JsonObject.builder().put("type", "object").build());
            }

            @Override
            public ToolOrigin origin() {
                return origin;
            }

            @Override
            public CompletionStage<ToolResult> execute(
                    ToolCallContext context,
                    JsonObject arguments,
                    CancellationToken cancellation,
                    ToolUpdateSink updates) {
                return CompletableFuture.completedFuture(ToolResult.text("ok"));
            }
        };
    }
}
