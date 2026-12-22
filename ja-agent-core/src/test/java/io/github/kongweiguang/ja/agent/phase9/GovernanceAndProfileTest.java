/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.phase9;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.AgentSession;
import io.github.kongweiguang.ja.agent.context.ContextManager;
import io.github.kongweiguang.ja.agent.governance.BudgetTracker;
import io.github.kongweiguang.ja.agent.governance.LoopGuardEngine;
import io.github.kongweiguang.ja.agent.profile.RequestPlanner;
import io.github.kongweiguang.ja.agent.profile.TurnPlanningInput;
import io.github.kongweiguang.ja.agent.context.ContextPolicy;
import io.github.kongweiguang.ja.agent.context.DefaultTokenEstimator;
import io.github.kongweiguang.ja.agent.context.PromptSection;
import io.github.kongweiguang.ja.agent.governance.BudgetReservation;
import io.github.kongweiguang.ja.agent.governance.CostEstimator;
import io.github.kongweiguang.ja.agent.governance.LoopGuardDecision;
import io.github.kongweiguang.ja.agent.governance.LoopGuardPolicy;
import io.github.kongweiguang.ja.agent.governance.MoneyAmount;
import io.github.kongweiguang.ja.agent.governance.RunAccounting;
import io.github.kongweiguang.ja.agent.governance.RunBudget;
import io.github.kongweiguang.ja.agent.middleware.ContextContribution;
import io.github.kongweiguang.ja.agent.middleware.ContextContributor;
import io.github.kongweiguang.ja.agent.profile.PlannedRequest;
import io.github.kongweiguang.ja.agent.profile.RunProfile;
import io.github.kongweiguang.ja.agent.profile.RunProfileSnapshot;
import io.github.kongweiguang.ja.agent.profile.TurnPlan;
import io.github.kongweiguang.ja.agent.run.AgentResult;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunOptions;
import io.github.kongweiguang.ja.agent.run.RunRequest;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.run.TurnContext;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.session.SessionReadView;
import io.github.kongweiguang.ja.agent.tool.ToolCatalog;
import io.github.kongweiguang.ja.agent.store.local.InMemoryAgentStore;
import io.github.kongweiguang.ja.ai.media.AttachmentPolicy;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.model.AttachmentLimits;
import io.github.kongweiguang.ja.ai.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.PromptCachePolicy;
import io.github.kongweiguang.ja.ai.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.model.Usage;
import io.github.kongweiguang.ja.ai.spi.ProviderRegistry;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Covers Ja 1.0 governance, profile, planning, and loop-guard gates {@code RT11-RT12, RT17}:
 * monotonic {@link RunProfile} narrowing and fail-fast escalation checks, single-fetch
 * {@link ContextContributor} with stable-prefix vs dynamic-suffix partitioning, pre-output
 * {@code ModelRouter} failover, {@link RunBudget} reserve/settle/{@code BUDGET_EXCEEDED}, and
 * {@link LoopGuardEngine} exempt tools plus warn-then-terminate.
 *
 * @author kongweiguang
 */
class GovernanceAndProfileTest {
    /** RT11: rejects model and tool escalation above frozen {@link RunProfile} ceilings at admission. */
    @Test
    void profileRejectsModelAndToolEscalation() {
        ModelRef allowedModel = ModelRef.mock("allowed-model");
        ModelRef forbiddenModel = ModelRef.mock("forbidden-model");
        RunProfile profile = RunProfile.builder("restricted", allowedModel)
                .allowedTools(Set.of("read_order"))
                .build();
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider();

        try (AgentRuntime runtime = Phase9TestFixtures.runtime(provider)
                .profile(profile)
                .defaultProfile("restricted")
                .tool(Phase9TestFixtures.readOnlyTool("read_order", args -> "ok"))
                .tool(Phase9TestFixtures.readOnlyTool("delete_db", args -> "no"))
                .build()) {
            AgentSession session = runtime.openSession();

            RunRequest<String> modelEscalation = RunRequest.<String>builder()
                    .text("escalate model")
                    .options(RunOptions.builder().model(forbiddenModel).build())
                    .build();
            JaException modelErr = assertThrows(JaException.class, () -> session.start(modelEscalation));
            assertEquals(JaErrorCode.EXECUTION_REJECTED, modelErr.errorCode());

            RunRequest<String> toolEscalation = RunRequest.<String>builder()
                    .text("escalate tool")
                    .options(RunOptions.builder().toolAllowlist(Set.of("delete_db")).build())
                    .build();
            JaException toolErr = assertThrows(JaException.class, () -> session.start(toolEscalation));
            assertEquals(JaErrorCode.EXECUTION_REJECTED, toolErr.errorCode());
        }
    }

