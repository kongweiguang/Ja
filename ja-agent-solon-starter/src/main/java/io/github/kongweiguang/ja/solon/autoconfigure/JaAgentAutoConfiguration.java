/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.solon.autoconfigure;

import io.github.kongweiguang.ja.agent.application.AgentRuntime;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalPolicy;
import io.github.kongweiguang.ja.agent.domain.approval.DefaultApprovalArgumentProjector;
import io.github.kongweiguang.ja.agent.domain.context.CompactionStrategy;
import io.github.kongweiguang.ja.agent.domain.context.ContextBudget;
import io.github.kongweiguang.ja.agent.domain.context.ContextPolicy;
import io.github.kongweiguang.ja.agent.domain.context.DefaultCompactionStrategy;
import io.github.kongweiguang.ja.agent.domain.context.DefaultTokenEstimator;
import io.github.kongweiguang.ja.agent.domain.context.ModelSummaryGenerator;
import io.github.kongweiguang.ja.agent.domain.context.PromptSection;
import io.github.kongweiguang.ja.agent.domain.context.SummaryGenerator;
import io.github.kongweiguang.ja.agent.domain.context.TokenEstimator;
import io.github.kongweiguang.ja.agent.domain.extension.AgentExtension;
import io.github.kongweiguang.ja.agent.domain.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.domain.middleware.ToolGuardrail;
import io.github.kongweiguang.ja.agent.domain.output.OutputContract;
import io.github.kongweiguang.ja.agent.domain.run.RunContext;
import io.github.kongweiguang.ja.agent.domain.session.SessionStore;
import io.github.kongweiguang.ja.agent.domain.subrun.SubRunPolicy;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.infrastructure.store.InMemorySessionStore;
import io.github.kongweiguang.ja.agent.infrastructure.store.JsonlSessionStore;
import io.github.kongweiguang.ja.ai.domain.json.JsonCodec;
import io.github.kongweiguang.ja.ai.domain.model.AttachmentLimits;
import io.github.kongweiguang.ja.ai.domain.model.CompatibilityProfile;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.ModelApi;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.domain.spi.CredentialResolver;
import io.github.kongweiguang.ja.ai.domain.spi.Credentials;
import io.github.kongweiguang.ja.ai.domain.spi.HttpTransport;
import io.github.kongweiguang.ja.ai.domain.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.domain.spi.ProviderRegistry;
import io.github.kongweiguang.ja.ai.domain.spi.RetryPolicy;
import io.github.kongweiguang.ja.ai.infrastructure.http.OkHttpTransport;
import io.github.kongweiguang.ja.ai.infrastructure.json.JacksonJsonCodec;
import io.github.kongweiguang.ja.solon.properties.JaAgentProperties;
import java.net.URI;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import org.noear.solon.core.AppContext;
import org.noear.solon.core.BeanWrap;
import org.noear.solon.core.util.ClassUtil;

/**
 * Conditional Solon composition root for the Ja agent runtime.
 *
 * <p>Only stable Ja core APIs are referenced directly. Optional observability and SSE modules are
 * guarded by {@link ClassUtil#loadClass(ClassLoader, String)} checks and isolated in separate
 * classes so applications omitting those dependencies never trigger missing-class linkage errors.
 *
 * @author kongweiguang
 */
public final class JaAgentAutoConfiguration {
    private static final URI LOCAL_ENDPOINT = URI.create("http://localhost/ja-agent");
    private static final String OBSERVABILITY_CLASS =
            "io.github.kongweiguang.ja.observability.JaObservability";
    private static final String METER_REGISTRY_CLASS =
            "io.micrometer.core.instrument.MeterRegistry";

    private JaAgentAutoConfiguration() {
    }

