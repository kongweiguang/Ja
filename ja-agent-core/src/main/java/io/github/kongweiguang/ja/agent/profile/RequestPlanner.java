/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.profile;

import io.github.kongweiguang.ja.agent.context.ContextManager;
import io.github.kongweiguang.ja.agent.context.ContextPolicy;
import io.github.kongweiguang.ja.agent.context.ContextUsage;
import io.github.kongweiguang.ja.agent.context.PromptSection;
import io.github.kongweiguang.ja.agent.context.TokenEstimator;
import io.github.kongweiguang.ja.agent.governance.BudgetReservation;
import io.github.kongweiguang.ja.agent.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.middleware.ContextContribution;
import io.github.kongweiguang.ja.agent.middleware.ContextContributor;
import io.github.kongweiguang.ja.agent.middleware.TurnPlanner;
import io.github.kongweiguang.ja.agent.output.StructuredOutputJson;
import io.github.kongweiguang.ja.agent.run.TurnContext;
import io.github.kongweiguang.ja.agent.session.attachment.AttachmentResolver;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.tool.AgentTool;
import io.github.kongweiguang.ja.ai.media.AttachmentPolicy;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.model.Message;
import io.github.kongweiguang.ja.ai.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.PromptCachePolicy;
import io.github.kongweiguang.ja.ai.model.ToolChoice;
import io.github.kongweiguang.ja.ai.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.spi.FallbackModelRouter;
import io.github.kongweiguang.ja.ai.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.spi.ModelRouter;
import io.github.kongweiguang.ja.ai.spi.ProviderRegistry;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Single authoritative planner that converts a turn's frozen {@link RunProfileSnapshot},
 * active-path {@link io.github.kongweiguang.ja.agent.session.SessionReadView}, and tool
 * catalog into one validated, metered, fingerprinted, and cache-partitioned {@link PlannedRequest}.
 *
 * <p>Permission narrowing always takes precedence over prompt-cache stability: any model or tool
 * escalation returned by a {@link TurnPlanner} or {@link ModelRouter} fails fast with
 * {@link JaException#executionRejected(String)}. External {@link ContextContributor}s run at most
 * once per turn and are reused across compaction replans via
 * {@link TurnPlanningInput#cachedContributions()}.
 *
 * @author kongweiguang
 */
public final class RequestPlanner {
    private static final Duration DEFAULT_CONTRIBUTOR_TIMEOUT = Duration.ofSeconds(5L);

    private final ProviderRegistry providerRegistry;
    private final AttachmentPolicy attachmentPolicy;
    private final TokenEstimator tokenEstimator;
    private final ContextManager contextManager;
    private final ContextPolicy contextPolicy;
    private final Function<SessionKey, AttachmentResolver> attachmentResolverFactory;
    private final TurnPlanner turnPlanner;
    private final List<ContextContributor> contributors;
    private final Supplier<List<ContextContributor>> contributorsSupplier;
    private final List<AgentMiddleware> middlewares;
    private final ModelRouter modelRouter;
    private final BudgetReserver budgetReserver;
    private final Duration contributorTimeout;

    /**
     * Constructs an immutable planner with a tenant-scoped attachment resolver factory so every
     * materialized reference is partitioned by {@link TurnContext#sessionKey()}.
     *
     * @param providerRegistry provider registry used to resolve capabilities for the selected model
     * @param attachmentPolicy attachment modality, MIME, count, and byte policy
     * @param tokenEstimator token estimator enforcing contributor caps and schema token estimates
     * @param contextManager per-session context accounting and fingerprinting coordinator
     * @param contextPolicy active context window and threshold policy
     * @param attachmentResolverFactory optional factory resolving persisted attachments per session
     * @param turnPlanner optional per-turn narrowing policy hook
     * @param contributors optional external dynamic context contributors
     * @param middlewares optional middleware chain invoked only for {@code transformContext}
     * @param modelRouter optional model router ordering candidate models; defaults to {@link FallbackModelRouter#defaults()}
     * @param budgetReserver optional atomic pre-dispatch budget reserver
     * @param contributorTimeout per-contributor timeout; defaults to five seconds when null
     */
    public RequestPlanner(
            ProviderRegistry providerRegistry,
            AttachmentPolicy attachmentPolicy,
            TokenEstimator tokenEstimator,
            ContextManager contextManager,
            ContextPolicy contextPolicy,
            Function<SessionKey, AttachmentResolver> attachmentResolverFactory,
            TurnPlanner turnPlanner,
            List<ContextContributor> contributors,
            List<AgentMiddleware> middlewares,
            ModelRouter modelRouter,
            BudgetReserver budgetReserver,
            Duration contributorTimeout) {
        this(
                providerRegistry,
                attachmentPolicy,
                tokenEstimator,
                contextManager,
                contextPolicy,
                attachmentResolverFactory,
                turnPlanner,
                contributors == null ? List.of() : List.copyOf(contributors),
                null,
                middlewares,
                modelRouter,
                budgetReserver,
                contributorTimeout);
    }

    /** Creates a planner that pulls dynamic context contributors from a live supplier per turn. */
    public RequestPlanner(
            ProviderRegistry providerRegistry,
            AttachmentPolicy attachmentPolicy,
            TokenEstimator tokenEstimator,
            ContextManager contextManager,
            ContextPolicy contextPolicy,
            Function<SessionKey, AttachmentResolver> attachmentResolverFactory,
            TurnPlanner turnPlanner,
            Supplier<List<ContextContributor>> contributorsSupplier,
            List<AgentMiddleware> middlewares,
            ModelRouter modelRouter,
            BudgetReserver budgetReserver,
            Duration contributorTimeout) {
        this(
                providerRegistry,
                attachmentPolicy,
                tokenEstimator,
                contextManager,
                contextPolicy,
                attachmentResolverFactory,
                turnPlanner,
                List.of(),
                Objects.requireNonNull(contributorsSupplier, "contributorsSupplier"),
                middlewares,
                modelRouter,
                budgetReserver,
                contributorTimeout);
    }

    private RequestPlanner(
            ProviderRegistry providerRegistry,
            AttachmentPolicy attachmentPolicy,
            TokenEstimator tokenEstimator,
            ContextManager contextManager,
            ContextPolicy contextPolicy,
            Function<SessionKey, AttachmentResolver> attachmentResolverFactory,
            TurnPlanner turnPlanner,
            List<ContextContributor> contributors,
            Supplier<List<ContextContributor>> contributorsSupplier,
            List<AgentMiddleware> middlewares,
            ModelRouter modelRouter,
            BudgetReserver budgetReserver,
            Duration contributorTimeout) {
        this.providerRegistry = Objects.requireNonNull(providerRegistry, "providerRegistry");
        this.attachmentPolicy = Objects.requireNonNull(attachmentPolicy, "attachmentPolicy");
        this.tokenEstimator = Objects.requireNonNull(tokenEstimator, "tokenEstimator");
        this.contextManager = Objects.requireNonNull(contextManager, "contextManager");
        this.contextPolicy = Objects.requireNonNull(contextPolicy, "contextPolicy");
        this.attachmentResolverFactory = attachmentResolverFactory;
        this.turnPlanner = turnPlanner;
        this.contributors = contributors;
        this.contributorsSupplier = contributorsSupplier;
        this.middlewares = sortMiddlewares(middlewares);
        this.modelRouter = modelRouter == null ? FallbackModelRouter.defaults() : modelRouter;
        this.budgetReserver = budgetReserver;
        this.contributorTimeout = validateTimeout(contributorTimeout);
    }

    /** Creates a fluent builder for configuring a {@link RequestPlanner}. */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Collects, sorts descending by priority, and token-caps dynamic context contributions once
     * for a turn while honoring cooperative cancellation and {@code contributorTimeout}.
     *
     * @param turnContext active turn context supplied to each contributor
     * @param cancellation cooperative cancellation token; null normalizes to {@link CancellationToken#none()}
     * @return immutable priority-ordered list of token-bounded contributions
     */
    public List<ContextContribution> collectContributions(
            TurnContext turnContext, CancellationToken cancellation) {
        return collectContributions(turnContext, cancellation, null);
    }

    /**
     * Collects contributions using an optional turn-frozen contributor snapshot so tools, prompt
     * sections, and contributors derive from a single atomic extension view.
     */
    public List<ContextContribution> collectContributions(
            TurnContext turnContext,
            CancellationToken cancellation,
            List<ContextContributor> overrideContributors) {
        Objects.requireNonNull(turnContext, "turnContext");
        CancellationToken token = cancellation == null ? CancellationToken.none() : cancellation;
        token.throwIfCancelled();
        List<ContextContributor> activeContributors;
        if (overrideContributors != null) {
            activeContributors = List.copyOf(overrideContributors);
        } else if (contributorsSupplier != null) {
            activeContributors = List.copyOf(Objects.requireNonNull(contributorsSupplier.get(), "contributors"));
        } else {
            activeContributors = contributors;
        }
        if (activeContributors.isEmpty()) {
            return List.of();
        }
        List<ContextContribution> collected = new ArrayList<>();
        for (ContextContributor contributor : activeContributors) {
            token.throwIfCancelled();
            List<ContextContribution> batch = invokeContributor(contributor, turnContext, token);
            for (ContextContribution contribution : batch) {
                collected.add(Objects.requireNonNull(contribution, "context contribution"));
            }
        }
        return normalizeContributions(collected);
    }

    /**
     * Runs the complete monotonic request planning pipeline for one turn.
     *
     * <p>When {@link TurnPlanningInput#cachedContributions()} is non-null, cached contributions are
     * reused verbatim so compaction replans never re-invoke external contributors.
     *
     * @param input immutable per-turn planning input
     * @return validated, metered, fingerprinted, and optionally budget-reserved request plan
     */
    public PlannedRequest prepare(TurnPlanningInput input) {
        return prepare(input, null, null);
    }

    /**
     * Runs request planning against an optional per-session {@link ContextManager} override and
     * optional turn-frozen contributor snapshot, preventing cross-tenant anchor/calibration leakage.
     */
    public PlannedRequest prepare(
            TurnPlanningInput input,
            ContextManager sessionContextManager,
            List<ContextContributor> overrideContributors) {
        Objects.requireNonNull(input, "input");
        ContextManager effectiveContextManager =
                sessionContextManager != null ? sessionContextManager : this.contextManager;
        CancellationToken cancellation = input.cancellation();
        cancellation.throwIfCancelled();

        TurnContext turnContext = input.turnContext();
        RunProfileSnapshot profile = input.profile();
        // A frozen per-run policy overrides the planner default for every measurement and
        // reservation in this invocation; legacy null snapshots retain the runtime default.
        ContextPolicy contextPolicy = profile.contextPolicy() != null
                ? profile.contextPolicy()
                : this.contextPolicy;
        TurnPlan turnPlan = resolveTurnPlan(turnContext, profile);
        ModelRef effectiveModel = selectEffectiveModel(turnPlan, profile);

        List<ToolDefinition> visibleTools = filterAndSortTools(input, profile, turnPlan);
        Set<String> executableTools = extractToolNames(visibleTools);

        List<ContextContribution> contributions = input.cachedContributions() != null
                ? normalizeContributions(input.cachedContributions())
                : collectContributions(turnContext, cancellation, overrideContributors);
        cancellation.throwIfCancelled();

        String stableSystemPrompt = formatStableSystemPrompt(
                input.baseSystemPrompt(), input.promptSections());
        String dynamicContextPrompt = formatDynamicContextPrompt(
                contributions, turnPlan.turnInstruction());

        TurnContext effectiveTurnContext = alignTurnContext(turnContext, effectiveModel, turnPlan);
        AttachmentResolver resolver = attachmentResolverFactory == null
                ? null
                : attachmentResolverFactory.apply(turnContext.sessionKey());
        List<Message> projected = ContextManager.project(input.readView(), resolver);
        for (AgentMiddleware middleware : middlewares) {
            projected = List.copyOf(Objects.requireNonNull(
                    middleware.transformContext(effectiveTurnContext, projected),
                    "transformContext result"));
        }
        cancellation.throwIfCancelled();

        ModelProvider provider = providerRegistry.resolve(effectiveModel);
        ModelCapabilities capabilities = provider.capabilities(effectiveModel)
                .intersect(effectiveModel.capabilities());
        ToolChoice effectiveToolChoice = input.toolChoice() == null
                ? ToolChoice.auto()
                : input.toolChoice();
        validateCapabilities(effectiveModel, capabilities, visibleTools, executableTools, effectiveToolChoice);
        attachmentPolicy.validate(projected, capabilities);

        long responseSchemaTokens = resolveResponseSchemaTokens(input);
        // Prompt sections are already rendered into stableSystemPrompt; pass List.of() here so
        // token accounting and request fingerprinting never double-count section text.
        ContextUsage usage = effectiveContextManager.measure(
                input.readView(),
                contextPolicy,
                effectiveModel,
                stableSystemPrompt,
                dynamicContextPrompt,
                List.of(),
                visibleTools,
                input.responseFormat(),
                responseSchemaTokens,
                projected);
        effectiveContextManager.assertFixedOverheadWithinBudget(usage, contextPolicy);

        String fingerprint = ContextManager.requestFingerprint(
                stableSystemPrompt,
                dynamicContextPrompt,
                List.of(),
                visibleTools,
                input.responseFormat(),
                responseSchemaTokens);

        BudgetReservation reservation = reserveBudget(input, effectiveModel, usage, contextPolicy);
        PromptCachePolicy effectiveCachePolicy = scopeCachePolicy(turnPlan.cachePolicy(), profile);

        CompletionRequest request = CompletionRequest.builder()
                .model(effectiveModel)
                .systemPrompt(stableSystemPrompt)
                .dynamicContextPrompt(dynamicContextPrompt)
                .messages(projected)
                .tools(visibleTools)
                .thinkingLevel(turnPlan.thinkingLevel())
                .temperature(input.temperature())
                .maxTokens(input.maxTokens())
                .responseFormat(input.responseFormat())
                .toolChoice(effectiveToolChoice)
                .cachePolicy(effectiveCachePolicy)
                .metadata("sessionId", turnContext.sessionId())
                .metadata("runId", turnContext.runId())
                .metadata("tenantId", turnContext.sessionKey().tenantId())
                .metadata("turnIndex", turnContext.turnIndex())
                .metadata("profileId", profile.profileId())
                .metadata("requestFingerprint", fingerprint)
                .build();

        return new PlannedRequest(
                request,
                capabilities,
                executableTools,
                usage,
                fingerprint,
                reservation,
                contributions);
    }

    /**
     * Resolves the per-turn plan and rejects any attempt to escalate beyond the frozen profile's
     * model candidates or tool allowlist.
     */
    private TurnPlan resolveTurnPlan(TurnContext turnContext, RunProfileSnapshot profile) {
        if (turnPlanner == null) {
            return new TurnPlan(
                    profile.defaultModel(),
                    Set.of(),
                    null,
                    profile.thinkingLevel(),
                    profile.cachePolicy());
        }
        TurnPlan plan = Objects.requireNonNull(
                turnPlanner.plan(turnContext, profile), "turnPlanner.plan result");
        if (!profile.isModelAllowed(plan.selectedModel())) {
            throw JaException.executionRejected(
                    "TurnPlan selected model '"
                            + ContextManager.modelKey(plan.selectedModel())
                            + "' is outside run profile '"
                            + profile.profileId()
                            + "' candidateModels");
        }
        if (!plan.visibleTools().isEmpty()) {
            for (String toolName : plan.visibleTools()) {
                if (!profile.toolScope().permits(toolName)) {
                    throw JaException.executionRejected(
                            "TurnPlan visible tool '"
                                    + toolName
                                    + "' escalates beyond run profile '"
                                    + profile.profileId()
                                    + "' allowedTools");
                }
            }
        }
        return plan;
    }

    /** Applies the configured model router while keeping the chosen model within profile bounds. */
    private ModelRef selectEffectiveModel(TurnPlan turnPlan, RunProfileSnapshot profile) {
        List<ModelRef> routed = modelRouter.selectCandidates(
                turnPlan.selectedModel(), profile.candidateModels());
        if (routed == null || routed.isEmpty()) {
            throw JaException.executionRejected(
                    "ModelRouter returned no candidate models for run profile '"
                            + profile.profileId()
                            + "'");
        }
        ModelRef selected = Objects.requireNonNull(routed.getFirst(), "selected model");
        if (!profile.isModelAllowed(selected)) {
            throw JaException.executionRejected(
                    "ModelRouter selected model '"
                            + ContextManager.modelKey(selected)
                            + "' is outside run profile '"
                            + profile.profileId()
                            + "' candidateModels");
        }
        return selected;
    }

    /**
     * Intersects catalog tools with profile (authoritative name and {@code ToolOrigin}) and turn
     * limits, projecting to {@link ToolDefinition} only after authorization succeeds.
     */
    private static List<ToolDefinition> filterAndSortTools(
            TurnPlanningInput input, RunProfileSnapshot profile, TurnPlan turnPlan) {
        List<ToolDefinition> filtered = new ArrayList<>();
        for (AgentTool tool : input.toolCatalog().tools()) {
            String name = tool.definition().name();
            if (profile.permits(tool) && turnPlan.isToolVisible(name)) {
                filtered.add(tool.definition());
            }
        }
        filtered.sort(Comparator.comparing(ToolDefinition::name));
        return List.copyOf(filtered);
    }

    /** Extracts an immutable ordered set of tool names from sorted tool definitions. */
    private static Set<String> extractToolNames(List<ToolDefinition> tools) {
        LinkedHashSet<String> names = new LinkedHashSet<>(tools.size());
        for (ToolDefinition tool : tools) {
            names.add(tool.name());
        }
        return Collections.unmodifiableSet(names);
    }

    /** Validates tool-calling and tool-choice compatibility against intersected model capabilities. */
    private static void validateCapabilities(
            ModelRef model,
            ModelCapabilities capabilities,
            List<ToolDefinition> visibleTools,
            Set<String> executableTools,
            ToolChoice toolChoice) {
        if (!visibleTools.isEmpty() && !capabilities.tools()) {
            throw JaException.executionRejected(
                    "Model '" + ContextManager.modelKey(model) + "' does not support tool calling");
        }
        if (toolChoice instanceof ToolChoice.Named named) {
            if (!capabilities.namedToolChoice()) {
                throw JaException.executionRejected(
                        "Model '"
                                + ContextManager.modelKey(model)
                                + "' does not support named toolChoice '"
                                + named.name()
                                + "'");
            }
            if (!executableTools.contains(named.name())) {
                throw JaException.executionRejected(
                        "toolChoice references unavailable or unauthorized tool '" + named.name() + "'");
            }
        }
    }

    /**
     * Invokes one contributor on a virtual thread so even synchronously blocking JDBC contributors
     * are strictly bounded by {@code contributorTimeout} and cooperative {@link CancellationToken}.
     */
    private List<ContextContribution> invokeContributor(
            ContextContributor contributor, TurnContext turnContext, CancellationToken token) {
        CompletableFuture<List<ContextContribution>> future = new CompletableFuture<>();
        AtomicReference<Thread> workerRef = new AtomicReference<>();
        AtomicReference<CompletionStage<List<ContextContribution>>> stageRef = new AtomicReference<>();
        AutoCloseable registration = token.onCancel(() -> {
            cancelStage(stageRef.get());
            future.cancel(true);
            Thread worker = workerRef.get();
            if (worker != null) {
                worker.interrupt();
            }
        });
        Thread worker = Thread.ofVirtual()
                .name("ja-context-contributor")
                .start(() -> {
                    if (token.isCancelled() || future.isDone()) {
                        return;
                    }
                    try {
                        CompletionStage<List<ContextContribution>> stage =
                                contributor.contribute(turnContext, token);
                        if (stage == null) {
                            future.complete(List.of());
                            return;
                        }
                        stageRef.set(stage);
                        if (token.isCancelled() || future.isDone()) {
                            cancelStage(stage);
                            return;
                        }
                        stage.whenComplete((result, error) -> {
                            if (error != null) {
                                future.completeExceptionally(error);
                            } else {
                                future.complete(result == null ? List.of() : result);
                            }
                        });
                    } catch (Throwable error) {
                        future.completeExceptionally(error);
                    }
                });
        workerRef.set(worker);
        if (token.isCancelled()) {
            cancelStage(stageRef.get());
            future.cancel(true);
            worker.interrupt();
        }
        try {
            List<ContextContribution> result =
                    future.get(contributorTimeout.toMillis(), TimeUnit.MILLISECONDS);
            token.throwIfCancelled();
            return result == null ? List.of() : result;
        } catch (CancellationException error) {
            cancelStage(stageRef.get());
            worker.interrupt();
            String reason = token.reason();
            throw JaException.cancelled(reason == null ? "Context contribution cancelled" : reason, error);
        } catch (TimeoutException error) {
            cancelStage(stageRef.get());
            future.cancel(true);
            worker.interrupt();
            token.throwIfCancelled();
            throw JaException.networkTimeout(
                    "Context contributor timed out after " + contributorTimeout, error);
        } catch (InterruptedException error) {
            cancelStage(stageRef.get());
            future.cancel(true);
            worker.interrupt();
            Thread.currentThread().interrupt();
            throw JaException.cancelled("Interrupted while collecting context contributions", error);
        } catch (ExecutionException error) {
            Throwable cause = error.getCause();
            if (cause instanceof JaException jaError) {
                throw jaError;
            }
            if (token.isCancelled()) {
                String reason = token.reason();
                throw JaException.cancelled(
                        reason == null ? "Context contribution cancelled" : reason, cause);
            }
            throw JaException.internalError(
                    "Context contributor failed", cause == null ? error : cause);
        } finally {
            closeQuietly(registration);
        }
    }

    /** Best-effort cancellation for an underlying async contributor stage. */
    private static void cancelStage(CompletionStage<?> stage) {
        if (stage == null) {
            return;
        }
        try {
            stage.toCompletableFuture().cancel(true);
        } catch (RuntimeException ignored) {
            // Non-CompletableFuture stage cancellation is optional.
        }
    }

    /** Sorts contributions descending by priority and caps each payload via {@link TokenEstimator}. */
    private List<ContextContribution> normalizeContributions(List<ContextContribution> raw) {
        if (raw.isEmpty()) {
            return List.of();
        }
        List<ContextContribution> sorted = new ArrayList<>(raw);
        sorted.sort(Comparator.comparingInt(ContextContribution::priority).reversed());
        List<ContextContribution> bounded = new ArrayList<>(sorted.size());
        for (ContextContribution contribution : sorted) {
            bounded.add(enforceTokenCap(contribution));
        }
        return List.copyOf(bounded);
    }

    /**
     * Truncates a contribution on Unicode code-point boundaries so it never exceeds
     * {@link ContextContribution#maxTokens()} under the configured estimator.
     */
    private ContextContribution enforceTokenCap(ContextContribution contribution) {
        String content = contribution.content();
        int maxTokens = contribution.maxTokens();
        if (content.isEmpty()) {
            return contribution;
        }
        if (maxTokens == 0) {
            return new ContextContribution(
                    contribution.source(), "", contribution.priority(), 0, contribution.scope());
        }
        if (tokenEstimator.estimateText(content) <= maxTokens) {
            return contribution;
        }
        int totalCodePoints = content.codePointCount(0, content.length());
        int low = 0;
        int high = totalCodePoints;
        while (low < high) {
            int mid = (low + high + 1) >>> 1;
            int endIndex = content.offsetByCodePoints(0, mid);
            String candidate = content.substring(0, endIndex);
            if (tokenEstimator.estimateText(candidate) <= maxTokens) {
                low = mid;
            } else {
                high = mid - 1;
            }
        }
        String capped = content.substring(0, content.offsetByCodePoints(0, low));
        return new ContextContribution(
                contribution.source(),
                capped,
                contribution.priority(),
                maxTokens,
                contribution.scope());
    }

    /** Formats the cache-stable system prompt from the base prompt and sorted prompt sections. */
    private static String formatStableSystemPrompt(
            String baseSystemPrompt, List<PromptSection> promptSections) {
        StringBuilder builder = new StringBuilder();
        if (baseSystemPrompt != null && !baseSystemPrompt.isBlank()) {
            builder.append(baseSystemPrompt);
        }
        if (!promptSections.isEmpty()) {
            List<PromptSection> sorted = new ArrayList<>(promptSections);
            sorted.sort(Comparator.comparingInt(PromptSection::order)
                    .thenComparing(PromptSection::name));
            for (PromptSection section : sorted) {
                if (section.content().isBlank()) {
                    continue;
                }
                if (!builder.isEmpty()) {
                    builder.append("\n\n");
                }
                builder.append("## ").append(section.name()).append('\n').append(section.content());
            }
        }
        return builder.isEmpty() ? null : builder.toString();
    }

    /** Formats volatile contributions and the per-turn instruction into the dynamic suffix. */
    private static String formatDynamicContextPrompt(
            List<ContextContribution> contributions, String turnInstruction) {
        StringBuilder builder = new StringBuilder();
        for (ContextContribution contribution : contributions) {
            if (contribution.content().isBlank()) {
                continue;
            }
            if (!builder.isEmpty()) {
                builder.append("\n\n");
            }
            builder.append("[Context: ").append(contribution.source());
            if (contribution.scope() != null && !contribution.scope().isBlank()) {
                builder.append(" (").append(contribution.scope().strip()).append(')');
            }
            builder.append("]\n").append(contribution.content());
        }
        if (turnInstruction != null && !turnInstruction.isBlank()) {
            if (!builder.isEmpty()) {
                builder.append("\n\n");
            }
            builder.append(turnInstruction);
        }
        return builder.isEmpty() ? null : builder.toString();
    }

    /** Returns a turn context reflecting the narrowed model and thinking level when they changed. */
    private static TurnContext alignTurnContext(
            TurnContext turnContext, ModelRef effectiveModel, TurnPlan turnPlan) {
        if (turnContext.model().equals(effectiveModel)
                && turnContext.thinkingLevel() == turnPlan.thinkingLevel()) {
            return turnContext;
        }
        return new TurnContext(
                turnContext.sessionKey(),
                turnContext.runKey(),
                turnContext.turnIndex(),
                effectiveModel,
                turnPlan.thinkingLevel(),
                turnContext.turnUsage(),
                turnContext.totalUsage(),
                turnContext.profileId(),
                turnContext.assistantMessage(),
                turnContext.toolResults());
    }

    /** Resolves schema token overhead from explicit input or estimates it from canonical JSON Schema. */
    private long resolveResponseSchemaTokens(TurnPlanningInput input) {
        if (input.outputSchemaTokens() > 0L) {
            return input.outputSchemaTokens();
        }
        if (input.responseFormat() == null) {
            return 0L;
        }
        return tokenEstimator.estimateText(StructuredOutputJson.canonical(input.responseFormat().schema()));
    }

    /** Reserves model budget capacity using the concrete routed model when configured. */
    private BudgetReservation reserveBudget(
            TurnPlanningInput input,
            ModelRef effectiveModel,
            ContextUsage usage,
            ContextPolicy contextPolicy) {
        if (budgetReserver == null) {
            return null;
        }
        long estimatedOutputTokens = input.maxTokens() != null
                ? input.maxTokens()
                : contextPolicy.budget().outputReserveTokens();
        return budgetReserver.reserveModel(
                effectiveModel, usage.effectiveInputTokens(), estimatedOutputTokens);
    }

    /** Assigns a tenant-scoped cache key when caching is enabled without an explicit key. */
    private static PromptCachePolicy scopeCachePolicy(
            PromptCachePolicy policy, RunProfileSnapshot profile) {
        if (!policy.isEnabled() || policy.cacheKey() != null) {
            return policy;
        }
        String tenantScopedKey = profile.sessionKey().tenantId() + ":" + profile.profileId();
        return new PromptCachePolicy(
                policy.mode(),
                tenantScopedKey,
                policy.retention(),
                policy.cacheSystemPrompt(),
                policy.cacheTools(),
                policy.cacheHistoryBreakpoint());
    }

    /** Stably orders middleware instances by ascending {@link AgentMiddleware#order()}. */
    private static List<AgentMiddleware> sortMiddlewares(List<AgentMiddleware> middlewares) {
        if (middlewares == null || middlewares.isEmpty()) {
            return List.of();
        }
        List<AgentMiddleware> sorted = new ArrayList<>(middlewares);
        sorted.sort(Comparator.comparingInt(AgentMiddleware::order));
        return List.copyOf(sorted);
    }

    /** Validates and normalizes the per-contributor timeout duration. */
    private static Duration validateTimeout(Duration timeout) {
        if (timeout == null) {
            return DEFAULT_CONTRIBUTOR_TIMEOUT;
        }
        if (timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("contributorTimeout must be positive");
        }
        return timeout;
    }

    /** Closes cancellation registrations without masking the contributor outcome. */
    private static void closeQuietly(AutoCloseable handle) {
        if (handle == null) {
            return;
        }
        try {
            handle.close();
        } catch (Exception ignored) {
            // Cleanup failure must not mask the original planning result or cancellation.
        }
    }

    /**
     * Fluent builder for assembling an immutable {@link RequestPlanner}.
     *
     * @author kongweiguang
     */
    public static final class Builder {
        private ProviderRegistry providerRegistry;
        private AttachmentPolicy attachmentPolicy = AttachmentPolicy.withDefaults();
        private TokenEstimator tokenEstimator;
        private ContextManager contextManager;
        private ContextPolicy contextPolicy = ContextPolicy.defaults();
        private AttachmentResolver attachmentResolver;
        private TurnPlanner turnPlanner;
        private final List<ContextContributor> contributors = new ArrayList<>();
        private final List<AgentMiddleware> middlewares = new ArrayList<>();
        private ModelRouter modelRouter = FallbackModelRouter.defaults();
        private BudgetReserver budgetReserver;
        private Duration contributorTimeout = DEFAULT_CONTRIBUTOR_TIMEOUT;

        /** Creates an empty builder with conservative default policies. */
        public Builder() {
        }

        /** Sets the required provider registry for capability resolution. */
        public Builder providerRegistry(ProviderRegistry value) {
            providerRegistry = value;
            return this;
        }

        /** Sets the attachment validation policy; defaults to framework defaults. */
        public Builder attachmentPolicy(AttachmentPolicy value) {
            attachmentPolicy = Objects.requireNonNull(value, "attachmentPolicy");
            return this;
        }

        /** Sets the required token estimator. */
        public Builder tokenEstimator(TokenEstimator value) {
            tokenEstimator = value;
            return this;
        }

        /** Sets the required per-session context manager. */
        public Builder contextManager(ContextManager value) {
            contextManager = value;
            return this;
        }

        /** Sets the active context policy; defaults to {@link ContextPolicy#defaults()}. */
        public Builder contextPolicy(ContextPolicy value) {
            contextPolicy = Objects.requireNonNull(value, "contextPolicy");
            return this;
        }

        /** Sets the optional attachment resolver for historical references. */
        public Builder attachmentResolver(AttachmentResolver value) {
            attachmentResolver = value;
            return this;
        }

        /** Sets the optional per-turn narrowing planner. */
        public Builder turnPlanner(TurnPlanner value) {
            turnPlanner = value;
            return this;
        }

        /** Registers one dynamic context contributor. */
        public Builder addContributor(ContextContributor value) {
            contributors.add(Objects.requireNonNull(value, "contributor"));
            return this;
        }

        /** Registers all dynamic context contributors in order. */
        public Builder contributors(List<ContextContributor> values) {
            contributors.clear();
            if (values != null) {
                for (ContextContributor contributor : values) {
                    contributors.add(Objects.requireNonNull(contributor, "contributor"));
                }
            }
            return this;
        }

        /** Registers one middleware participating in {@code transformContext}. */
        public Builder addMiddleware(AgentMiddleware value) {
            middlewares.add(Objects.requireNonNull(value, "middleware"));
            return this;
        }

        /** Registers all middleware instances participating in {@code transformContext}. */
        public Builder middlewares(List<AgentMiddleware> values) {
            middlewares.clear();
            if (values != null) {
                for (AgentMiddleware middleware : values) {
                    middlewares.add(Objects.requireNonNull(middleware, "middleware"));
                }
            }
            return this;
        }

        /** Sets the model router; defaults to {@link FallbackModelRouter#defaults()}. */
        public Builder modelRouter(ModelRouter value) {
            modelRouter = Objects.requireNonNull(value, "modelRouter");
            return this;
        }

        /** Sets the optional atomic budget reserver. */
        public Builder budgetReserver(BudgetReserver value) {
            budgetReserver = value;
            return this;
        }

        /** Sets the per-contributor timeout duration. */
        public Builder contributorTimeout(Duration value) {
            contributorTimeout = Objects.requireNonNull(value, "contributorTimeout");
            return this;
        }

        /** Validates required collaborators and builds an immutable {@link RequestPlanner}. */
        public RequestPlanner build() {
            return new RequestPlanner(
                    providerRegistry,
                    attachmentPolicy,
                    tokenEstimator,
                    contextManager,
                    contextPolicy,
                    attachmentResolver == null ? null : ignored -> attachmentResolver,
                    turnPlanner,
                    contributors,
                    middlewares,
                    modelRouter,
                    budgetReserver,
                    contributorTimeout);
        }
    }
}
