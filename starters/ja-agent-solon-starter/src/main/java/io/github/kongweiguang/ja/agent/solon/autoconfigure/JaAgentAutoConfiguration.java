/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.solon.autoconfigure;

import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.delivery.EventDelivery;
import io.github.kongweiguang.ja.agent.delivery.InMemoryLiveEventChannel;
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
import io.github.kongweiguang.ja.agent.solon.properties.JaAgentProperties;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.IntSupplier;
import org.noear.solon.core.AppContext;
import org.noear.solon.core.BeanWrap;
import org.noear.solon.core.util.ClassUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Conditional Solon composition root for the Ja 1.0 agent runtime.
 *
 * <p>Only stable Ja core APIs are referenced directly. Optional observability and SSE modules are
 * guarded by {@link ClassUtil#loadClass(ClassLoader, String)} checks and isolated in separate
 * classes so applications omitting those dependencies never trigger missing-class linkage errors.
 * Bound properties flow through core's {@link RuntimeSettings}, and {@link AgentEventWireCodec}
 * plus {@link EventDelivery} are exposed straight from the assembled runtime so zero wire or
 * streaming logic is duplicated in Solon.
 *
 * @author kongweiguang
 */
public final class JaAgentAutoConfiguration {
    private static final Logger LOGGER = LoggerFactory.getLogger(JaAgentAutoConfiguration.class);
    private static final String OBSERVABILITY_CLASS =
            "io.github.kongweiguang.ja.agent.observability.JaObservability";
    private static final String METER_REGISTRY_CLASS =
            "io.micrometer.core.instrument.MeterRegistry";
    private static final String OTEL_API_CLASS =
            "io.opentelemetry.api.GlobalOpenTelemetry";
    private static final String OTEL_BRIDGE_CLASS =
            "io.github.kongweiguang.ja.agent.observability.otel.OtelExecutionTraceBridge";
    private static final String JDBC_DATA_SOURCE_CLASS = "javax.sql.DataSource";
    private static final String JDBC_STORE_CLASS =
            "io.github.kongweiguang.ja.agent.store.jdbc.JdbcAgentStore";
    private static final String JDBC_SCHEMA_CLASS =
            "io.github.kongweiguang.ja.agent.store.jdbc.JdbcAgentSchema";
    private static final String MCP_EXTENSION_CLASS =
            "io.github.kongweiguang.ja.agent.mcp.McpExtension";
    private static final String DOCKER_WORKSPACE_PROVIDER_CLASS =
            "io.github.kongweiguang.ja.agent.sandbox.docker.DockerWorkspaceProvider";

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
            OkHttpTransport ownedTransport =
                    new OkHttpTransport(properties.getHttp().toTransportOptions());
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

        AgentStore agentStore = context.getBean(AgentStore.class);
        if (agentStore == null) {
            Clock storeClock = context.getBean(Clock.class);
            agentStore = createAgentStore(
                    context,
                    properties,
                    storeClock != null ? storeClock : Clock.systemUTC());
            context.wrapAndPut(AgentStore.class, agentStore);
        }

        LiveEventChannel liveEventChannel = context.getBean(LiveEventChannel.class);
        if (liveEventChannel == null) {
            liveEventChannel = new InMemoryLiveEventChannel();
            context.wrapAndPut(LiveEventChannel.class, liveEventChannel);
        }

        registerOptionalObservability(context, properties);
        registerOptionalTracing(context, properties);

        AgentRuntime runtime = context.getBean(AgentRuntime.class);
        if (runtime == null) {
            runtime = buildRuntime(
                    properties,
                    credentialResolver,
                    providerRegistry,
                    agentStore,
                    liveEventChannel,
                    toolScanner,
                    context);
            ownedCloseables.push(runtime);
            context.wrapAndPut(AgentRuntime.class, runtime);
        }

        if (!context.hasWrap(AgentEventWireCodec.class)) {
            context.wrapAndPut(AgentEventWireCodec.class, runtime.wireCodec());
        }
        if (!context.hasWrap(EventDelivery.class)) {
            context.wrapAndPut(EventDelivery.class, runtime.eventDelivery());
        }
    }

    /**
     * Creates a first-present-wins resolver binding any explicit {@code model.apiKey} strictly to
     * its resolved credential id so it never wildcard-matches unrelated providers.
     *
     * <p>Anonymous routes never bind inline keys onto {@link ModelRef#ANONYMOUS_CREDENTIAL_ID} and
     * validate contradictory auth combinations fail-fast via
     * {@link ModelRouteResolver#explicitCredentialId}.
     */
    private static CredentialResolver createCredentialResolver(JaAgentProperties properties) {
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

    /** Creates the configured default store; any host {@link AgentStore} bean takes precedence. */
    private static AgentStore createAgentStore(
            AppContext context, JaAgentProperties properties, Clock clock) {
        JaAgentProperties.StoreProperties store = properties.getStore();
        if (store.getType() == JaAgentProperties.StoreType.JDBC) {
            ClassLoader loader = context.getClassLoader();
            if (ClassUtil.loadClass(loader, JDBC_DATA_SOURCE_CLASS) == null
                    || ClassUtil.loadClass(loader, JDBC_STORE_CLASS) == null
                    || ClassUtil.loadClass(loader, JDBC_SCHEMA_CLASS) == null) {
                throw new IllegalStateException(
                        "ja.agent.store.type=jdbc requires ja-agent-store-jdbc on the classpath "
                                + "(or a custom AgentStore bean)");
            }
            return JaAgentJdbcStoreAutoConfiguration.create(context, properties, clock);
        }
        if (store.getType() == JaAgentProperties.StoreType.JSONL) {
            return new JsonlAgentStore(jsonlDirectory(store.getDirectory()), clock);
        }
        return new InMemoryAgentStore(clock);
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

    /** Delegates to OpenTelemetry trace bridge registration only when optional classes are loadable. */
    private static void registerOptionalTracing(
            AppContext context, JaAgentProperties properties) {
        ClassLoader loader = context.getClassLoader();
        if (ClassUtil.loadClass(loader, OTEL_API_CLASS) == null
                || ClassUtil.loadClass(loader, OTEL_BRIDGE_CLASS) == null) {
            return;
        }
        JaAgentTracingAutoConfiguration.registerIfApplicable(context, properties);
    }

    /** Builds one shared runtime from {@link RuntimeSettings} and all discovered Solon beans. */
    @SuppressWarnings({"rawtypes", "unchecked"})
    private static AgentRuntime buildRuntime(
            JaAgentProperties properties,
            CredentialResolver credentialResolver,
            ProviderRegistry providerRegistry,
            AgentStore agentStore,
            LiveEventChannel liveEventChannel,
            JaToolBeanScanner toolScanner,
            AppContext context) {
        toolScanner.scan(context);
        RuntimeSettings settings = properties.toRuntimeSettings();
        ContextPolicy policy = settings.contextPolicy();
        ModelRef primaryModel = ModelRouteResolver.resolvePrimary(properties.getModel());
        OkHttpTransportOptions transportOptions = properties.getHttp().toTransportOptions();
        JaAgentProperties.ApprovalProperties approval = properties.getApproval();
        JaAgentProperties.SubrunProperties subrun = properties.getSubrun();
        JaAgentProperties.AttachmentProperties attachments = properties.getAttachments();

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

        ApprovalPolicy approvalPolicy = context.getBean(ApprovalPolicy.class);
        if (approvalPolicy == null) {
            approvalPolicy = new ApprovalPolicy(
                    approval.getTimeout(),
                    DefaultApprovalArgumentProjector.strictDefault(),
                    approval.getPolicyRevision(),
                    Map.of(),
                    approval.getRequiredTools());
            context.wrapAndPut(ApprovalPolicy.class, approvalPolicy);
        }

        SubRunPolicy subRunPolicy = context.getBean(SubRunPolicy.class);
        if (subRunPolicy == null) {
            subRunPolicy = new SubRunPolicy(
                    subrun.getMaxDepth(),
                    subrun.getMaxConcurrentChildren(),
                    subrun.isInheritAttachments(),
                    subrun.getAllowedTools());
            context.wrapAndPut(SubRunPolicy.class, subRunPolicy);
        }

        AgentRuntime.Builder builder = AgentRuntime.builder()
                .settings(settings)
                .model(primaryModel)
                .temperature(properties.getModel().getTemperature())
                .ttftTimeout(properties.getModel().getTtftTimeout())
                .transportOptions(transportOptions)
                .credentialResolver(credentialResolver)
                .providerRegistry(providerRegistry)
                .systemPrompt(nullToEmpty(properties.getSystemPrompt()))
                .steeringMode(properties.getSteeringMode())
                .followUpMode(properties.getFollowUpMode())
                .pendingQueuePolicy(properties.getPendingQueue().toPendingQueuePolicy())
                .costPolicy(properties.getBudget().getCostPolicy())
                .store(agentStore)
                .liveEventChannel(liveEventChannel)
                .tokenEstimator(estimator)
                .compaction(policy, strategy)
                .approvalPolicy(approvalPolicy)
                .subRunPolicy(subRunPolicy)
                .enableSubtaskTool(subrun.isEnableSubtaskTool())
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

        if (hasText(properties.getDefaultProfile())) {
            builder.defaultProfile(properties.getDefaultProfile());
        }
        orderedBeansOfType(context, RunProfile.class).forEach(builder::profile);
        orderedBeansOfType(context, AgentTool.class).forEach(builder::tool);
        toolScanner.tools().forEach(builder::tool);
        orderedBeansOfType(context, ContextContributor.class).forEach(builder::contextContributor);
        orderedBeansOfType(context, AgentMiddleware.class).forEach(builder::middleware);
        orderedBeansOfType(context, ToolGuardrail.class).forEach(builder::guardrail);
        orderedBeansOfType(context, AgentExtension.class).forEach(builder::extension);
        orderedBeansOfType(context, PromptSection.class).forEach(builder::promptSection);
        for (OutputContract contract : orderedBeansOfType(context, OutputContract.class)) {
            builder.outputContract(contract);
        }

        TurnPlanner turnPlanner = context.getBean(TurnPlanner.class);
        if (turnPlanner != null) {
            builder.turnPlanner(turnPlanner);
        }
        ModelRouter modelRouter = context.getBean(ModelRouter.class);
        if (modelRouter != null) {
            builder.modelRouter(modelRouter);
        }
        CostEstimator costEstimator = context.getBean(CostEstimator.class);
        if (costEstimator != null) {
            builder.costEstimator(costEstimator);
        }
        ExecutionTraceBridge traceBridge = context.getBean(ExecutionTraceBridge.class);
        if (traceBridge != null) {
            builder.traceBridge(traceBridge);
        }
        OperationalMetrics operationalMetrics = context.getBean(OperationalMetrics.class);
        if (operationalMetrics != null) {
            bindOptionalResourceGauges(context, operationalMetrics);
            builder.operationalMetrics(operationalMetrics);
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

    /**
     * Binds live MCP session and Docker sandbox container counts when those optional extension
     * modules are loadable and registered in the Solon context.
     */
    private static void bindOptionalResourceGauges(AppContext context, OperationalMetrics metrics) {
        ClassLoader loader = context.getClassLoader();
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
            AppContext context,
            ClassLoader loader,
            String className,
            String methodName,
            Consumer<IntSupplier> binder) {
        Class<?> type = ClassUtil.loadClass(loader, className);
        if (type == null) {
            return;
        }
        Collection<?> beans = orderedBeansOfType(context, type);
        if (beans.isEmpty()) {
            return;
        }
        List<MethodCountSource> sources = new ArrayList<>(beans.size());
        for (Object bean : beans) {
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