    /**
     * Registers default Ja runtime beans into {@code context} without overriding user-defined
     * beans, recording only starter-owned {@link AutoCloseable} resources for plugin shutdown.
     *
     * @param context Solon application context
     * @param ownedCloseables LIFO stack of resources created and owned by this starter
     */
    public static void initialize(AppContext context, Deque<AutoCloseable> ownedCloseables) {
        JaAgentProperties properties = context.getBean(JaAgentProperties.class);
        if (properties == null) {
            properties = JaAgentProperties.bind(context.cfg());
            context.wrapAndPut(JaAgentProperties.class, properties);
        }

        JaToolBeanScanner toolScanner = context.getBean(JaToolBeanScanner.class);
        if (toolScanner == null) {
            toolScanner = new JaToolBeanScanner();
            context.wrapAndPut(JaToolBeanScanner.class, toolScanner);
        }

        CredentialResolver credentialResolver = context.getBean(CredentialResolver.class);
        if (credentialResolver == null) {
            credentialResolver = createCredentialResolver(properties);
            context.wrapAndPut(CredentialResolver.class, credentialResolver);
        }

        RetryPolicy retryPolicy = context.getBean(RetryPolicy.class);
        if (retryPolicy == null) {
            retryPolicy = createRetryPolicy(properties);
            context.wrapAndPut(RetryPolicy.class, retryPolicy);
        }

        HttpTransport transport = context.getBean(HttpTransport.class);
        if (transport == null) {
            OkHttpTransport ownedTransport = new OkHttpTransport();
            ownedCloseables.push(ownedTransport);
            transport = ownedTransport;
            context.wrapAndPut(HttpTransport.class, transport);
        }

        ProviderRegistry providerRegistry = context.getBean(ProviderRegistry.class);
        if (providerRegistry == null) {
            providerRegistry = createProviderRegistry(
                    transport, credentialResolver, retryPolicy, context);
            context.wrapAndPut(ProviderRegistry.class, providerRegistry);
        }

        SessionStore sessionStore = context.getBean(SessionStore.class);
        if (sessionStore == null) {
            sessionStore = createSessionStore(properties);
            context.wrapAndPut(SessionStore.class, sessionStore);
        }

        registerOptionalObservability(context, properties);

        if (!context.hasWrap(AgentRuntime.class)) {
            AgentRuntime runtime = buildRuntime(
                    properties,
                    credentialResolver,
                    providerRegistry,
                    sessionStore,
                    toolScanner,
                    context);
            ownedCloseables.push(runtime);
            context.wrapAndPut(AgentRuntime.class, runtime);
        }
    }

    /** Creates a first-present-wins resolver with explicit local config before the environment. */
    private static CredentialResolver createCredentialResolver(JaAgentProperties properties) {
        JaAgentProperties.ModelProperties model = properties.getModel();
        String apiKey = model.getApiKey();
        CredentialResolver environment = Credentials.fromEnvironment();
        if (apiKey == null || apiKey.isBlank()) {
            return environment;
        }
        String credentialId = model.getCredentialId();
        CredentialResolver explicit = credentialId == null || credentialId.isBlank()
                ? Credentials.fixed(apiKey)
                : Credentials.fixed(credentialId, apiKey);
        return Credentials.composite(explicit, environment);
    }

    /** Creates the configured bounded exponential backoff policy. */
    private static RetryPolicy createRetryPolicy(JaAgentProperties properties) {
        JaAgentProperties.RetryProperties retry = properties.getRetry();
        return RetryPolicy.exponential(
                retry.getMaxAttempts(), retry.getInitialDelay(), retry.getMaxDelay());
    }

    /**
     * Creates built-in providers and appends all application providers sorted by bean index.
     *
     * <p>The registry resolves the newest matching provider, so an application provider can replace
     * a built-in protocol without modifying this class.
     */
    private static ProviderRegistry createProviderRegistry(
            HttpTransport transport,
            CredentialResolver credentialResolver,
            RetryPolicy retryPolicy,
            AppContext context) {
        JsonCodec codec = new JacksonJsonCodec();
        ProviderRegistry registry = ProviderRegistry.createDefault(
                transport, codec, credentialResolver, retryPolicy);
        orderedBeansOfType(context, ModelProvider.class).forEach(registry::register);
        return registry;
    }