    /** RT11: {@link RequestPlanner} fetches contributors once per turn and separates stable prefix from dynamic suffix. */
    @Test
    void requestPlannerFetchesContributorOnceAndPartitionsPrefixSuffix() {
        AtomicInteger contributorCalls = new AtomicInteger();
        ModelRef model = ModelRef.mock("planner-model");
        SessionKey sessionKey = new SessionKey("tenant-a", "user-1", "plan-1");
        RunKey runKey = RunKey.of(sessionKey, "run-1");
        InMemoryAgentStore store = new InMemoryAgentStore();
        store.create(sessionKey, "Plan", Map.of());
        SessionReadView readView = store.readActive(sessionKey);

        RunProfile profile = RunProfile.builder("p1", model)
                .allowedTools(Set.of("alpha", "beta"))
                .build();
        RunProfileSnapshot snapshot = RunProfileSnapshot.fromProfile(
                profile, "1.0", AgentRuntime.profileFingerprint(profile), sessionKey);
        ToolCatalog catalog = new ToolCatalog();
        catalog.register(Phase9TestFixtures.readOnlyTool("beta", args -> "b"));
        catalog.register(Phase9TestFixtures.readOnlyTool("alpha", args -> "a"));
        catalog.register(Phase9TestFixtures.readOnlyTool("secret_admin", args -> "x"));
        catalog.freeze();

        ContextContributor contributor = (ctx, cancel) -> {
            contributorCalls.incrementAndGet();
            return CompletableFuture.completedFuture(List.of(
                    new ContextContribution("policy-rag", "DYNAMIC_FRAGMENT", 10, 50, "tenant-a")));
        };
        RequestPlanner planner = new RequestPlanner(
                new ProviderRegistry(List.of(new Phase9TestFixtures.ScriptedProvider())),
                new AttachmentPolicy(AttachmentLimits.defaults()),
                new DefaultTokenEstimator(),
                new ContextManager(new DefaultTokenEstimator()),
                ContextPolicy.defaults(),
                null,
                (ctx, prof) -> new TurnPlan(
                        model, Set.of(), "TURN_NOTE", ThinkingLevel.OFF, PromptCachePolicy.off()),
                List.of(contributor),
                List.of(),
                null,
                null,
                null);
        TurnContext turnContext = new TurnContext(
                sessionKey, runKey, 0, model, ThinkingLevel.OFF, Usage.ZERO, Usage.ZERO, "p1", null, List.of());

        PlannedRequest first = planner.prepare(new TurnPlanningInput(
                turnContext,
                snapshot,
                readView,
                catalog,
                "STABLE_SYSTEM",
                List.of(new PromptSection("sec-a", 1, "STABLE_SECTION")),
                null,
                null,
                null,
                null,
                null,
                0L,
                CancellationToken.none()));
        assertEquals(1, contributorCalls.get());
        assertTrue(first.request().systemPrompt().contains("STABLE_SYSTEM"));
        assertTrue(first.request().systemPrompt().contains("STABLE_SECTION"));
        assertFalse(first.request().systemPrompt().contains("DYNAMIC_FRAGMENT"));
        assertTrue(first.request().dynamicContextPrompt().contains("DYNAMIC_FRAGMENT"));
        assertTrue(first.request().dynamicContextPrompt().contains("TURN_NOTE"));
        assertEquals(
                List.of("alpha", "beta"),
                first.request().tools().stream().map(ToolDefinition::name).toList());
        assertFalse(first.executableTools().contains("secret_admin"));

        // Compaction replan passing cachedContributions must not re-invoke external contributors.
        PlannedRequest replan = planner.prepare(new TurnPlanningInput(
                turnContext,
                snapshot,
                readView,
                catalog,
                "STABLE_SYSTEM",
                List.of(new PromptSection("sec-a", 1, "STABLE_SECTION")),
                first.contributions(),
                null,
                null,
                null,
                null,
                0L,
                CancellationToken.none()));
        assertEquals(1, contributorCalls.get());
        assertEquals(first.request().dynamicContextPrompt(), replan.request().dynamicContextPrompt());
    }

    /** RT12: {@code ModelRouter} fails over to secondary candidate strictly before visible output is emitted. */
    @Test
    void modelRouterFailsOverBeforeVisibleOutput() throws Exception {
        ModelRef primary = ModelRef.mock("primary-model");
        ModelRef secondary = ModelRef.mock("secondary-model");
        RunProfile profile = RunProfile.builder("routed", primary)
                .addCandidateModel(secondary)
                .build();

        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueError(JaException.rateLimited("429 busy", 429, null))
                .enqueueText("from-secondary");

        try (AgentRuntime runtime = Phase9TestFixtures.runtime(provider)
                .profile(profile)
                .defaultProfile("routed")
                .modelRouter((preferred, candidates) -> List.of(primary, secondary))
                .build()) {
            AgentSession session = runtime.openSession();
            AgentResult<String> result = Phase9TestFixtures.await(session.prompt("route me"));
            assertEquals(RunState.COMPLETED, result.state());
            assertEquals("from-secondary", result.finalMessage().text());
            List<CompletionRequest> recorded = provider.recordedRequests();
            assertEquals(2, recorded.size());
            assertEquals("primary-model", recorded.get(0).model().model());
            assertEquals("secondary-model", recorded.get(1).model().model());
        }
    }

