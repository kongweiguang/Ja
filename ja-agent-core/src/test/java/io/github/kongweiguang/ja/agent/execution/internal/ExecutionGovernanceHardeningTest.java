/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.execution.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.context.ContextManager;
import io.github.kongweiguang.ja.agent.context.ContextPolicy;
import io.github.kongweiguang.ja.agent.context.DefaultTokenEstimator;
import io.github.kongweiguang.ja.agent.context.ModelSummaryGenerator;
import io.github.kongweiguang.ja.agent.context.SummaryInput;
import io.github.kongweiguang.ja.agent.context.SummaryOutput;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntent;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntentState;
import io.github.kongweiguang.ja.agent.governance.BudgetReservation;
import io.github.kongweiguang.ja.agent.governance.BudgetTracker;
import io.github.kongweiguang.ja.agent.governance.CostEstimator;
import io.github.kongweiguang.ja.agent.governance.CostPolicy;
import io.github.kongweiguang.ja.agent.governance.MoneyAmount;
import io.github.kongweiguang.ja.agent.governance.RunAccounting;
import io.github.kongweiguang.ja.agent.governance.RunBudget;
import io.github.kongweiguang.ja.agent.profile.PlannedRequest;
import io.github.kongweiguang.ja.agent.profile.RequestPlanner;
import io.github.kongweiguang.ja.agent.profile.RunProfile;
import io.github.kongweiguang.ja.agent.profile.RunProfileSnapshot;
import io.github.kongweiguang.ja.agent.profile.TurnPlanningInput;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.TurnContext;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.session.SessionReadView;
import io.github.kongweiguang.ja.agent.store.local.InMemoryAgentStore;
import io.github.kongweiguang.ja.agent.suspension.ApprovalPolicy;
import io.github.kongweiguang.ja.agent.tool.AgentTool;
import io.github.kongweiguang.ja.agent.tool.ReplayPolicy;
import io.github.kongweiguang.ja.agent.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.tool.ToolCatalog;
import io.github.kongweiguang.ja.agent.tool.ToolExecutionPolicy;
import io.github.kongweiguang.ja.agent.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.tool.ToolOrigin;
import io.github.kongweiguang.ja.agent.tool.ToolResult;
import io.github.kongweiguang.ja.agent.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.agent.tool.internal.NetworkntJsonSchemaValidator;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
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
import io.github.kongweiguang.ja.ai.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.spi.ProviderRegistry;
import io.github.kongweiguang.ja.ai.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.stream.CancellationTokenSource;
import io.github.kongweiguang.ja.ai.stream.DefaultEventStream;
import io.github.kongweiguang.ja.ai.stream.EventStream;
import io.github.kongweiguang.ja.ai.stream.ModelEventSink;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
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