    /** Creates the configured default store; any host SessionStore bean takes precedence. */
    private static SessionStore createSessionStore(JaAgentProperties properties) {
        JaAgentProperties.StoreProperties store = properties.getStore();
        if (store.getType() == JaAgentProperties.StoreType.JSONL) {
            return new JsonlSessionStore(jsonlDirectory(store.getDirectory()));
        }
        return new InMemorySessionStore();
    }

    /** Delegates to observability auto-configuration only when both optional classes are loadable. */
    private static void registerOptionalObservability(
            AppContext context, JaAgentProperties properties) {
        ClassLoader loader = context.getClassLoader();
        if (ClassUtil.loadClass(loader, OBSERVABILITY_CLASS) == null
                || ClassUtil.loadClass(loader, METER_REGISTRY_CLASS) == null) {
            return;
        }
        JaAgentObservabilityAutoConfiguration.registerIfApplicable(context, properties);
    }

    /** Builds one shared runtime from bound properties and all discovered Solon extension beans. */
    @SuppressWarnings({"rawtypes", "unchecked"})
    private static AgentRuntime buildRuntime(
            JaAgentProperties properties,
            CredentialResolver credentialResolver,
            ProviderRegistry providerRegistry,
            SessionStore sessionStore,
            JaToolBeanScanner toolScanner,
            AppContext context) {
        toolScanner.scan(context);
        JaAgentProperties.ApprovalProperties approval = properties.getApproval();
        JaAgentProperties.SubrunProperties subrun = properties.getSubrun();
        JaAgentProperties.AttachmentProperties attachments = properties.getAttachments();

        ModelRef primaryModel = modelRef(properties.getModel());
        ContextPolicy policy = contextPolicy(properties);

        TokenEstimator estimator = context.getBean(TokenEstimator.class);
        if (estimator == null) {
            estimator = new DefaultTokenEstimator();
            context.wrapAndPut(TokenEstimator.class, estimator);
        }

        // Resolve the default summary provider lazily so custom strategy or generator beans avoid extra lookup.
        CompactionStrategy strategy = context.getBean(CompactionStrategy.class);
        if (strategy == null) {
            SummaryGenerator generator = context.getBean(SummaryGenerator.class);
            if (generator == null) {
                generator = defaultSummaryGenerator(properties, providerRegistry, primaryModel, policy);
                context.wrapAndPut(SummaryGenerator.class, generator);
            }
            strategy = new DefaultCompactionStrategy(estimator, generator);
            context.wrapAndPut(CompactionStrategy.class, strategy);
        }

        AgentRuntime.Builder builder = AgentRuntime.builder()
                .model(primaryModel)
                .credentialResolver(credentialResolver)
                .providerRegistry(providerRegistry)
                .systemPrompt(nullToEmpty(properties.getSystemPrompt()))
                .maxTurns(properties.getMaxTurns())
                .shutdownTimeout(properties.getShutdownTimeout())
                .toolExecutionMode(properties.getToolExecutionMode())
                .steeringMode(properties.getSteeringMode())
                .followUpMode(properties.getFollowUpMode())
                .thinkingLevel(properties.getModel().getThinkingLevel())
                .sessionStore(sessionStore)
                .tokenEstimator(estimator)
                .compaction(policy, strategy)
                .approvalPolicy(new ApprovalPolicy(
                        approval.getTimeout(),
                        DefaultApprovalArgumentProjector.strictDefault(),
                        approval.getPolicyRevision()))
                .subRunPolicy(new SubRunPolicy(
                        subrun.getMaxDepth(),
                        subrun.getMaxConcurrentChildren(),
                        subrun.isInheritAttachments(),
                        subrun.getAllowedTools()))
                .enableSubtaskTool(subrun.isEnableSubtaskTool())
                .attachmentLimits(new AttachmentLimits(
                        attachments.getMaxFileBytes(),
                        attachments.getMaxRequestBytes(),
                        attachments.getMaxAttachmentsPerMessage(),
                        attachments.getMaxAttachmentsPerRequest(),
                        AttachmentLimits.defaults().allowedMimeTypes()));
        if (properties.getModel().getMaxTokens() != null) {
            builder.maxTokens(properties.getModel().getMaxTokens());
        }

        // Request defaults run first so application middleware can intentionally override them.
        if (properties.getModel().getTemperature() != null
                || properties.getModel().getMaxTokens() != null) {
            builder.middleware(new ModelRequestMiddleware(properties.getModel()));
        }
        orderedBeansOfType(context, AgentTool.class).forEach(builder::tool);
        toolScanner.tools().forEach(builder::tool);
        orderedBeansOfType(context, AgentMiddleware.class).forEach(builder::middleware);
        orderedBeansOfType(context, ToolGuardrail.class).forEach(builder::guardrail);
        orderedBeansOfType(context, AgentExtension.class).forEach(builder::extension);
        orderedBeansOfType(context, PromptSection.class).forEach(builder::promptSection);
        for (OutputContract contract : orderedBeansOfType(context, OutputContract.class)) {
            builder.outputContract(contract);
        }
        Clock clock = context.getBean(Clock.class);
        if (clock != null) {
            builder.clock(clock);
        }
        orderedCustomizers(context).forEach(customizer -> customizer.customize(builder));
        return builder.build();
    }

