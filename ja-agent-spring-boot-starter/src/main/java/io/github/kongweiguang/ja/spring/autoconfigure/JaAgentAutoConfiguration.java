/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.spring.autoconfigure;

import io.github.kongweiguang.ja.agent.application.AgentRuntime;
import io.github.kongweiguang.ja.agent.application.delivery.EventDelivery;
import io.github.kongweiguang.ja.agent.domain.context.CompactionStrategy;
import io.github.kongweiguang.ja.agent.domain.context.ContextPolicy;
import io.github.kongweiguang.ja.agent.domain.context.DefaultCompactionStrategy;
import io.github.kongweiguang.ja.agent.domain.context.DefaultTokenEstimator;
import io.github.kongweiguang.ja.agent.domain.context.ModelSummaryGenerator;
import io.github.kongweiguang.ja.agent.domain.context.PromptSection;
import io.github.kongweiguang.ja.agent.domain.context.SummaryGenerator;
import io.github.kongweiguang.ja.agent.domain.context.TokenEstimator;
import io.github.kongweiguang.ja.agent.domain.delivery.RuntimeSettings;
import io.github.kongweiguang.ja.agent.domain.extension.AgentExtension;
import io.github.kongweiguang.ja.agent.domain.governance.CostEstimator;
import io.github.kongweiguang.ja.agent.domain.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.domain.middleware.ContextContributor;
import io.github.kongweiguang.ja.agent.domain.middleware.ToolGuardrail;
import io.github.kongweiguang.ja.agent.domain.middleware.TurnPlanner;
import io.github.kongweiguang.ja.agent.domain.output.OutputContract;
import io.github.kongweiguang.ja.agent.domain.profile.RunProfile;
import io.github.kongweiguang.ja.agent.domain.session.AgentStore;
import io.github.kongweiguang.ja.agent.domain.session.LiveEventChannel;
import io.github.kongweiguang.ja.agent.domain.subrun.SubRunPolicy;
import io.github.kongweiguang.ja.agent.domain.suspension.ApprovalPolicy;
import io.github.kongweiguang.ja.agent.domain.suspension.DefaultApprovalArgumentProjector;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.trace.ExecutionTraceBridge;
import io.github.kongweiguang.ja.agent.infrastructure.store.InMemorySessionStore;
import io.github.kongweiguang.ja.agent.infrastructure.store.JsonlSessionStore;
import io.github.kongweiguang.ja.agent.infrastructure.wire.AgentEventWireCodec;
import io.github.kongweiguang.ja.ai.domain.json.JsonCodec;
import io.github.kongweiguang.ja.ai.domain.model.AttachmentLimits;
import io.github.kongweiguang.ja.ai.domain.model.CompatibilityProfile;
import io.github.kongweiguang.ja.ai.domain.model.ModelApi;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.domain.spi.CredentialResolver;
import io.github.kongweiguang.ja.ai.domain.spi.Credentials;
import io.github.kongweiguang.ja.ai.domain.spi.HttpTransport;
import io.github.kongweiguang.ja.ai.domain.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.domain.spi.ModelRouter;
import io.github.kongweiguang.ja.ai.domain.spi.ProviderRegistry;
import io.github.kongweiguang.ja.ai.domain.spi.RetryPolicy;
import io.github.kongweiguang.ja.ai.infrastructure.http.OkHttpTransport;
import io.github.kongweiguang.ja.ai.infrastructure.json.JacksonJsonCodec;
import io.github.kongweiguang.ja.spring.properties.JaAgentProperties;
import java.net.URI;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;

/**
 * Conditional Spring Boot composition root for the Ja 1.0 agent runtime.
 *
 * <p>Binds Spring properties once through {@link JaAgentProperties#toRuntimeSettings()}, discovers
 * all optional framework-neutral SPI beans via {@link ObjectProvider}, and exposes the runtime's
 * shared {@link AgentEventWireCodec} and {@link EventDelivery} directly without duplicating core
 * streaming or serialization code.
 *
 * @author kongweiguang
 */
