/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.spring.autoconfigure;

import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.delivery.EventDelivery;
import io.github.kongweiguang.ja.agent.context.CompactionStrategy;
import io.github.kongweiguang.ja.agent.context.ContextPolicy;
import io.github.kongweiguang.ja.agent.context.DefaultCompactionStrategy;
import io.github.kongweiguang.ja.agent.context.DefaultTokenEstimator;
import io.github.kongweiguang.ja.agent.context.ModelSummaryGenerator;
import io.github.kongweiguang.ja.agent.context.PromptSection;
import io.github.kongweiguang.ja.agent.context.SummaryGenerator;
import io.github.kongweiguang.ja.agent.context.TokenEstimator;
import io.github.kongweiguang.ja.agent.delivery.RuntimeSettings;
import io.github.kongweiguang.ja.agent.extension.AgentExtension;
import io.github.kongweiguang.ja.agent.governance.CostEstimator;
import io.github.kongweiguang.ja.agent.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.middleware.ContextContributor;
import io.github.kongweiguang.ja.agent.middleware.ToolGuardrail;
import io.github.kongweiguang.ja.agent.middleware.TurnPlanner;
import io.github.kongweiguang.ja.agent.output.OutputContract;
import io.github.kongweiguang.ja.agent.profile.RunProfile;
import io.github.kongweiguang.ja.agent.store.AgentStore;
import io.github.kongweiguang.ja.agent.delivery.LiveEventChannel;
import io.github.kongweiguang.ja.agent.subrun.SubRunPolicy;
import io.github.kongweiguang.ja.agent.suspension.ApprovalPolicy;
import io.github.kongweiguang.ja.agent.suspension.DefaultApprovalArgumentProjector;
import io.github.kongweiguang.ja.agent.tool.AgentTool;
import io.github.kongweiguang.ja.agent.trace.ExecutionTraceBridge;
import io.github.kongweiguang.ja.agent.trace.OperationalMetrics;
import io.github.kongweiguang.ja.agent.store.local.InMemoryAgentStore;
import io.github.kongweiguang.ja.agent.store.local.JsonlAgentStore;
import io.github.kongweiguang.ja.agent.delivery.wire.AgentEventWireCodec;
import io.github.kongweiguang.ja.ai.json.JsonCodec;
import io.github.kongweiguang.ja.ai.model.AttachmentLimits;
import io.github.kongweiguang.ja.ai.model.ModelApi;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.spi.CredentialResolver;
import io.github.kongweiguang.ja.ai.spi.Credentials;
import io.github.kongweiguang.ja.ai.spi.HttpTransport;
import io.github.kongweiguang.ja.ai.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.spi.ModelRouter;
import io.github.kongweiguang.ja.ai.spi.ProviderRegistry;
import io.github.kongweiguang.ja.ai.spi.RetryPolicy;
import io.github.kongweiguang.ja.ai.http.OkHttpTransport;
import io.github.kongweiguang.ja.ai.http.OkHttpTransportOptions;
import io.github.kongweiguang.ja.ai.json.JacksonJsonCodec;
import io.github.kongweiguang.ja.agent.spring.properties.JaAgentProperties;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.IntSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.Environment;
import org.springframework.core.env.PropertySource;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.util.ClassUtils;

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
    private static final Logger LOGGER = LoggerFactory.getLogger(JaAgentAutoConfiguration.class);
    private static final String MCP_EXTENSION_CLASS =
            "io.github.kongweiguang.ja.agent.mcp.McpExtension";
    private static final String DOCKER_WORKSPACE_PROVIDER_CLASS =
            "io.github.kongweiguang.ja.agent.sandbox.docker.DockerWorkspaceProvider";
    private static final List<String> OBSOLETE_ROUTING_PROPERTIES = List.of(
            "ja.agent.model.endpoint",
            "ja.agent.compaction.summary.model-endpoint",
            "ja.agent.compaction.summary.modelEndpoint");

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

    /**
     * Fails fast on removed Ja 0.x routing properties whenever {@code ja.agent.enabled=true},
     * including applications that register a custom {@link AgentRuntime} bean.
     */
    @Bean
    public InitializingBean obsoleteRoutingPropertyGuard(Environment environment) {
        return () -> rejectObsoleteRoutingProperties(environment);
    }

    /**
     * Creates a first-present-wins resolver binding any explicit {@code model.apiKey} strictly to
     * its resolved credential id so it never wildcard-matches unrelated providers.
     *
     * <p>Anonymous routes never bind inline keys onto {@link ModelRef#ANONYMOUS_CREDENTIAL_ID} and
     * validate contradictory auth combinations fail-fast via
     * {@link ModelRouteResolver#explicitCredentialId}.
     */
    @Bean
    @ConditionalOnMissingBean(CredentialResolver.class)
    public CredentialResolver credentialResolver(JaAgentProperties properties) {
        JaAgentProperties.ModelProperties model = properties.getModel();
        String apiKey = model.getApiKey();
        CredentialResolver environment = Credentials.fromEnvironment();
        if (model.isAnonymous()) {
            ModelRouteResolver.explicitCredentialId(model);
            return environment;
        }
        if (apiKey == null || apiKey.isBlank()) {
            return environment;
        }
        String credentialId = ModelRouteResolver.explicitCredentialId(model);
        if (ModelRef.ANONYMOUS_CREDENTIAL_ID.equals(credentialId)) {
            return environment;
        }
        return Credentials.composite(Credentials.fixed(credentialId, apiKey), environment);
    }

    /** Creates the configured bounded exponential backoff policy. */
    @Bean
    @ConditionalOnMissingBean(RetryPolicy.class)
    public RetryPolicy retryPolicy(JaAgentProperties properties) {
        JaAgentProperties.RetryProperties retry = properties.getRetry();
        return RetryPolicy.exponential(
                retry.getMaxAttempts(), retry.getInitialDelay(), retry.getMaxDelay());
    }

    /** Creates the default owned transport tuned with {@code ja.agent.http.*}. */
    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(HttpTransport.class)
    public HttpTransport httpTransport(JaAgentProperties properties) {
        return new OkHttpTransport(properties.getHttp().toTransportOptions());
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

    /**
     * Creates the configured default {@link AgentStore}; any host store bean takes precedence.
     * Fails fast when {@code store.type=jdbc} is requested without {@code ja-agent-store-jdbc}
     * wired by {@link JaAgentJdbcStoreAutoConfiguration}.
     */
    @Bean
    @ConditionalOnMissingBean(AgentStore.class)
    public AgentStore agentStore(JaAgentProperties properties, ObjectProvider<Clock> clock) {
        Clock effectiveClock = clock.getIfAvailable(Clock::systemUTC);
        JaAgentProperties.StoreProperties store = properties.getStore();
        if (store.getType() == JaAgentProperties.StoreType.JDBC) {
            throw new IllegalStateException(
                    "ja.agent.store.type=jdbc requires ja-agent-store-jdbc and a javax.sql.DataSource bean "
                            + "(or a custom AgentStore bean)");
        }
        if (store.getType() == JaAgentProperties.StoreType.JSONL) {
            return new JsonlAgentStore(jsonlDirectory(store.getDirectory()), effectiveClock);
        }
        return new InMemoryAgentStore(effectiveClock);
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
            ObjectProvider<OperationalMetrics> operationalMetrics,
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
            ConfigurableApplicationContext applicationContext,
            Environment environment) {
        rejectObsoleteRoutingProperties(environment);
        toolScanner.scan(applicationContext);
        RuntimeSettings settings = properties.toRuntimeSettings();
        ModelRef primaryModel = ModelRouteResolver.resolvePrimary(properties.getModel());
        OkHttpTransportOptions transportOptions = properties.getHttp().toTransportOptions();
        TokenEstimator estimator = tokenEstimator.getIfAvailable(DefaultTokenEstimator::new);
        ContextPolicy policy = settings.contextPolicy();
        // Resolve the default summary provider lazily so custom strategy or generator beans avoid extra lookup.
        CompactionStrategy strategy = compactionStrategy.getIfAvailable(() -> {
            SummaryGenerator generator = summaryGenerator.getIfAvailable(
                    () -> defaultSummaryGenerator(properties, providerRegistry, primaryModel, policy));
            return new DefaultCompactionStrategy(estimator, generator);
        });
        JaAgentProperties.AttachmentProperties attachments = properties.getAttachments();
        Clock effectiveClock = clock.getIfAvailable(Clock::systemUTC);
        AgentRuntime.Builder builder = AgentRuntime.builder()
                .settings(settings)
                .model(primaryModel)
                .temperature(properties.getModel().getTemperature())
                .ttftTimeout(properties.getModel().getTtftTimeout())
                .transportOptions(transportOptions)
                .credentialResolver(credentialResolver)
                .providerRegistry(providerRegistry)
                .store(agentStore.getIfAvailable(() -> new InMemoryAgentStore(effectiveClock)))
                .steeringMode(properties.getSteeringMode())
                .followUpMode(properties.getFollowUpMode())
                .pendingQueuePolicy(properties.getPendingQueue().toPendingQueuePolicy())
                .costPolicy(properties.getBudget().getCostPolicy())
                .tokenEstimator(estimator)
                .compaction(policy, strategy)
                .approvalPolicy(approvalPolicy.getIfAvailable(() -> defaultApprovalPolicy(properties)))
                .subRunPolicy(subRunPolicy.getIfAvailable(() -> defaultSubRunPolicy(properties)))
                .enableSubtaskTool(properties.getSubrun().isEnableSubtaskTool())
                .autoRecovery(properties.resolveAutoRecovery())
                .recoveryInterval(properties.getRecoveryInterval())
                .journalPollInterval(properties.getSse().getJournalPollInterval())
                .maxSubscriptionLifetime(properties.getSse().getMaxTimeout())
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
        OperationalMetrics resolvedMetrics = operationalMetrics.getIfAvailable();
        if (resolvedMetrics != null) {
            bindOptionalResourceGauges(applicationContext, resolvedMetrics);
            builder.operationalMetrics(resolvedMetrics);
        }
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
        ModelRef summaryModel = ModelRouteResolver.resolveSummary(summary, primaryModel);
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

    /** Fails fast with migration guidance when a removed routing property is present. */
    private static void rejectObsoleteRoutingProperties(Environment environment) {
        for (String key : OBSOLETE_ROUTING_PROPERTIES) {
            if (containsExactProperty(environment, key)) {
                throw obsoleteRoutingProperty(key);
            }
        }
        for (String key : OBSOLETE_ROUTING_PROPERTIES) {
            if (environment.containsProperty(key)) {
                throw obsoleteRoutingProperty(key);
            }
        }
    }

    /** Checks exact stored property names so camelCase reports its own spelling before relaxed lookup. */
    private static boolean containsExactProperty(Environment environment, String key) {
        if (environment instanceof ConfigurableEnvironment configurable) {
            for (PropertySource<?> source : configurable.getPropertySources()) {
                if (source instanceof EnumerablePropertySource<?> enumerable) {
                    for (String name : enumerable.getPropertyNames()) {
                        if (key.equals(name)) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }

    /** Creates the migration error naming the obsolete key and its replacement. */
    private static IllegalArgumentException obsoleteRoutingProperty(String key) {
        String replacement = key.startsWith("ja.agent.compaction.summary.")
                ? "ja.agent.compaction.summary.model-base-url"
                : "ja.agent.model.base-url";
        return new IllegalArgumentException(
                "Property '" + key + "' was removed in Ja 1.0; use '"
                        + replacement + "' instead");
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

    /**
     * Binds live MCP session and Docker sandbox container counts when those optional extension
     * modules are present on the classpath and registered as Spring beans.
     */
    private static void bindOptionalResourceGauges(
            ConfigurableApplicationContext context, OperationalMetrics metrics) {
        ClassLoader loader = context.getClassLoader() != null
                ? context.getClassLoader()
                : ClassUtils.getDefaultClassLoader();
        bindOptionalBeanGauge(
                context,
                loader,
                MCP_EXTENSION_CLASS,
                "activeSessionCount",
                metrics::bindActiveMcpSessions);
        bindOptionalBeanGauge(
                context,
                loader,
                DOCKER_WORKSPACE_PROVIDER_CLASS,
                "activeContainerCount",
                metrics::bindActiveSandboxContainers);
    }

    /** Loads an optional bean class without hard linkage and binds its zero-arg count method. */
    private static void bindOptionalBeanGauge(
            ConfigurableApplicationContext context,
            ClassLoader loader,
            String className,
            String methodName,
            Consumer<IntSupplier> binder) {
        if (!ClassUtils.isPresent(className, loader)) {
            return;
        }
        try {
            Class<?> type = ClassUtils.forName(className, loader);
            Collection<?> beans = context.getBeansOfType(type).values();
            bindResourceGauge(beans, methodName, binder);
        } catch (ClassNotFoundException | LinkageError | RuntimeException failure) {
            LOGGER.debug("Skipping optional {} gauge discovery for {}", methodName, className, failure);
        }
    }

    /** Binds a summing {@link IntSupplier} across discovered beans exposing {@code methodName}. */
    private static void bindResourceGauge(
            Collection<?> beans, String methodName, Consumer<IntSupplier> binder) {
        if (beans.isEmpty()) {
            return;
        }
        List<MethodCountSource> sources = new ArrayList<>(beans.size());
        for (Object bean : beans) {
            if (bean == null) {
                continue;
            }
            try {
                Method method = bean.getClass().getMethod(methodName);
                sources.add(new MethodCountSource(bean, method));
            } catch (NoSuchMethodException | RuntimeException failure) {
                LOGGER.debug("Skipping {} gauge binding on {}", methodName, bean.getClass().getName(), failure);
            }
        }
        if (sources.isEmpty()) {
            return;
        }
        binder.accept(() -> sumCounts(sources, methodName));
    }

    /** Reads and saturating-sums non-negative live counts while isolating reflection failures. */
    private static int sumCounts(List<MethodCountSource> sources, String methodName) {
        long total = 0L;
        for (MethodCountSource source : sources) {
            try {
                Object value = source.method().invoke(source.target());
                if (value instanceof Number number) {
                    total += Math.max(0L, number.longValue());
                }
            } catch (ReflectiveOperationException | RuntimeException failure) {
                LOGGER.debug(
                        "Failed to read {} from {}",
                        methodName,
                        source.target().getClass().getName(),
                        failure);
            }
        }
        return total >= Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) total;
    }

    /** Pairs an optional resource bean with its cached zero-argument count accessor. */
    private record MethodCountSource(Object target, Method method) {
    }
}