    /** Returns distinct beans assignable to {@code type}, sorted by Solon {@link BeanWrap#index()}. */
    static <T> List<T> orderedBeansOfType(AppContext context, Class<T> type) {
        List<BeanWrap> wraps = new ArrayList<>(context.getWrapsOfType(type));
        wraps.sort(Comparator.comparingInt(BeanWrap::index));
        Map<Object, Boolean> seen = new IdentityHashMap<>();
        List<T> beans = new ArrayList<>();
        for (BeanWrap wrap : wraps) {
            Object instance = wrap.get();
            if (instance != null && type.isInstance(instance) && seen.put(instance, Boolean.TRUE) == null) {
                beans.add(type.cast(instance));
            }
        }
        return beans;
    }

    /** Returns distinct customizers sorted by {@link AgentRuntimeCustomizer#getOrder()}, then index. */
    private static List<AgentRuntimeCustomizer> orderedCustomizers(AppContext context) {
        List<BeanWrap> wraps = new ArrayList<>(context.getWrapsOfType(AgentRuntimeCustomizer.class));
        wraps.sort(Comparator.comparingInt(BeanWrap::index));
        Map<Object, Boolean> seen = new IdentityHashMap<>();
        record IndexedCustomizer(AgentRuntimeCustomizer customizer, int wrapIndex) {
        }
        List<IndexedCustomizer> items = new ArrayList<>();
        for (BeanWrap wrap : wraps) {
            Object instance = wrap.get();
            if (instance instanceof AgentRuntimeCustomizer customizer
                    && seen.put(customizer, Boolean.TRUE) == null) {
                items.add(new IndexedCustomizer(customizer, wrap.index()));
            }
        }
        items.sort(Comparator
                .comparingInt((IndexedCustomizer item) -> item.customizer().getOrder())
                .thenComparingInt(IndexedCustomizer::wrapIndex));
        return items.stream().map(IndexedCustomizer::customizer).toList();
    }

    /** Converts external model settings to the core's immutable route, supplying known endpoints. */
    private static ModelRef modelRef(JaAgentProperties.ModelProperties model) {
        String api = requireText(model.getApi(), "ja.agent.model.api");
        String provider = requireText(model.getProvider(), "ja.agent.model.provider");
        String name = requireText(model.getName(), "ja.agent.model.name");
        URI endpoint = model.getEndpoint() == null ? defaultEndpoint(api) : model.getEndpoint();
        CompatibilityProfile compatibility = isKnownProtocol(api)
                ? CompatibilityProfile.standard()
                : CompatibilityProfile.openAiCompatible();
        return new ModelRef(
                provider, name, api, endpoint, model.getCredentialId(), compatibility);
    }