@AutoConfiguration
@ConditionalOnClass({AgentRuntime.class, ProviderRegistry.class})
@EnableConfigurationProperties(JaAgentProperties.class)
@ConditionalOnProperty(prefix = "ja.agent", name = "enabled", havingValue = "true", matchIfMissing = true)
public class JaAgentAutoConfiguration {
    private static final URI LOCAL_ENDPOINT = URI.create("http://localhost/ja-agent");
    private static final URI GEMINI_DEFAULT_ENDPOINT =
            URI.create("https://generativelanguage.googleapis.com/v1beta");

    /**
     * Creates the tool post-processor early enough to observe every application bean.
     *
     * <p>The static factory method avoids early instantiation of the enclosing auto-configuration.
     */
    @Bean
    @ConditionalOnMissingBean(JaToolBeanScanner.class)
    public static JaToolBeanScanner jaToolBeanScanner() {
        return new JaToolBeanScanner();
    }

    /** Creates a first-present-wins resolver with explicit local configuration before the environment. */
    @Bean
    @ConditionalOnMissingBean(CredentialResolver.class)
    public CredentialResolver credentialResolver(JaAgentProperties properties) {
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
    @Bean
    @ConditionalOnMissingBean(RetryPolicy.class)
    public RetryPolicy retryPolicy(JaAgentProperties properties) {
        JaAgentProperties.RetryProperties retry = properties.getRetry();
        return RetryPolicy.exponential(
                retry.getMaxAttempts(), retry.getInitialDelay(), retry.getMaxDelay());
    }

    /** Creates the default owned transport, while allowing an application transport to replace it. */
    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(HttpTransport.class)
    public HttpTransport httpTransport() {
        return new OkHttpTransport();
    }

    /**
     * Creates built-in providers and appends all application providers in Spring order.
     *
     * <p>The registry resolves the newest matching provider, so an application provider can replace
     * a built-in protocol without modifying this class.
     */
    @Bean
    @ConditionalOnMissingBean(ProviderRegistry.class)
    public ProviderRegistry providerRegistry(
            HttpTransport transport,
            CredentialResolver credentialResolver,
            RetryPolicy retryPolicy,
            ObjectProvider<ModelProvider> modelProviders) {
        JsonCodec codec = new JacksonJsonCodec();
        ProviderRegistry registry = ProviderRegistry.createDefault(
                transport, codec, credentialResolver, retryPolicy);
        modelProviders.orderedStream().forEach(registry::register);
        return registry;
    }

    /** Creates the configured default {@link AgentStore}; any host store bean takes precedence. */
    @Bean
    @ConditionalOnMissingBean(AgentStore.class)
    public AgentStore agentStore(JaAgentProperties properties) {
        JaAgentProperties.StoreProperties store = properties.getStore();
        if (store.getType() == JaAgentProperties.StoreType.JSONL) {
            return new JsonlSessionStore(jsonlDirectory(store.getDirectory()));
        }
        return new InMemorySessionStore();
    }

    /**
     * Builds one shared runtime from {@link RuntimeSettings} and all discovered Spring SPI beans.
     *
     * <p>Customizers run last so hosts can adjust policies before the runtime graph freezes.
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(AgentRuntime.class)
    public AgentRuntime agentRuntime(
            JaAgentProperties properties,
            CredentialResolver credentialResolver,
            ProviderRegistry providerRegistry,
            ObjectProvider<AgentStore> agentStore,
            ObjectProvider<LiveEventChannel> liveEventChannel,
            ObjectProvider<RunProfile> profiles,
            ObjectProvider<ContextContributor> contextContributors,
            ObjectProvider<TurnPlanner> turnPlanner,
            ObjectProvider<ModelRouter> modelRouter,
            ObjectProvider<CostEstimator> costEstimator,
            ObjectProvider<ExecutionTraceBridge> traceBridge,
            ObjectProvider<TokenEstimator> tokenEstimator,
            ObjectProvider<SummaryGenerator> summaryGenerator,
            ObjectProvider<CompactionStrategy> compactionStrategy,
            ObjectProvider<ApprovalPolicy> approvalPolicy,
            ObjectProvider<SubRunPolicy> subRunPolicy,
            ObjectProvider<AgentTool> agentTools,
            ObjectProvider<AgentMiddleware> middlewares,
            ObjectProvider<ToolGuardrail> guardrails,
            ObjectProvider<AgentExtension> extensions,
            ObjectProvider<PromptSection> promptSections,
            ObjectProvider<OutputContract<?>> outputContracts,
            ObjectProvider<Clock> clock,
            ObjectProvider<AgentRuntimeCustomizer> customizers,
            JaToolBeanScanner toolScanner,
            ConfigurableApplicationContext applicationContext) {
        toolScanner.scan(applicationContext);
        RuntimeSettings settings = properties.toRuntimeSettings();
        ModelRef primaryModel = modelRef(properties.getModel());
        TokenEstimator estimator = tokenEstimator.getIfAvailable(DefaultTokenEstimator::new);
        ContextPolicy policy = settings.contextPolicy();
        // Resolve the default summary provider lazily so custom strategy or generator beans avoid extra lookup.
        CompactionStrategy strategy = compactionStrategy.getIfAvailable(() -> {
            SummaryGenerator generator = summaryGenerator.getIfAvailable(
                    () -> defaultSummaryGenerator(properties, providerRegistry, primaryModel, policy));
            return new DefaultCompactionStrategy(estimator, generator);
        });
        JaAgentProperties.AttachmentProperties attachments = properties.getAttachments();
        AgentRuntime.Builder builder = AgentRuntime.builder()
                .settings(settings)
                .model(primaryModel)
                .credentialResolver(credentialResolver)
                .providerRegistry(providerRegistry)
                .store(agentStore.getIfAvailable(InMemorySessionStore::new))
                .steeringMode(properties.getSteeringMode())
                .followUpMode(properties.getFollowUpMode())
                .tokenEstimator(estimator)
                .compaction(policy, strategy)
                .approvalPolicy(approvalPolicy.getIfAvailable(() -> defaultApprovalPolicy(properties)))
                .subRunPolicy(subRunPolicy.getIfAvailable(() -> defaultSubRunPolicy(properties)))
                .enableSubtaskTool(properties.getSubrun().isEnableSubtaskTool())
                .autoRecovery(properties.isAutoRecovery())
                .recoveryInterval(properties.getRecoveryInterval())
                .maxCachedSessions(properties.getMaxCachedSessions())
                .attachmentLimits(new AttachmentLimits(
                        attachments.getMaxFileBytes(),
                        attachments.getMaxRequestBytes(),
                        attachments.getMaxAttachmentsPerMessage(),
                        attachments.getMaxAttachmentsPerRequest(),
                        AttachmentLimits.defaults().allowedMimeTypes()));

        liveEventChannel.ifAvailable(builder::liveEventChannel);
        turnPlanner.ifAvailable(builder::turnPlanner);
        modelRouter.ifAvailable(builder::modelRouter);
        costEstimator.ifAvailable(builder::costEstimator);
        traceBridge.ifAvailable(builder::traceBridge);
        profiles.orderedStream().forEach(builder::profile);
        if (hasText(properties.getDefaultProfile())) {
            builder.defaultProfile(properties.getDefaultProfile());
        }
        agentTools.orderedStream().forEach(builder::tool);
        toolScanner.tools().forEach(builder::tool);
        middlewares.orderedStream().forEach(builder::middleware);
        guardrails.orderedStream().forEach(builder::guardrail);
        contextContributors.orderedStream().forEach(builder::contextContributor);
        extensions.orderedStream().forEach(builder::extension);
        promptSections.orderedStream().forEach(builder::promptSection);
        outputContracts.orderedStream().forEach(builder::outputContract);
        clock.ifAvailable(builder::clock);
        customizers.orderedStream().forEach(customizer -> customizer.customize(builder));
        return builder.build();
    }

    /** Exposes the core runtime's shared redacted wire codec so controllers never re-implement it. */
    @Bean
    @ConditionalOnMissingBean(AgentEventWireCodec.class)
    public AgentEventWireCodec agentEventWireCodec(AgentRuntime runtime) {
        return runtime.wireCodec();
    }

    /** Exposes the core runtime's dual-cursor {@link EventDelivery} engine for web adapters. */
    @Bean
    @ConditionalOnMissingBean(EventDelivery.class)
    public EventDelivery eventDelivery(AgentRuntime runtime) {
        return runtime.eventDelivery();
    }

    /** Builds the default approval policy from bound properties using strict metadata projection. */
    private static ApprovalPolicy defaultApprovalPolicy(JaAgentProperties properties) {
        JaAgentProperties.ApprovalProperties approval = properties.getApproval();
        return new ApprovalPolicy(
                approval.getTimeout(),
                DefaultApprovalArgumentProjector.strictDefault(),
                approval.getPolicyRevision(),
                Map.of(),
                approval.getRequiredTools());
    }

    /** Builds the default sub-run policy from bound properties. */
    private static SubRunPolicy defaultSubRunPolicy(JaAgentProperties properties) {
        JaAgentProperties.SubrunProperties subrun = properties.getSubrun();
        return new SubRunPolicy(
                subrun.getMaxDepth(),
                subrun.getMaxConcurrentChildren(),
                subrun.isInheritAttachments(),
                subrun.getAllowedTools());
    }

    /** Converts external model settings to the core's immutable route, supplying known endpoints. */
    private static ModelRef modelRef(JaAgentProperties.ModelProperties model) {
        String api = requireText(model.getApi(), "ja.agent.model.api");
        String provider = requireText(model.getProvider(), "ja.agent.model.provider");
        String name = requireText(model.getName(), "ja.agent.model.name");
        if (ModelApi.GOOGLE_GEMINI.equals(api)) {
            ModelRef gemini = model.getEndpoint() == null
                    ? ModelRef.gemini(name)
                    : ModelRef.gemini(name, model.getEndpoint());
            String credentialId = hasText(model.getCredentialId())
                    ? model.getCredentialId()
                    : gemini.credentialId();
            return new ModelRef(
                    provider,
                    gemini.model(),
                    gemini.api(),
                    gemini.endpoint(),
                    credentialId,
                    gemini.compatibility(),
                    gemini.capabilities());
        }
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
            case ModelApi.GOOGLE_GEMINI -> GEMINI_DEFAULT_ENDPOINT;
            case ModelApi.MOCK -> URI.create("http://localhost/mock");
            default -> LOCAL_ENDPOINT;
        };
    }

    /** Returns whether the protocol has a built-in vendor compatibility preset. */
    private static boolean isKnownProtocol(String api) {
        return ModelApi.OPENAI_COMPLETIONS.equals(api)
                || ModelApi.OPENAI_RESPONSES.equals(api)
                || ModelApi.ANTHROPIC_MESSAGES.equals(api)
                || ModelApi.GOOGLE_GEMINI.equals(api)
                || ModelApi.MOCK.equals(api);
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
        if (ModelApi.GOOGLE_GEMINI.equals(api)) {
            ModelRef gemini = summary.getModelEndpoint() != null
                    ? ModelRef.gemini(name, summary.getModelEndpoint())
                    : ModelRef.gemini(name);
            return new ModelRef(
                    provider,
                    gemini.model(),
                    gemini.api(),
                    gemini.endpoint(),
                    credentialId,
                    gemini.compatibility(),
                    gemini.capabilities());
        }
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

    /** Rejects missing route fields with a configuration-specific message. */
    private static String requireText(String value, String propertyName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(propertyName + " must not be blank");
        }
        return value;
    }
}