    /** RT12: {@link BudgetTracker} enforces reserve -> settle -> {@code BUDGET_EXCEEDED} and unknown spend. */
    @Test
    void budgetTrackerReserveSettleAndExceeds() {
        Phase9TestFixtures.MutableClock clock =
                new Phase9TestFixtures.MutableClock(Instant.parse("2026-12-22T08:00:00Z"));
        RunBudget budget = RunBudget.builder()
                .maxModelCalls(2)
                .maxTotalTokens(100L)
                .maxCost(new MoneyAmount(new BigDecimal("1.00"), "USD"))
                .build();
        CostEstimator estimator = (model, usage) ->
                Optional.of(new MoneyAmount(new BigDecimal("0.60"), "USD"));
        BudgetTracker tracker = new BudgetTracker(
                budget, RunAccounting.ZERO, estimator, clock, clock.instant());

        ModelRef m1 = ModelRef.mock("m1");
        BudgetReservation r1 = tracker.reserveModel(m1, 30L, 10L);
        RunAccounting afterSettle = tracker.settle(
                r1, m1, new Usage(25L, 10L, 0L, 0L, 0L, 35L), 1, 0);
        assertEquals(1, afterSettle.modelCalls());
        assertEquals(35L, afterSettle.consumedUsage().totalTokens());
        assertEquals(0, new BigDecimal("0.60").compareTo(afterSettle.estimatedCost().amount()));

        // Oversized token reservation fails atomically with BUDGET_EXCEEDED without mutating state.
        JaException tooBig = assertThrows(JaException.class, () -> tracker.reserveModel(m1, 80L, 0L));
        assertEquals(JaErrorCode.BUDGET_EXCEEDED, tooBig.errorCode());

        // Strict pre-call cost projection rejects a second 0.60 USD call (0.60 + 0.60 > 1.00 USD).
        JaException overCost = assertThrows(JaException.class, () -> tracker.reserveModel(m1, 20L, 10L));
        assertEquals(JaErrorCode.BUDGET_EXCEEDED, overCost.errorCode());

        // Unknown usage is flagged explicitly instead of silently recorded as zero.
        RunBudget widerBudget = RunBudget.builder()
                .maxModelCalls(2)
                .maxTotalTokens(100L)
                .maxCost(new MoneyAmount(new BigDecimal("2.00"), "USD"))
                .build();
        BudgetTracker unknownTracker = new BudgetTracker(
                widerBudget, RunAccounting.ZERO, estimator, clock, clock.instant());
        BudgetReservation r2 = unknownTracker.reserveModel(m1, 20L, 10L);
        RunAccounting afterUnknown = unknownTracker.markUnknown(r2);
        assertTrue(afterUnknown.unknownUsagePresent());
    }

    /** RT17: exempt wait tools bypass loop guard while repeated identical calls warn then terminate. */
    @Test
    void loopGuardExemptsWaitToolsAndWarnsThenTerminates() {
        LoopGuardPolicy policy = new LoopGuardPolicy(
                true, 8, 2, 2, Set.of("ask_user", "wait_subtasks"));
        LoopGuardEngine engine = new LoopGuardEngine(policy);

        // Legitimate wait tools never trip loop guard even when called repeatedly.
        for (int index = 0; index < 5; index++) {
            assertInstanceOf(
                    LoopGuardDecision.Continue.class,
                    engine.recordCall("ask_user", JsonObject.empty(), false));
            assertInstanceOf(
                    LoopGuardDecision.Continue.class,
                    engine.recordCall("wait_subtasks", JsonObject.empty(), false));
        }

        // Key reordering still matches canonical JSON signature -> warn at threshold, terminate next.
        JsonObject argsA = JsonObject.builder().put("b", 1).put("a", "x").build();
        JsonObject argsB = JsonObject.builder().put("a", "x").put("b", 1).build();
        assertInstanceOf(LoopGuardDecision.Continue.class, engine.recordCall("search", argsA, false));
        assertInstanceOf(
                LoopGuardDecision.WarnAndSelfCorrect.class,
                engine.recordCall("search", argsB, false));
        assertInstanceOf(
                LoopGuardDecision.Terminate.class,
                engine.recordCall("search", argsA, false));
    }
}