    /** Returns the standard endpoint for built-in protocols and a harmless local route for extensions. */
    private static URI defaultEndpoint(String api) {
        return switch (api) {
            case ModelApi.OPENAI_COMPLETIONS -> URI.create("https://api.openai.com/v1/chat/completions");
            case ModelApi.OPENAI_RESPONSES -> URI.create("https://api.openai.com/v1/responses");
            case ModelApi.ANTHROPIC_MESSAGES -> URI.create("https://api.anthropic.com/v1/messages");
            case ModelApi.MOCK -> URI.create("http://localhost/mock");
            default -> LOCAL_ENDPOINT;
        };
    }

    /** Returns whether the protocol has a built-in vendor compatibility preset. */
    private static boolean isKnownProtocol(String api) {
        return ModelApi.OPENAI_COMPLETIONS.equals(api)
                || ModelApi.OPENAI_RESPONSES.equals(api)
                || ModelApi.ANTHROPIC_MESSAGES.equals(api)
                || ModelApi.MOCK.equals(api);
    }

    /**
     * Builds the unified context policy from external compaction properties while clamping token
     * reserves so small test windows satisfy compaction invariants without throwing.
     */
    private static ContextPolicy contextPolicy(JaAgentProperties properties) {
        JaAgentProperties.CompactionProperties compaction = properties.getCompaction();
        ContextBudget budget = new ContextBudget(
                compaction.getContextWindowTokens(),
                compaction.getOutputReserveTokens(),
                compaction.getAutoCompactThreshold(),
                compaction.getKeepRecentTurns());
        int usable = budget.usableInputTokens();
        int safetyMargin = compaction.getSafetyMarginTokens() < 0
                ? compaction.getSafetyMarginTokens()
                : Math.min(compaction.getSafetyMarginTokens(), usable / 10);
        int keepRecent = compaction.getKeepRecentTokens() <= 0
                ? compaction.getKeepRecentTokens()
                : Math.min(compaction.getKeepRecentTokens(), Math.max(1, usable / 2));
        double rawTarget = compaction.getTargetUtilization();
        double targetUtil = Double.isFinite(rawTarget) && rawTarget > 0.0 && rawTarget <= 1.0
                ? Math.min(rawTarget, budget.autoCompactThreshold())
                : rawTarget;
        int rawProtected = compaction.getPruning().getProtectRecentTokens();
        int protectedTools = rawProtected < 0
                ? rawProtected
                : Math.min(rawProtected, usable / 4);
        int rawMaxSummary = compaction.getSummary().getMaxTokens();
        int maxSummaryCap = Math.max(1, Math.max(budget.outputReserveTokens(), usable / 4));
        int maxSummary = rawMaxSummary <= 0
                ? rawMaxSummary
                : Math.max(1, Math.min(rawMaxSummary, maxSummaryCap));
        return new ContextPolicy(
                budget,
                compaction.isEnabled(),
                safetyMargin,
                keepRecent,
                targetUtil,
                protectedTools,
                maxSummary,
                compaction.getSummary().getMaxCalls(),
                compaction.getPruning().isEnabled(),
                compaction.getOverflowRecovery().isEnabled(),
                compaction.getOverflowRecovery().getMaxAttempts());
    }

    /**
     * Builds the default summary generator from {@code summary.mode}, keeping mock routes offline
     * when {@link JaAgentProperties.CompactionProperties.SummaryMode#AUTO} is selected.
     */
    private static SummaryGenerator defaultSummaryGenerator(
            JaAgentProperties properties,
            ProviderRegistry providerRegistry,
            ModelRef primaryModel,
            ContextPolicy policy) {
        JaAgentProperties.CompactionProperties.SummaryProperties summary =
                properties.getCompaction().getSummary();
        JaAgentProperties.CompactionProperties.SummaryMode mode = summary.getMode();
        if (mode == null || mode == JaAgentProperties.CompactionProperties.SummaryMode.DETERMINISTIC) {
            return SummaryGenerator.deterministic();
        }
        ModelRef summaryModel = summaryModelRef(summary, primaryModel);
        if (mode == JaAgentProperties.CompactionProperties.SummaryMode.AUTO
                && ModelApi.MOCK.equals(summaryModel.api())) {
            return SummaryGenerator.deterministic();
        }
        ModelProvider provider = providerRegistry.resolve(summaryModel);
        return new ModelSummaryGenerator(
                provider,
                summaryModel,
                ThinkingLevel.OFF,
                SummaryGenerator.deterministic(),
                policy.maxSummaryCalls());
    }

    /** Resolves an optional dedicated summary route, falling back field-by-field to the primary model. */
    private static ModelRef summaryModelRef(
            JaAgentProperties.CompactionProperties.SummaryProperties summary, ModelRef primaryModel) {
        String provider = hasText(summary.getModelProvider())
                ? summary.getModelProvider()
                : primaryModel.provider();
        String name = hasText(summary.getModelName())
                ? summary.getModelName()
                : primaryModel.model();
        String api = hasText(summary.getModelApi())
                ? summary.getModelApi()
                : primaryModel.api();
        boolean apiChanged = !api.equals(primaryModel.api());
        URI endpoint = summary.getModelEndpoint() != null
                ? summary.getModelEndpoint()
                : (apiChanged ? defaultEndpoint(api) : primaryModel.endpoint());
        String credentialId = hasText(summary.getModelCredentialId())
                ? summary.getModelCredentialId()
                : primaryModel.credentialId();
        CompatibilityProfile compatibility = apiChanged
                ? (isKnownProtocol(api)
                        ? CompatibilityProfile.standard()
                        : CompatibilityProfile.openAiCompatible())
                : primaryModel.compatibility();
        return new ModelRef(provider, name, api, endpoint, credentialId, compatibility);
    }

    /** Returns whether an optional configuration override carries non-whitespace text. */
    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    /** Resolves a JSONL path without writing into the application directory by default. */
    private static Path jsonlDirectory(String configuredDirectory) {
        if (configuredDirectory != null && !configuredDirectory.isBlank()) {
            return Path.of(configuredDirectory);
        }
        return Path.of(System.getProperty("java.io.tmpdir"), "ja-agent-sessions");
    }

    /** Normalizes a nullable prompt to the non-null value required by the core builder. */
    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    /** Rejects missing route fields with a configuration-specific message. */
    private static String requireText(String value, String propertyName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(propertyName + " must not be blank");
        }
        return value;
    }

    /**
     * Applies optional model request defaults which are not present on the core runtime builder.
     *
     * @author kongweiguang
     */
    static final class ModelRequestMiddleware implements AgentMiddleware {
        private final Double temperature;
        private final Integer maxTokens;

        /** Captures only non-secret request defaults, never the containing properties object. */
        ModelRequestMiddleware(JaAgentProperties.ModelProperties model) {
            temperature = model.getTemperature();
            maxTokens = model.getMaxTokens();
        }

        /** Runs before application middleware so explicit application policy remains authoritative. */
        @Override
        public int order() {
            return Integer.MIN_VALUE;
        }

        /** Copies the immutable request while replacing only configured sampling values. */
        @Override
        public CompletionRequest prepareRequest(RunContext context, CompletionRequest request) {
            return CompletionRequest.Builder.from(request)
                    .temperature(temperature == null ? request.temperature() : temperature)
                    .maxTokens(maxTokens == null ? request.maxTokens() : maxTokens)
                    .build();
        }
    }
}
