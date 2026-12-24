/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent;

import io.github.kongweiguang.ja.agent.context.ContextManager;
import io.github.kongweiguang.ja.agent.delivery.EventDelivery;
import io.github.kongweiguang.ja.agent.delivery.EventDeliveryOptions;
import io.github.kongweiguang.ja.agent.delivery.InMemoryLiveEventChannel;
import io.github.kongweiguang.ja.agent.delivery.LiveEventChannel;
import io.github.kongweiguang.ja.agent.execution.internal.RecoveryValidator;
import io.github.kongweiguang.ja.agent.execution.internal.RunDispatcher;
import io.github.kongweiguang.ja.agent.execution.internal.RunEngine;
import io.github.kongweiguang.ja.agent.execution.internal.RunReconciler;
import io.github.kongweiguang.ja.agent.execution.internal.RunRecoveryScanner;
import io.github.kongweiguang.ja.agent.execution.internal.StoredRunResultResolver;
import io.github.kongweiguang.ja.agent.execution.internal.ToolBatchExecutor;
import io.github.kongweiguang.ja.agent.execution.internal.ToolBatchPreflight;
import io.github.kongweiguang.ja.agent.extension.ExtensionRegistry;
import io.github.kongweiguang.ja.agent.governance.CostPolicy;
import io.github.kongweiguang.ja.agent.governance.ExecutionAdmissionController;
import io.github.kongweiguang.ja.agent.governance.PendingQueuePolicy;
import io.github.kongweiguang.ja.agent.profile.ProfileCeiling;
import io.github.kongweiguang.ja.agent.profile.RunFingerprints;
import io.github.kongweiguang.ja.agent.profile.RunProfileResolver;
import io.github.kongweiguang.ja.agent.run.AgentResult;
import io.github.kongweiguang.ja.agent.run.DrainResult;
import io.github.kongweiguang.ja.agent.run.RuntimeState;
import io.github.kongweiguang.ja.agent.subrun.DefaultSubRunExecutor;
import io.github.kongweiguang.ja.agent.subrun.SubRunExecutor;
import io.github.kongweiguang.ja.agent.event.AgentEvent;
import io.github.kongweiguang.ja.agent.output.ToolFallbackStrategy;
import io.github.kongweiguang.ja.agent.profile.BudgetReserver;
import io.github.kongweiguang.ja.agent.profile.RequestPlanner;
import io.github.kongweiguang.ja.agent.subrun.CancelSubtaskTool;
import io.github.kongweiguang.ja.agent.subrun.DelegateSubtaskTool;
import io.github.kongweiguang.ja.agent.subrun.GetSubtaskResultTool;
import io.github.kongweiguang.ja.agent.subrun.SubRunParentScope;
import io.github.kongweiguang.ja.agent.subrun.WaitSubtasksTool;
import io.github.kongweiguang.ja.agent.suspension.AskUserTool;
import io.github.kongweiguang.ja.agent.suspension.SuspensionService;
import io.github.kongweiguang.ja.agent.context.CompactionStrategy;
import io.github.kongweiguang.ja.agent.context.ContextBudget;
import io.github.kongweiguang.ja.agent.context.ContextPolicy;
import io.github.kongweiguang.ja.agent.context.DefaultCompactionStrategy;
import io.github.kongweiguang.ja.agent.context.DefaultTokenEstimator;
import io.github.kongweiguang.ja.agent.context.ModelSummaryGenerator;
import io.github.kongweiguang.ja.agent.context.PromptSection;
import io.github.kongweiguang.ja.agent.context.TokenEstimator;
import io.github.kongweiguang.ja.agent.delivery.RuntimeSettings;
import io.github.kongweiguang.ja.agent.execution.RecoveryValidationResult;
import io.github.kongweiguang.ja.agent.extension.AgentExtension;
import io.github.kongweiguang.ja.agent.governance.CostEstimator;
import io.github.kongweiguang.ja.agent.governance.ExecutionAdmissionPolicy;
import io.github.kongweiguang.ja.agent.governance.LoopGuardPolicy;
import io.github.kongweiguang.ja.agent.governance.RunBudget;
import io.github.kongweiguang.ja.agent.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.middleware.ContextContributor;
import io.github.kongweiguang.ja.agent.middleware.ToolGuardrail;
import io.github.kongweiguang.ja.agent.middleware.TurnPlanner;
import io.github.kongweiguang.ja.agent.output.OutputContract;
import io.github.kongweiguang.ja.agent.profile.RunProfile;
import io.github.kongweiguang.ja.agent.profile.RunProfileSnapshot;
import io.github.kongweiguang.ja.agent.profile.RuntimeDescription;
import io.github.kongweiguang.ja.agent.profile.ValidationIssue;
import io.github.kongweiguang.ja.agent.profile.ValidationReport;
import io.github.kongweiguang.ja.agent.run.ExecutionFence;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.store.AgentStore;
import io.github.kongweiguang.ja.agent.store.command.ChildRunAdmission;
import io.github.kongweiguang.ja.agent.run.QueueDrainMode;
import io.github.kongweiguang.ja.agent.session.SessionConflictException;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.session.SessionNotFoundException;
import io.github.kongweiguang.ja.agent.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.store.StoredRun;
import io.github.kongweiguang.ja.agent.subrun.ChildRunResult;
import io.github.kongweiguang.ja.agent.subrun.SubRunPolicy;
import io.github.kongweiguang.ja.agent.suspension.ApprovalPolicy;
import io.github.kongweiguang.ja.agent.suspension.ChildWaitRequest;
import io.github.kongweiguang.ja.agent.store.command.SuspensionSubmitResult;
import io.github.kongweiguang.ja.agent.suspension.ChildWaitResult;
import io.github.kongweiguang.ja.agent.suspension.ItemState;
import io.github.kongweiguang.ja.agent.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.agent.suspension.SuspensionItem;
import io.github.kongweiguang.ja.agent.suspension.SuspensionState;
import io.github.kongweiguang.ja.agent.suspension.SuspensionSubmission;
import io.github.kongweiguang.ja.agent.tool.AgentTool;
import io.github.kongweiguang.ja.agent.tool.DefaultToolOutputProjector;
import io.github.kongweiguang.ja.agent.tool.JsonSchemaValidator;
import io.github.kongweiguang.ja.agent.tool.ToolCatalog;
import io.github.kongweiguang.ja.agent.tool.ToolExecutionPolicy;
import io.github.kongweiguang.ja.agent.tool.ToolOutputProjector;
import io.github.kongweiguang.ja.agent.trace.ExecutionTraceBridge;
import io.github.kongweiguang.ja.agent.trace.OperationalMetrics;
import io.github.kongweiguang.ja.agent.tool.internal.NetworkntJsonSchemaValidator;
import io.github.kongweiguang.ja.agent.store.local.InMemoryAgentStore;
import io.github.kongweiguang.ja.agent.delivery.ModelRouteResolver;
import io.github.kongweiguang.ja.agent.delivery.wire.AgentEventWireCodec;
import io.github.kongweiguang.ja.ai.http.OkHttpTransportOptions;
import io.github.kongweiguang.ja.ai.media.AttachmentPolicy;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.error.SensitiveDataSanitizer;
import io.github.kongweiguang.ja.ai.json.JsonArray;
import io.github.kongweiguang.ja.ai.json.JsonBoolean;
import io.github.kongweiguang.ja.ai.json.JsonNumber;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.json.JsonString;
import io.github.kongweiguang.ja.ai.json.JsonValue;
import io.github.kongweiguang.ja.ai.model.AttachmentLimits;
import io.github.kongweiguang.ja.ai.model.ModelApi;
import io.github.kongweiguang.ja.ai.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.PromptCachePolicy;
import io.github.kongweiguang.ja.ai.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.model.ToolCall;
import io.github.kongweiguang.ja.ai.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.model.UserMessage;
import io.github.kongweiguang.ja.ai.spi.CredentialResolver;
import io.github.kongweiguang.ja.ai.spi.Credentials;
import io.github.kongweiguang.ja.ai.spi.FallbackModelRouter;
import io.github.kongweiguang.ja.ai.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.spi.ModelRouter;
import io.github.kongweiguang.ja.ai.spi.ProviderRegistry;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.stream.CancellationTokenSource;
import io.github.kongweiguang.ja.ai.json.JacksonJsonCodec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Immutable shared composition root wiring the Ja 0.3.3 execution engine, unified store ports,
 * dual-cursor event delivery, atomic extension registry, governance policies, and bounded
 * session lifecycle across concurrent isolated sessions.
 *
 * <p>Framework-specific starters (Spring Boot, Solon) bind configuration into
 * {@link RuntimeSettings} and reuse {@link #eventDelivery()} and {@link #wireCodec()} directly,
 * keeping zero Spring, Solon, Micrometer, or OpenTelemetry dependencies inside core.
 *
 * @author kongweiguang
 */
public final class AgentRuntime implements AutoCloseable {
    /** Runtime version reported by diagnostic snapshots. */
    public static final String VERSION = "0.3.3";
    /** Identifier assigned to the auto-synthesized default profile when none is registered. */
    public static final String DEFAULT_PROFILE_ID = "default";
    /** Default upper bound on cached idle session facades. */
    public static final int DEFAULT_MAX_CACHED_SESSIONS = 1_024;
    /** Default recovery scanner sweep interval when {@link Builder#autoRecovery(boolean)} is enabled. */
    public static final Duration DEFAULT_RECOVERY_INTERVAL = Duration.ofSeconds(30L);

    private static final Logger LOGGER = LoggerFactory.getLogger(AgentRuntime.class);
    private static final long EXECUTOR_TERMINATION_WAIT_MILLIS = 500L;
    private static final long DRAIN_POLL_MILLIS = 20L;
    private static final Duration DEFAULT_JOURNAL_POLL_INTERVAL = Duration.ofSeconds(1L);
    private static final Duration DEFAULT_SSE_HEARTBEAT_INTERVAL = Duration.ofSeconds(15L);
    private static final Duration DEFAULT_MAX_SUBSCRIPTION_LIFETIME = Duration.ofMinutes(10L);
    private static final Duration DEFAULT_RECONCILE_INTERVAL = Duration.ofSeconds(5L);
    private static final String DEFAULT_TITLE = "New session";
    private static final int MAX_CLOSED_INSTANCES = 1_024;
    private static final int MAX_DIAGNOSTIC_CHARS = 256;
    private static final int MAX_CHILD_WAIT_IDS = 32;
    private static final int DEFAULT_CHILD_WAIT_TIMEOUT_SECONDS = 30;
    private static final int MAX_CHILD_WAIT_TIMEOUT_SECONDS = 3_600;
    private static final int MAX_CHILD_WAIT_RETRIES = 3;
    private static final int RECONCILE_PAGE_SIZE = 128;
    private static final long MIN_DEADLINE_RETRY_MILLIS = 10L;
    private static final long DEADLINE_ERROR_RETRY_BASE_MILLIS = 250L;
    private static final long DEADLINE_ERROR_RETRY_MAX_MILLIS = 5_000L;
    private static final int MAX_DEADLINE_ERROR_RETRIES = 6;
    private static final String SYSTEM_CHILD_WAIT_ACTOR = "system:child-wait";
    private static final String CHILD_WAIT_OP_PREFIX = "child-wait:";
    private static final Set<String> WAIT_SUBTASKS_FIELDS =
            Set.of("childRunIds", "requireAll", "timeoutSeconds");
    private static final Set<String> BUILTIN_TOOL_NAMES = Set.of(
            AskUserTool.TOOL_NAME,
            DelegateSubtaskTool.TOOL_NAME,
            GetSubtaskResultTool.TOOL_NAME,
            WaitSubtasksTool.TOOL_NAME,
            CancelSubtaskTool.TOOL_NAME);
    private static final Set<String> STORE_CAPABILITIES =
            Set.of("session", "execution", "suspension", "journal", "maintenance");
    /** Tracks runtime instances currently open in this JVM for cross-instance claim ownership. */
    private static final Set<String> OPEN_INSTANCES = ConcurrentHashMap.newKeySet();
    /** Bounded record of recently closed runtime instances for confirmed-owner-loss detection. */
    private static final Set<String> CLOSED_INSTANCES = ConcurrentHashMap.newKeySet();

    private final RuntimeSettings settings;
    private final ModelRef model;
    private final OkHttpTransportOptions transportOptions;
    private final ProviderRegistry providerRegistry;
    private final boolean ownsProviderRegistry;
    private final CredentialResolver credentialResolver;
    private final String systemPrompt;
    private final List<PromptSection> basePromptSections;
    private final Map<String, RunProfile> profiles;
    private final String defaultProfileId;
    private final RunProfileResolver profileResolver;
    private final ProfileCeiling profileCeiling;
    private final boolean pureDynamicProfiles;
    private final ExtensionRegistry extensionRegistry;
    private final ToolCatalog baseTools;
    private final List<AgentMiddleware> middlewares;
    private final List<ToolGuardrail> guardrails;
    private final List<ContextContributor> contextContributors;
    private final TurnPlanner turnPlanner;
    private final ModelRouter modelRouter;
    private final CostEstimator costEstimator;
    private final CostPolicy costPolicy;
    private final ExecutionTraceBridge traceBridge;
    private final OperationalMetrics operationalMetrics;
    private final Duration ttftTimeout;
    private final AgentStore store;
    private final LiveEventChannel liveEventChannel;
    private final long streamEpoch;
    private final Duration journalPollInterval;
    private final Duration maxSubscriptionLifetime;
    private final AgentEventWireCodec wireCodec;
    private final EventDelivery eventDelivery;
    private final boolean ownsEventDelivery;
    private final ContextBudget contextBudget;
    private final ContextPolicy contextPolicy;
    private final TokenEstimator tokenEstimator;
    private final Integer maxTokens;
    private final Double temperature;
    private final CompactionStrategy compactionStrategy;
    private final RunBudget defaultBudget;
    private final ToolExecutionPolicy toolExecutionPolicy;
    private final LoopGuardPolicy loopGuardPolicy;
    private final PromptCachePolicy promptCachePolicy;
    private final ExecutionAdmissionPolicy admissionPolicy;
    private final ExecutionAdmissionController admissionController;
    private final PendingQueuePolicy pendingQueuePolicy;
    private final QueueDrainMode steeringMode;
    private final QueueDrainMode followUpMode;
    private final int maxTurns;
    private final ToolOutputProjector toolOutputProjector;
    private final ThinkingLevel thinkingLevel;
    private final JsonSchemaValidator schemaValidator;
    private final ApprovalPolicy approvalPolicy;
    private final Clock clock;
    private final AttachmentLimits attachmentLimits;
    private final AttachmentPolicy attachmentPolicy;
    private final Map<String, OutputContract<?>> outputContracts;
    private final SubRunPolicy subRunPolicy;
    private final boolean askUserToolEnabled;
    private final boolean subtaskToolEnabled;
    private final boolean autoRecovery;
    private final Duration recoveryInterval;
    private final int maxCachedSessions;
    private final Duration shutdownTimeout;
    private final String instanceId;
    private final Duration executingClaimLease;
    private final ExecutorService executor;
    private final ExecutorService toolExecutor;
    private final ScheduledExecutorService deadlineScheduler;
    private final ScheduledExecutorService reconcileScheduler;
    private final ScheduledThreadPoolExecutor compactionDeadlineScheduler;
    private final ConcurrentHashMap<String, ScheduledFuture<?>> scheduledDeadlines =
            new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<PendingChildDispatch<?>> pendingChildDispatches =
            new ConcurrentLinkedQueue<>();
    private final Object pendingChildLock = new Object();
    private boolean pendingChildQueueClosed;
    private int outstandingPendingChildDispatches;
    volatile Runnable pendingChildPollHook;
    private final Set<RunKey> pendingResumeKeys = ConcurrentHashMap.newKeySet();
    private final ThreadLocal<Boolean> inPendingResumeDispatch =
            ThreadLocal.withInitial(() -> Boolean.FALSE);
    private final ConcurrentLinkedQueue<RunKey> pendingResumeQueue = new ConcurrentLinkedQueue<>();
    private final AtomicInteger inFlightAdmissions = new AtomicInteger();
    private final DefaultSubRunExecutor subRunExecutor;
    private final ToolBatchPreflight toolBatchPreflight;
    private final ToolBatchExecutor toolBatchExecutor;
    private final SuspensionService suspensionService;
    private final RecoveryValidator recoveryValidator;
    private final StoredRunResultResolver resultResolver;
    private final RunReconciler runReconciler;
    private final RunDispatcher runDispatcher;
    private final RunRecoveryScanner recoveryScanner;
    private final RunEngine runEngine;
    private final ConcurrentHashMap<SessionKey, AgentSession> sessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<AgentSession, Long> sessionAccessOrder =
            new ConcurrentHashMap<>();
    private final AtomicLong accessSequence = new AtomicLong();
    private final Object sessionLifecycleLock = new Object();
    private final Object evictionLock = new Object();
    private final AtomicReference<RuntimeState> runtimeState =
            new AtomicReference<>(RuntimeState.RUNNING);
    private final AtomicBoolean workPumpRunning = new AtomicBoolean();
    private final AtomicBoolean workPumpRescan = new AtomicBoolean();

    /** Wires shared services and makes tool admission aware of each run's remaining deadline. */
    private AgentRuntime(Builder builder, ProfileResolution resolution) {
        settings = builder.settings;
        model = resolution.defaultModel();
        profiles = resolution.profiles();
        defaultProfileId = resolution.defaultProfileId();
        pureDynamicProfiles = builder.profileResolver != null;
        profileResolver = pureDynamicProfiles
                ? builder.profileResolver
                : staticProfileResolver(profiles);
        profileCeiling = builder.profileCeiling;
        credentialResolver = resolution.credentialResolver();
        transportOptions = builder.transportOptions;
        ownsProviderRegistry = builder.providerRegistry == null;
        ProviderRegistry createdProviderRegistry = null;
        EventDelivery createdEventDelivery = null;
        ExtensionRegistry createdExtensionRegistry = null;
        ExecutorService createdExecutor = null;
        ExecutorService createdToolExecutor = null;
        ScheduledThreadPoolExecutor createdDeadlineScheduler = null;
        ScheduledExecutorService createdReconcileScheduler = null;
        ScheduledThreadPoolExecutor createdCompactionDeadlineScheduler = null;
        RunRecoveryScanner createdRecoveryScanner = null;
        String resolvedInstanceId = builder.instanceId != null
                ? builder.instanceId
                : "rt-" + UUID.randomUUID();
        boolean registeredInstance = false;
        try {
            providerRegistry = ownsProviderRegistry
                    ? ProviderRegistry.createDefault(credentialResolver, transportOptions)
                    : builder.providerRegistry;
            if (ownsProviderRegistry) {
                createdProviderRegistry = providerRegistry;
            }
            systemPrompt = builder.systemPrompt;
            basePromptSections = sortedPromptSections(builder.promptSections);
            middlewares = sortedMiddlewares(builder.middlewares);
            guardrails = List.copyOf(builder.guardrails);
            contextContributors = List.copyOf(builder.contextContributors);
            turnPlanner = builder.turnPlanner;
            modelRouter = builder.modelRouter == null
                    ? FallbackModelRouter.defaults()
                    : builder.modelRouter;
            costEstimator = builder.costEstimator == null
                    ? CostEstimator.none()
                    : builder.costEstimator;
            costPolicy = builder.costPolicy;
            traceBridge = builder.traceBridge == null
                    ? ExecutionTraceBridge.noop()
                    : builder.traceBridge;
            operationalMetrics = builder.operationalMetrics == null
                    ? OperationalMetrics.noop()
                    : builder.operationalMetrics;
            ttftTimeout = builder.ttftTimeout;
            // Resolve clock before store fallback so default InMemoryAgentStore stays lease-aligned.
            store = builder.store != null ? builder.store : new InMemoryAgentStore(builder.clock);
            if (builder.eventDelivery != null) {
                if (builder.eventDelivery.runStore() != store
                        || builder.eventDelivery.journal() != store) {
                    throw new IllegalArgumentException(
                            "Borrowed eventDelivery must share the runtime store for both runStore and journal");
                }
                if (builder.liveEventChannel != null
                        && builder.liveEventChannel != builder.eventDelivery.liveEventChannel()) {
                    throw new IllegalArgumentException(
                            "Borrowed eventDelivery must share the runtime liveEventChannel");
                }
                if (builder.streamEpoch != null
                        && builder.streamEpoch != builder.eventDelivery.streamEpoch()) {
                    throw JaException.invalidArgument(
                            "streamEpoch (" + builder.streamEpoch
                                    + ") does not match borrowed eventDelivery.streamEpoch() ("
                                    + builder.eventDelivery.streamEpoch() + ")");
                }
                liveEventChannel = builder.eventDelivery.liveEventChannel();
                streamEpoch = builder.eventDelivery.streamEpoch();
            } else {
                liveEventChannel = builder.liveEventChannel == null
                        ? new InMemoryLiveEventChannel()
                        : builder.liveEventChannel;
                streamEpoch = builder.streamEpoch != null
                        ? builder.streamEpoch
                        : Math.max(1L, System.currentTimeMillis());
            }
            journalPollInterval = builder.journalPollInterval;
            maxSubscriptionLifetime = builder.maxSubscriptionLifetime != null
                    ? builder.maxSubscriptionLifetime
                    : (settings != null ? settings.sseMaxTimeout() : DEFAULT_MAX_SUBSCRIPTION_LIFETIME);
            wireCodec = new AgentEventWireCodec(new JacksonJsonCodec());
            int bufferSize = settings != null
                    ? settings.sseBufferSize()
                    : EventDelivery.DEFAULT_SUBSCRIBER_BUFFER_SIZE;
            Duration heartbeatInterval = settings != null
                    ? settings.sseHeartbeatInterval()
                    : DEFAULT_SSE_HEARTBEAT_INTERVAL;
            EventDeliveryOptions deliveryOptions = new EventDeliveryOptions(
                    bufferSize,
                    EventDelivery.DEFAULT_REPLAY_PAGE_SIZE,
                    journalPollInterval,
                    heartbeatInterval,
                    maxSubscriptionLifetime);
            ownsEventDelivery = builder.eventDelivery == null;
            if (ownsEventDelivery) {
                eventDelivery = new EventDelivery(
                        store, store, liveEventChannel, wireCodec, deliveryOptions, streamEpoch);
                createdEventDelivery = eventDelivery;
            } else {
                eventDelivery = builder.eventDelivery;
            }
            contextBudget = builder.contextBudget;
            contextPolicy = builder.contextPolicy == null
                    ? ContextPolicy.fromBudget(builder.contextBudget)
                    : builder.contextPolicy;
            tokenEstimator = builder.tokenEstimator;
            maxTokens = builder.maxTokens;
            temperature = builder.temperature;
            compactionStrategy = builder.compactionStrategy;
            defaultBudget = builder.defaultBudget;
            toolExecutionPolicy = builder.toolExecutionPolicy;
            loopGuardPolicy = builder.loopGuardPolicy;
            promptCachePolicy = builder.promptCachePolicy;
            admissionPolicy = builder.admissionPolicy;
            admissionController = new ExecutionAdmissionController(admissionPolicy, operationalMetrics);
            pendingQueuePolicy = builder.pendingQueuePolicy;
            steeringMode = builder.steeringMode;
            followUpMode = builder.followUpMode;
            maxTurns = builder.maxTurns;
            toolOutputProjector = builder.toolOutputProjector;
            thinkingLevel = builder.thinkingLevel;
            schemaValidator = builder.schemaValidator;
            approvalPolicy = builder.approvalPolicy;
            clock = builder.clock;
            attachmentLimits = builder.attachmentLimits;
            attachmentPolicy = new AttachmentPolicy(attachmentLimits);
            outputContracts = Map.copyOf(builder.outputContracts);
            subRunPolicy = builder.subRunPolicy;
            askUserToolEnabled = builder.enableAskUserTool;
            subtaskToolEnabled = builder.enableSubtaskTool;
            autoRecovery = builder.autoRecovery;
            recoveryInterval = builder.recoveryInterval;
            maxCachedSessions = builder.maxCachedSessions;
            shutdownTimeout = builder.shutdownTimeout;
            instanceId = resolvedInstanceId;
            executingClaimLease = builder.executingClaimLease;

            extensionRegistry = new ExtensionRegistry();
            createdExtensionRegistry = extensionRegistry;
            for (AgentExtension extension : builder.extensions) {
                extensionRegistry.register(extension);
            }

            executor = Executors.newThreadPerTaskExecutor(
                    Thread.ofVirtual().name("ja-run-", 0L).factory());
            createdExecutor = executor;
            toolExecutor = Executors.newThreadPerTaskExecutor(
                    Thread.ofVirtual().name("ja-tool-invoke-", 0L).factory());
            createdToolExecutor = toolExecutor;
            ScheduledThreadPoolExecutor deadlinePool = new ScheduledThreadPoolExecutor(
                    1,
                    Thread.ofPlatform().daemon(true).name("ja-deadline-", 0L).factory());
            deadlinePool.setRemoveOnCancelPolicy(true);
            deadlineScheduler = deadlinePool;
            createdDeadlineScheduler = deadlinePool;
            reconcileScheduler = Executors.newSingleThreadScheduledExecutor(
                    Thread.ofVirtual().name("ja-reconcile-", 0L).factory());
            createdReconcileScheduler = reconcileScheduler;
            compactionDeadlineScheduler = new ScheduledThreadPoolExecutor(
                    1,
                    Thread.ofPlatform().daemon(true).name("ja-compaction-deadline-", 0L).factory());
            compactionDeadlineScheduler.setRemoveOnCancelPolicy(true);
            createdCompactionDeadlineScheduler = compactionDeadlineScheduler;
            subRunExecutor = new DefaultSubRunExecutor(
                    store,
                    store,
                    createSubRunAdapter(),
                    clock,
                    instanceId,
                    executingClaimLease);
            baseTools = buildFrozenBaseTools(builder, this);
            // Validate initial base + extension catalogs and prompt sections before publishing instance id.
            extensionRegistry.currentToolCatalog(baseTools);
            extensionRegistry.currentPromptSections(basePromptSections);

            toolBatchPreflight = ToolBatchPreflight.withScopedChildWait(
                    schemaValidator,
                    approvalPolicy,
                    guardrails,
                    middlewares,
                    clock,
                    this::resolveChildWait);
            toolBatchExecutor = new ToolBatchExecutor(
                    toolOutputProjector,
                    approvalPolicy,
                    middlewares,
                    traceBridge,
                    admissionController::acquireTool,
                    clock,
                    (runKey, cancellation, remainingWait) ->
                            admissionController.acquireTool(runKey, cancellation, remainingWait));
            recoveryValidator = new RecoveryValidator(
                    profileResolver,
                    profileCeiling,
                    this::findOutputContract,
                    this::isModelRegistered,
                    this::isToolRegistered,
                    this::tools,
                    this::findPinnedOutputContract);
            resultResolver = new StoredRunResultResolver(store, this::findOutputContract);
            runReconciler = new RunReconciler(store, resultResolver);
            suspensionService = new SuspensionService(
                    store,
                    schemaValidator,
                    clock,
                    this::onSuspensionReady,
                    this::publishRunEvent,
                    subRunExecutor::evaluateChildWaitForTimeout,
                    this::cancelScheduledDeadline);
            ContextManager runContextManager = new ContextManager(tokenEstimator);
            runEngine = new RunEngine(
                    new RunEngine.Dependencies(
                            store,
                            store,
                            store,
                            providerRegistry,
                            modelRouter,
                            newRequestPlanner(runContextManager, null),
                            runContextManager,
                            compactionStrategy,
                            contextPolicy,
                            toolBatchPreflight,
                            toolBatchExecutor,
                            new io.github.kongweiguang.ja.agent.output.StructuredOutputCoordinator(),
                            middlewares,
                            approvalPolicy,
                            costEstimator,
                            admissionController,
                            traceBridge,
                            clock,
                            executingClaimLease,
                            maxTurns,
                            steeringMode,
                            followUpMode,
                            pendingQueuePolicy,
                            profileResolver,
                            profileCeiling,
                            this::tools),
                    ttftTimeout,
                    operationalMetrics);
            runDispatcher = new RunDispatcher(
                    store,
                    store,
                    runEngine,
                    admissionController,
                    traceBridge,
                    executor,
                    clock,
                    this::onRunPermitReleased);
            recoveryScanner = new RunRecoveryScanner(
                    store,
                    store,
                    store,
                    suspensionService,
                    recoveryValidator,
                    instanceId,
                    executingClaimLease,
                    recoveryInterval,
                    shutdownTimeout,
                    128,
                    clock,
                    admissionController,
                    this::dispatchAdvance,
                    this::logRecoveryRejection,
                    operationalMetrics,
                    inFlightAdmissions::incrementAndGet,
                    inFlightAdmissions::decrementAndGet);
            createdRecoveryScanner = recoveryScanner;
            operationalMetrics.bindActiveSseSubscriptions(eventDelivery::activeSubscriptionCount);
            // Tracks recovery candidates skipped during the most recent scan.
            operationalMetrics.bindRecoveryBacklog(recoveryScanner::lastBacklogCount);

            OPEN_INSTANCES.add(instanceId);
            CLOSED_INSTANCES.remove(instanceId);
            registeredInstance = true;
            startReconcileLoop();
            reconcileOpenChildWaits();
            if (autoRecovery) {
                recoveryScanner.start();
            }
        } catch (Throwable error) {
            if (registeredInstance) {
                OPEN_INSTANCES.remove(resolvedInstanceId);
            }
            if (createdRecoveryScanner != null) {
                RunRecoveryScanner scannerToClose = createdRecoveryScanner;
                closeQuietly("recoveryScanner", () -> scannerToClose.close(Duration.ZERO));
            }
            if (createdCompactionDeadlineScheduler != null) {
                createdCompactionDeadlineScheduler.shutdownNow();
            }
            if (createdReconcileScheduler != null) {
                createdReconcileScheduler.shutdownNow();
            }
            if (createdDeadlineScheduler != null) {
                createdDeadlineScheduler.shutdownNow();
            }
            if (createdToolExecutor != null) {
                createdToolExecutor.shutdownNow();
            }
            if (createdExecutor != null) {
                createdExecutor.shutdownNow();
            }
            if (createdExtensionRegistry != null) {
                closeQuietly("extensionRegistry", createdExtensionRegistry::closeOwned);
            }
            if (createdEventDelivery != null) {
                closeQuietly("eventDelivery", createdEventDelivery::close);
            }
            if (createdProviderRegistry != null) {
                closeQuietly("providerRegistry", createdProviderRegistry::close);
            }
            throw error;
        }
    }

    /** Creates a runtime builder populated with deterministic local defaults. */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Computes a deterministic SHA-256 fingerprint for a {@link RunProfile} by delegating directly
     * to {@link RunFingerprints#profile(RunProfile)}.
     */
    public static String profileFingerprint(RunProfile profile) {
        return RunFingerprints.profile(profile);
    }

    /** Adapts the immutable static profile map to the same resolver SPI used by dynamic mode. */
    private static RunProfileResolver staticProfileResolver(Map<String, RunProfile> profiles) {
        Map<String, RunProfile> snapshot = Map.copyOf(profiles);
        return new RunProfileResolver() {
            @Override
            public Optional<RunProfile> resolve(SessionKey sessionKey, String profileId) {
                Objects.requireNonNull(sessionKey, "sessionKey");
                if (profileId == null || profileId.isBlank()) {
                    return Optional.empty();
                }
                return Optional.ofNullable(snapshot.get(profileId));
            }
        };
    }

    /** Opens a new session in the default tenant and user partitions. */
    public AgentSession openSession() {
        return openSession(SessionKey.of(UUID.randomUUID().toString()));
    }

    /**
     * Opens or creates one session and caches its facade under {@link #maxCachedSessions()},
     * evicting only idle facades while pinning active, suspended, unknown, or compacting sessions.
     */
    public AgentSession openSession(SessionKey key) {
        ensureOpen();
        Objects.requireNonNull(key, "key");
        return openSessionInternal(key);
    }

    /**
     * Opens or creates the session facade for a child run that already passed the runtime drain
     * barrier and was durably admitted, allowing dispatch handoff to finish if {@code DRAINING}
     * starts concurrently while still rejecting {@code CLOSING}/{@code CLOSED}.
     */
    AgentSession openSessionForAdmittedChild(SessionKey key) {
        ensureSessionStateAllowed(true);
        Objects.requireNonNull(key, "key");
        return openSessionInternal(key, false, true);
    }

    /** Opens and pins a child session facade so cache eviction cannot steal it before permit handoff. */
    AgentSession openPinnedSessionForAdmittedChild(SessionKey key) {
        ensureSessionStateAllowed(true);
        Objects.requireNonNull(key, "key");
        return openSessionInternal(key, true, true);
    }

    /** Opens and pins an existing durable session facade for resume/wakeup without eviction races. */
    private Optional<AgentSession> openPinnedSessionForResume(SessionKey key) {
        if (isNotAccepting()) {
            return Optional.empty();
        }
        if (store.find(key).isEmpty()) {
            return Optional.empty();
        }
        try {
            return Optional.of(openSessionInternal(key, true, false));
        } catch (JaException error) {
            if (error.errorCode() == JaErrorCode.EXECUTION_REJECTED && isNotAccepting()) {
                return Optional.empty();
            }
            throw error;
        }
    }

    /** Shared session facade lookup/creation helper keeping cache LRU accounting consistent. */
    private AgentSession openSessionInternal(SessionKey key) {
        return openSessionInternal(key, false, false);
    }

    /** Shared session facade lookup/creation helper with optional atomic eviction pinning. */
    private AgentSession openSessionInternal(
            SessionKey key, boolean pinForAdmission, boolean allowDraining) {
        for (int attempt = 0; attempt < 4; attempt++) {
            AgentSession session = sessions.get(key);
            if (session != null) {
                ensureSessionStateAllowed(allowDraining);
                touchSession(session);
            } else {
                SessionKey canonicalKey = resolveOrCreateSessionKey(key, allowDraining);
                session = publishSessionIfOpen(key, canonicalKey, allowDraining);
            }
            if (pinForAdmission && !session.tryPinForAdmission()) {
                sessions.remove(key, session);
                continue;
            }
            try {
                evictIdleSessionsIfNeeded(key);
            } catch (RuntimeException error) {
                if (pinForAdmission) {
                    session.unpinForAdmission();
                }
                throw error;
            }
            return session;
        }
        throw JaException.runAdmissionOutcomeUnknown(
                "Session '" + key.sessionId() + "' remained closing during admission handoff",
                null);
    }

    /** Verifies the runtime state permits publishing or reusing a session facade. */
    private void ensureSessionStateAllowed(boolean allowDraining) {
        RuntimeState current = runtimeState.get();
        if (current == RuntimeState.CLOSING || current == RuntimeState.CLOSED) {
            throw JaException.executionRejected("Agent runtime is " + current);
        }
        if (!allowDraining && current != RuntimeState.RUNNING) {
            throw JaException.executionRejected("Agent runtime is " + current);
        }
    }

    /** Resolves or creates the durable session key outside {@code sessionLifecycleLock}. */
    private SessionKey resolveOrCreateSessionKey(SessionKey requested, boolean allowDraining) {
        Optional<SessionSnapshot> existing = store.find(requested);
        if (existing.isEmpty()) {
            ensureSessionStateAllowed(allowDraining);
            try {
                store.create(requested, DEFAULT_TITLE, Map.of());
                return requested;
            } catch (SessionConflictException conflict) {
                existing = store.find(requested);
                if (existing.isEmpty()) {
                    throw conflict;
                }
            }
        }
        if (!existing.get().key().equals(requested)) {
            throw new SessionConflictException(
                    requested.sessionId(),
                    "Session identity is already bound to a different tenant or user");
        }
        return existing.get().key();
    }

    /** Atomically publishes a session facade only if shutdown teardown has not begun. */
    private AgentSession publishSessionIfOpen(
            SessionKey key, SessionKey canonicalKey, boolean allowDraining) {
        synchronized (sessionLifecycleLock) {
            ensureSessionStateAllowed(allowDraining);
            AgentSession session = sessions.computeIfAbsent(
                    key, ignored -> new AgentSession(canonicalKey, sessionDependencies()));
            touchSession(session);
            return session;
        }
    }

    /** Returns an existing session facade by full tenant-scoped identity. */
    public AgentSession getSession(SessionKey key) {
        ensureOpen();
        Objects.requireNonNull(key, "key");
        AgentSession cached = sessions.get(key);
        if (cached != null) {
            touchSession(cached);
            return cached;
        }
        SessionSnapshot snapshot = store.find(key)
                .orElseThrow(() -> new SessionNotFoundException(key.sessionId()));
        if (!snapshot.key().equals(key)) {
            throw new SessionConflictException(
                    key.sessionId(), "Session identity mismatch for requested tenant or user");
        }
        AgentSession session = publishSessionIfOpen(key, snapshot.key(), false);
        evictIdleSessionsIfNeeded(key);
        return session;
    }

    /** Returns an existing session facade by default-tenant session id only. */
    public AgentSession getSession(String sessionId) {
        return getSession(SessionKey.of(sessionId));
    }

    /** Returns an existing session facade when present by full tenant-scoped identity. */
    public Optional<AgentSession> findSession(SessionKey key) {
        ensureOpen();
        Objects.requireNonNull(key, "key");
        AgentSession cached = sessions.get(key);
        if (cached != null) {
            ensureOpen();
            touchSession(cached);
            return Optional.of(cached);
        }
        Optional<SessionSnapshot> snapshot = store.find(key);
        if (snapshot.isEmpty()) {
            return Optional.empty();
        }
        if (!snapshot.get().key().equals(key)) {
            throw new SessionConflictException(
                    key.sessionId(), "Session identity mismatch for requested tenant or user");
        }
        AgentSession session = publishSessionIfOpen(key, snapshot.get().key(), false);
        evictIdleSessionsIfNeeded(key);
        return Optional.of(session);
    }

    /** Returns an existing session facade by default-tenant session id only. */
    public Optional<AgentSession> findSession(String sessionId) {
        return findSession(SessionKey.of(sessionId));
    }

    /** Lists session headers within one tenant/user partition through the configured store. */
    public List<SessionSnapshot> listSessions(String tenantId, String userId, int limit, int offset) {
        ensureOpen();
        return store.listSessions(tenantId, userId, limit, offset);
    }

    /** Lists session headers across all partitions through the maintenance store port. */
    public List<SessionSnapshot> listAllSessions(int limit, int offset) {
        ensureOpen();
        return store.listAllSessions(limit, offset);
    }

    /** Closes a cached facade and permanently purges the idle session from the durable store. */
    public void deleteSession(SessionKey key) {
        ensureOpen();
        Objects.requireNonNull(key, "key");
        AgentSession session = sessions.remove(key);
        if (session != null) {
            sessionAccessOrder.remove(session);
            session.close();
        }
        store.purge(key);
    }

    /** Closes and deletes only the default-tenant session with this id. */
    public void deleteSession(String sessionId) {
        deleteSession(SessionKey.of(sessionId));
    }

    /** Atomically refreshes one registered extension snapshot for subsequent turns. */
    public void refreshExtension(String extensionId) {
        ensureOpen();
        extensionRegistry.refresh(extensionId);
    }

    /** Atomically refreshes all registered extension snapshots for subsequent turns. */
    public void refreshAllExtensions() {
        ensureOpen();
        extensionRegistry.refreshAll();
    }

    /**
     * Builds a redacted, read-only diagnostic snapshot of profiles, tools, extensions, store and
     * model capabilities, and active session/run counts without leaking credentials or prompts.
     */
    public RuntimeDescription describe() {
        ExtensionRegistry.CatalogView view = extensionRegistry.currentView();
        List<RuntimeDescription.ProfileSummary> profileSummaries = profiles.values().stream()
                .map(profile -> new RuntimeDescription.ProfileSummary(
                        profile.id(),
                        profile.displayName(),
                        profile.defaultModel().provider(),
                        profile.defaultModel().model(),
                        profile.candidateModels().stream()
                                .map(ref -> ref.provider() + ":" + ref.model())
                                .toList(),
                        profile.allowedTools(),
                        profile.mcpServerIds(),
                        profile.defaultOutputContractId() != null))
                .toList();

        List<RuntimeDescription.ToolSummary> toolSummaries = new ArrayList<>();
        for (AgentTool tool : baseTools.tools()) {
            String name = tool.definition().name();
            String source = BUILTIN_TOOL_NAMES.contains(name) ? "builtin" : "local";
            toolSummaries.add(new RuntimeDescription.ToolSummary(
                    name,
                    tool.definition().description(),
                    source,
                    tool.flags().requiresApproval(),
                    tool.flags().readOnly()));
        }
        for (AgentTool tool : view.tools()) {
            String name = tool.definition().name();
            toolSummaries.add(new RuntimeDescription.ToolSummary(
                    name,
                    tool.definition().description(),
                    "extension",
                    tool.flags().requiresApproval(),
                    tool.flags().readOnly()));
        }

        Map<String, String> modelCapabilities = new LinkedHashMap<>();
        recordModelCapabilities(modelCapabilities, model);
        for (RunProfile profile : profiles.values()) {
            recordModelCapabilities(modelCapabilities, profile.defaultModel());
            for (ModelRef candidate : profile.candidateModels()) {
                recordModelCapabilities(modelCapabilities, candidate);
            }
        }

        int activeSessions = 0;
        for (AgentSession session : sessions.values()) {
            if (!session.isIdle()) {
                activeSessions++;
            }
        }
        int activeRuns = admissionController.activeGlobalRuns();

        return new RuntimeDescription(
                instanceId,
                VERSION,
                profileSummaries,
                toolSummaries,
                extensionRegistry.summaries(),
                STORE_CAPABILITIES,
                modelCapabilities,
                activeSessions,
                activeRuns);
    }

    /**
     * Validates local runtime configuration, providers, profiles, tool catalogs, and contracts
     * without making any remote or paid model calls.
     */
    public ValidationReport validate() {
        List<ValidationIssue> issues = new ArrayList<>();
        if (runtimeState.get() != RuntimeState.RUNNING) {
            issues.add(ValidationIssue.error(
                    "RUNTIME_NOT_RUNNING",
                    "runtime",
                    "Agent runtime state is " + runtimeState.get(),
                    "Build a new AgentRuntime instance before starting runs"));
            return new ValidationReport(issues);
        }
        if (!pureDynamicProfiles && !profiles.containsKey(defaultProfileId)) {
            issues.add(ValidationIssue.error(
                    "DEFAULT_PROFILE_MISSING",
                    "defaultProfileId",
                    "Default profile '" + defaultProfileId + "' is not registered",
                    "Register the profile or update defaultProfile(...)"));
        }
        Set<String> availableTools = new HashSet<>();
        try {
            ToolCatalog merged = extensionRegistry.currentToolCatalog(baseTools);
            for (AgentTool tool : merged.tools()) {
                availableTools.add(tool.definition().name());
            }
        } catch (RuntimeException error) {
            issues.add(ValidationIssue.error(
                    "TOOL_CATALOG_INVALID",
                    "tools",
                    safeMessage(error),
                    "Resolve duplicate or reserved tool names across base and extension catalogs"));
        }
        try {
            extensionRegistry.currentPromptSections(basePromptSections);
        } catch (RuntimeException error) {
            issues.add(ValidationIssue.error(
                    "PROMPT_SECTION_DUPLICATE",
                    "promptSections",
                    safeMessage(error),
                    "Assign unique names to all base and extension prompt sections"));
        }
        for (RunProfile profile : profiles.values()) {
            validateProfile(profile, availableTools, issues);
        }
        if (compactionStrategy instanceof DefaultCompactionStrategy defaultCompaction
                && defaultCompaction.summaryGenerator() instanceof ModelSummaryGenerator modelSummary) {
            validateModelWithProvider(
                    modelSummary.model(),
                    modelSummary.provider(),
                    "compaction.summaryModel",
                    issues);
        }
        if (shutdownTimeout.isZero()) {
            issues.add(ValidationIssue.warning(
                    "SHUTDOWN_TIMEOUT_ZERO",
                    "shutdownTimeout",
                    "shutdownTimeout is zero; active sessions will be detached immediately on close",
                    "Configure a positive shutdownTimeout for graceful termination"));
        }
        return new ValidationReport(issues);
    }

    /** Creates a {@link RequestPlanner} bound to a session's context manager and run budget reserver. */
    public RequestPlanner newRequestPlanner(
            ContextManager contextManager, BudgetReserver budgetReserver) {
        Objects.requireNonNull(contextManager, "contextManager");
        return new RequestPlanner(
                providerRegistry,
                attachmentPolicy,
                tokenEstimator,
                contextManager,
                contextPolicy,
                sessionKey -> reference -> {
                    io.github.kongweiguang.ja.agent.session.attachment.StoredAttachment stored = store
                            .findAttachment(sessionKey, reference.attachmentId())
                            .orElseThrow(() -> JaException.protocolError(
                                    "Stored attachment is missing: " + reference.attachmentId()));
                    String base64 = java.util.Base64.getEncoder().encodeToString(stored.content());
                    return switch (reference.modality()) {
                        case IMAGE -> new io.github.kongweiguang.ja.ai.model.ImageContent(
                                base64, reference.mimeType());
                        case PDF, TEXT_DOCUMENT ->
                                new io.github.kongweiguang.ja.ai.model.DocumentContent(
                                        base64, reference.mimeType(), reference.fileName());
                        default -> throw JaException.protocolError(
                                "Unsupported stored attachment modality: " + reference.modality());
                    };
                },
                turnPlanner,
                () -> extensionRegistry.currentContextContributors(contextContributors),
                middlewares,
                modelRouter,
                budgetReserver,
                null);
    }

    /** Returns the merged tool catalog reflecting the latest atomic extension snapshot. */
    public ToolCatalog tools() {
        return extensionRegistry.currentToolCatalog(baseTools);
    }

    /** Returns the immutable base tool catalog containing local and built-in tools. */
    public ToolCatalog baseTools() {
        return baseTools;
    }

    /**
     * Returns the run-scoped effective tool definitions after applying the sub-run allowlist.
     *
     * <p>Child runs ({@code depth > 0}) only see tools allowed by {@link SubRunPolicy}; top-level
     * runs see the full merged catalog snapshot captured once for the request.
     */
    public List<ToolDefinition> effectiveToolDefinitions(int depth) {
        ToolCatalog snapshot = tools();
        if (depth <= 0) {
            return snapshot.definitions();
        }
        SubRunPolicy policy = subRunPolicy;
        return snapshot.tools().stream()
                .filter(tool -> policy.isToolAllowed(tool.definition().name()))
                .map(AgentTool::definition)
                .toList();
    }

    /** Returns whether {@code toolName} is permitted for a run at the given sub-run depth. */
    public boolean isToolAllowedForDepth(String toolName, int depth) {
        if (depth <= 0) {
            return true;
        }
        return subRunPolicy.isToolAllowed(toolName);
    }

    /** Returns the atomic extension registry backing dynamic catalog refreshes and cleanup. */
    public ExtensionRegistry extensionRegistry() {
        return extensionRegistry;
    }

    /** Returns registered extensions in composition order. */
    public List<AgentExtension> extensions() {
        return extensionRegistry.extensions();
    }

    /** Returns the immutable framework-neutral settings snapshot, when configured. */
    public RuntimeSettings settings() {
        return settings;
    }

    /** Returns the immutable registered profile map keyed by profile identifier. */
    public Map<String, RunProfile> profiles() {
        return profiles;
    }

    /** Returns the identifier of the default profile used when a run omits {@code profileId}. */
    public String defaultProfileId() {
        return defaultProfileId;
    }

    /**
     * Returns the static default profile, or {@code null} in pure dynamic mode.
     *
     * <p>Callers with a {@link SessionKey} must use {@link #resolveProfile(SessionKey, String)}
     * so dynamic profiles retain tenant and user scope.
     */
    public RunProfile defaultProfile() {
        return profiles.get(defaultProfileId);
    }

    /**
     * Resolves a static {@link RunProfile} by identifier without inventing a session scope.
     *
     * <p>Pure dynamic mode returns {@link Optional#empty()} here; use the session-scoped method.
     */
    public Optional<RunProfile> findProfile(String profileId) {
        if (profileId == null || profileId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(profiles.get(profileId));
    }

    /** Resolves the active profile in the supplied tenant/user/session scope. */
    public Optional<RunProfile> resolveProfile(SessionKey sessionKey, String profileId) {
        Objects.requireNonNull(sessionKey, "sessionKey");
        String effectiveId = profileId == null || profileId.isBlank()
                ? defaultProfileId
                : profileId;
        return profileResolver.resolve(sessionKey, effectiveId);
    }

    /** Resolves an exact historical version and fingerprint without a default-profile fallback. */
    public Optional<RunProfile> resolveProfileForRecovery(
            SessionKey sessionKey, String profileId, String version, String expectedFingerprint) {
        Objects.requireNonNull(sessionKey, "sessionKey");
        if (profileId == null || profileId.isBlank()
                || version == null || version.isBlank()
                || expectedFingerprint == null || expectedFingerprint.isBlank()) {
            throw JaException.invalidArgument(
                    "profileId, version, and expectedFingerprint are required for recovery");
        }
        return profileResolver.resolveForRecovery(
                sessionKey, profileId, version, expectedFingerprint);
    }

    /** Returns the runtime-wide profile ceiling applied at admission and during live checks. */
    public ProfileCeiling profileCeiling() {
        return profileCeiling;
    }

    /** Returns a redacted summary for an active scoped profile, or empty when absent/revoked. */
    public Optional<RuntimeDescription.ProfileSummary> describeProfile(
            SessionKey sessionKey, String profileId) {
        return resolveProfile(sessionKey, profileId).map(AgentRuntime::summarizeProfile);
    }

    /**
     * Validates one scoped dynamic or static profile without making remote model calls.
     *
     * <p>Resolver outages and revocation are reported as diagnostics rather than being converted
     * into an allow-all fallback. Model, tool, MCP-origin, provider, and contract checks all use
     * the same runtime registries as execution.
     */
    public ValidationReport validateProfile(SessionKey sessionKey, String profileId) {
        Objects.requireNonNull(sessionKey, "sessionKey");
        String effectiveId = profileId == null || profileId.isBlank()
                ? defaultProfileId
                : profileId;
        List<ValidationIssue> issues = new ArrayList<>();
        Optional<RunProfile> resolved;
        try {
            resolved = resolveProfile(sessionKey, effectiveId);
        } catch (RuntimeException error) {
            issues.add(ValidationIssue.error(
                    "PROFILE_RESOLVER_UNAVAILABLE",
                    "profileId",
                    "Profile resolver failed for '" + effectiveId + "': " + safeMessage(error),
                    "Restore the resolver or retry after its transient failure clears"));
            return new ValidationReport(issues);
        }
        if (resolved.isEmpty()) {
            issues.add(ValidationIssue.error(
                    "PROFILE_MISSING",
                    "profileId",
                    "Run profile '" + effectiveId + "' is absent or revoked",
                    "Register or activate the profile in the supplied session scope"));
            return new ValidationReport(issues);
        }

        RunProfile profile = resolved.get();
        String prefix = "profiles." + profile.id();
        for (int index = 0; index < profile.candidateModels().size(); index++) {
            ModelRef candidate = profile.candidateModels().get(index);
            String field = prefix + ".candidateModels[" + index + "]";
            if (!profileCeiling.permitsModel(candidate)) {
                issues.add(ValidationIssue.error(
                        "MODEL_NOT_ALLOWED",
                        field,
                        "Model '" + candidate.model() + "' is outside the runtime profile ceiling",
                        "Remove the model or widen the explicitly authorized ceiling"));
            }
            if (index == 0 || !candidate.equals(profile.defaultModel())) {
                validateModel(candidate, field, issues);
            }
        }
        if (!profile.toolScope().isSubsetOf(profileCeiling.toolScope())) {
            issues.add(ValidationIssue.error(
                    "TOOL_NOT_ALLOWED",
                    prefix + ".toolScope",
                    "Profile tool scope exceeds the runtime ceiling",
                    "Narrow the profile tool scope or update the ceiling explicitly"));
        }
        if (!profile.mcpServerScope().isSubsetOf(profileCeiling.mcpServerScope())) {
            issues.add(ValidationIssue.error(
                    "MCP_SERVER_NOT_ALLOWED",
                    prefix + ".mcpServerScope",
                    "Profile MCP server scope exceeds the runtime ceiling",
                    "Narrow the profile MCP scope or update the ceiling explicitly"));
        }
        if (profile.defaultOutputContractId() != null
                && !outputContracts.containsKey(profile.defaultOutputContractId())) {
            issues.add(ValidationIssue.error(
                    "OUTPUT_CONTRACT_NOT_FOUND",
                    prefix + ".defaultOutputContractId",
                    "Output contract '" + profile.defaultOutputContractId()
                            + "' is not registered",
                    "Register the contract via outputContract(...) or clear the default"));
        }

        try {
            ToolCatalog catalog = tools();
            Set<String> available = new HashSet<>();
            for (AgentTool tool : catalog.tools()) {
                String name = tool.definition().name();
                available.add(name);
                if (profile.isToolAllowed(name) && !profile.permits(tool)) {
                    issues.add(ValidationIssue.error(
                            "TOOL_NOT_ALLOWED",
                            prefix + ".toolScope",
                            "Tool '" + name + "' has an origin denied by the profile MCP scope",
                            "Authorize the originating MCP server or remove the tool"));
                }
                if (profileCeiling.toolScope().permits(name)
                        && !profileCeiling.permits(name, tool.origin())) {
                    issues.add(ValidationIssue.error(
                            "MCP_SERVER_NOT_ALLOWED",
                            prefix + ".mcpServerScope",
                            "Tool '" + name + "' has an origin denied by the runtime ceiling",
                            "Authorize the originating MCP server in the ceiling"));
                }
            }
            for (String toolName : profile.allowedTools()) {
                if (!available.contains(toolName)) {
                    issues.add(ValidationIssue.error(
                            "TOOL_NOT_ALLOWED",
                            prefix + ".allowedTools",
                            "Allowed tool '" + toolName + "' is not registered",
                            "Register the tool or remove it from the profile scope"));
                }
            }
        } catch (RuntimeException error) {
            issues.add(ValidationIssue.error(
                    "TOOL_CATALOG_INVALID",
                    "tools",
                    safeMessage(error),
                    "Resolve duplicate or reserved tool names across runtime catalogs"));
        }
        return new ValidationReport(issues);
    }

    /** Returns the default model route, or {@code null} when pure dynamic mode omits one. */
    public ModelRef model() {
        return model;
    }

    /** Returns the open provider registry. */
    public ProviderRegistry providerRegistry() {
        return providerRegistry;
    }

    /** Returns the credential resolution port. */
    public CredentialResolver credentialResolver() {
        return credentialResolver;
    }

    /** Returns the base system prompt. */
    public String systemPrompt() {
        return systemPrompt;
    }

    /** Returns merged named prompt sections reflecting the latest atomic extension snapshot. */
    public List<PromptSection> promptSections() {
        return extensionRegistry.currentPromptSections(basePromptSections);
    }

    /** Returns immutable base prompt sections registered directly on the runtime builder. */
    public List<PromptSection> basePromptSections() {
        return basePromptSections;
    }

    /** Returns the stably sorted middleware chain. */
    public List<AgentMiddleware> middlewares() {
        return middlewares;
    }

    /** Returns preflight guardrails in registration order. */
    public List<ToolGuardrail> guardrails() {
        return guardrails;
    }

    /** Returns registered dynamic context contributors in registration order. */
    public List<ContextContributor> contextContributors() {
        return contextContributors;
    }

    /** Returns the optional per-turn planning hook. */
    public Optional<TurnPlanner> turnPlanner() {
        return Optional.ofNullable(turnPlanner);
    }

    /** Returns the configured model router. */
    public ModelRouter modelRouter() {
        return modelRouter;
    }

    /** Returns the configured cost estimator. */
    public CostEstimator costEstimator() {
        return costEstimator;
    }

    /** Returns the explicit pricing-strictness cost policy configured on this runtime. */
    public CostPolicy costPolicy() {
        return costPolicy;
    }

    /** Returns the HTTP transport options used when this runtime owns its default provider registry. */
    public OkHttpTransportOptions transportOptions() {
        return transportOptions;
    }

    /** Returns the monotonic stream epoch assigned to this runtime instance. */
    public long streamEpoch() {
        return streamEpoch;
    }

    /** Returns the journal catch-up poll interval passed into {@link EventDeliveryOptions}. */
    public Duration journalPollInterval() {
        return journalPollInterval;
    }

    /** Returns the maximum SSE subscription lifetime passed into {@link EventDeliveryOptions}. */
    public Duration maxSubscriptionLifetime() {
        return maxSubscriptionLifetime;
    }

    /** Returns the default pending steering/follow-up queue bounds. */
    public PendingQueuePolicy pendingQueuePolicy() {
        return pendingQueuePolicy;
    }

    /** Returns the optional default sampling temperature override. */
    public Double temperature() {
        return temperature;
    }

    /** Returns the current node-local lifecycle state of this runtime. */
    public RuntimeState state() {
        return runtimeState.get();
    }

    /** Returns the framework-neutral execution trace propagation bridge. */
    public ExecutionTraceBridge traceBridge() {
        return traceBridge;
    }

    /** Returns the framework-neutral operational metrics SPI wired into this runtime. */
    public OperationalMetrics operationalMetrics() {
        return operationalMetrics;
    }

    /** Returns the optional time-to-first-token (TTFT) ceiling enforced on streamed model calls. */
    public Duration ttftTimeout() {
        return ttftTimeout;
    }

    /** Returns the unified durable agent store implementing all five persistence ports. */
    public AgentStore store() {
        return store;
    }

    /** Returns the transient live event channel backing real-time streaming subscribers. */
    public LiveEventChannel liveEventChannel() {
        return liveEventChannel;
    }

    /** Returns the shared redacted wire codec reused directly by Spring and Solon starters. */
    public AgentEventWireCodec wireCodec() {
        return wireCodec;
    }

    /** Returns the shared dual-cursor event delivery engine reused by Spring and Solon starters. */
    public EventDelivery eventDelivery() {
        return eventDelivery;
    }

    /** Returns the context budget. */
    public ContextBudget contextBudget() {
        return contextBudget;
    }

    /** Returns the unified context-management policy. */
    public ContextPolicy contextPolicy() {
        return contextPolicy;
    }

    /** Returns the configured token estimator. */
    public TokenEstimator tokenEstimator() {
        return tokenEstimator;
    }

    /** Returns the optional explicit model output token cap. */
    public Integer maxTokens() {
        return maxTokens;
    }

    /** Returns the compaction strategy. */
    public CompactionStrategy compactionStrategy() {
        return compactionStrategy;
    }

    /** Returns the default cumulative run budget. */
    public RunBudget defaultBudget() {
        return defaultBudget;
    }

    /** Returns the default tool execution policy. */
    public ToolExecutionPolicy toolExecutionPolicy() {
        return toolExecutionPolicy;
    }

    /** Returns the default loop-guard policy. */
    public LoopGuardPolicy loopGuardPolicy() {
        return loopGuardPolicy;
    }

    /** Returns the default provider-neutral prompt-cache policy. */
    public PromptCachePolicy promptCachePolicy() {
        return promptCachePolicy;
    }

    /** Returns the execution concurrency admission policy. */
    public ExecutionAdmissionPolicy admissionPolicy() {
        return admissionPolicy;
    }

    /** Returns the runtime-scoped concurrency admission controller. */
    public ExecutionAdmissionController admissionController() {
        return admissionController;
    }

    /** Returns the inner-loop steering drain mode. */
    public QueueDrainMode steeringMode() {
        return steeringMode;
    }

    /** Returns the outer-loop follow-up drain mode. */
    public QueueDrainMode followUpMode() {
        return followUpMode;
    }

    /** Returns the explicit circuit-breaker turn limit. */
    public int maxTurns() {
        return maxTurns;
    }

    /** Returns the tool output projection strategy. */
    public ToolOutputProjector toolOutputProjector() {
        return toolOutputProjector;
    }

    /** Returns the default reasoning level. */
    public ThinkingLevel thinkingLevel() {
        return thinkingLevel;
    }

    /** Returns the JSON Schema validation port. */
    public JsonSchemaValidator schemaValidator() {
        return schemaValidator;
    }

    /** Returns the frozen approval policy. */
    public ApprovalPolicy approvalPolicy() {
        return approvalPolicy;
    }

    /** Returns the server clock used for durable timestamps and leases. */
    public Clock clock() {
        return clock;
    }

    /** Returns configured attachment limits. */
    public AttachmentLimits attachmentLimits() {
        return attachmentLimits;
    }

    /** Returns the attachment validation policy. */
    public AttachmentPolicy attachmentPolicy() {
        return attachmentPolicy;
    }

    /** Returns the immutable registered structured-output contracts. */
    public Map<String, OutputContract<?>> outputContracts() {
        return outputContracts;
    }

    /** Resolves one registered structured-output contract by its stable identity. */
    public Optional<OutputContract<?>> findOutputContract(String contractId) {
        if (contractId == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(outputContracts.get(contractId));
    }

    /** Returns the frozen sub-run policy. */
    public SubRunPolicy subRunPolicy() {
        return subRunPolicy;
    }

    /** Returns whether the built-in {@code ask_user} tool is exposed. */
    public boolean askUserToolEnabled() {
        return askUserToolEnabled;
    }

    /** Returns whether the built-in subtask tools are exposed. */
    public boolean subtaskToolEnabled() {
        return subtaskToolEnabled;
    }

    /** Returns whether background recovery scanning starts automatically. */
    public boolean autoRecovery() {
        return autoRecovery;
    }

    /** Returns the configured recovery scan interval. */
    public Duration recoveryInterval() {
        return recoveryInterval;
    }

    /** Returns the maximum number of idle session facades retained in memory. */
    public int maxCachedSessions() {
        return maxCachedSessions;
    }

    /** Returns the runtime-scoped sub-run executor. */
    public SubRunExecutor subRunExecutor() {
        return subRunExecutor;
    }

    /** Returns the runtime-scoped suspension service. */
    public SuspensionService suspensionService() {
        return suspensionService;
    }

    /** Returns the single pre-claim recovery validator shared across all resume paths. */
    RecoveryValidator recoveryValidator() {
        return recoveryValidator;
    }

    /** Returns the optional background recovery scanner (usable directly via {@code scanOnce()}). */
    RunRecoveryScanner recoveryScanner() {
        return recoveryScanner;
    }

    /** Returns the shared preflight evaluator for tool batches. */
    ToolBatchPreflight toolBatchPreflight() {
        return toolBatchPreflight;
    }

    /** Returns the shared tool batch executor. */
    ToolBatchExecutor toolBatchExecutor() {
        return toolBatchExecutor;
    }

    /**
     * Triggers one bounded recovery scan cycle, returning the number of recovered runs or
     * {@code 0} when unavailable.
     */
    public int recoverOnce() {
        return recoveryScanner == null ? 0 : recoveryScanner.scanOnce().claimedRuns();
    }

    /** Returns a snapshot of currently cached open session facades. */
    public List<AgentSession> cachedSessions() {
        return List.copyOf(sessions.values());
    }

    /** Returns the finite shutdown deadline applied by runtime closure. */
    public Duration shutdownTimeout() {
        return shutdownTimeout;
    }

    /** Returns the immutable identity uniquely distinguishing this runtime instance. */
    public String instanceId() {
        return instanceId;
    }

    /** Returns the lease duration after which an unrenewed claim is considered orphaned. */
    public Duration executingClaimLease() {
        return executingClaimLease;
    }

    /** Returns whether another runtime instance with this identity is open in this JVM. */
    public static boolean isInstanceOpen(String ownerId) {
        return ownerId != null && OPEN_INSTANCES.contains(ownerId);
    }

    /** Returns whether a runtime instance with this identity was explicitly closed in this JVM. */
    public static boolean isInstanceClosed(String ownerId) {
        return ownerId != null && CLOSED_INSTANCES.contains(ownerId);
    }

    /**
     * Enters {@link RuntimeState#DRAINING}, stops accepting new runs, resumes, and recovery claims,
     * and waits up to {@code timeout} for in-flight runs and tools to finish or park cleanly.
     */
    public DrainResult drain(Duration timeout) {
        Objects.requireNonNull(timeout, "timeout");
        if (timeout.isNegative()) {
            throw JaException.invalidArgument("timeout cannot be negative");
        }
        long startNanos = System.nanoTime();
        RuntimeState current = runtimeState.get();
        if (current == RuntimeState.CLOSING || current == RuntimeState.CLOSED) {
            int activeRuns = admissionController.activeGlobalRuns();
            int remainingTools = admissionController.activeGlobalTools();
            return new DrainResult(
                    activeRuns == 0 && remainingTools == 0,
                    activeRuns,
                    remainingTools,
                    Duration.ZERO);
        }
        runtimeState.compareAndSet(RuntimeState.RUNNING, RuntimeState.DRAINING);
        recoveryScanner.pause();
        long budgetNanos = nanosSaturated(timeout);
        while (true) {
            // Read monotonically along the handoff chain (admission -> pending child -> active run -> tool)
            // so a concurrent transition between stages cannot produce a false drained=true snapshot.
            int admissions = inFlightAdmissions.get();
            int pendingChildren;
            synchronized (pendingChildLock) {
                pendingChildren = outstandingPendingChildDispatches;
            }
            int activeRuns = admissionController.activeGlobalRuns();
            int remainingTools = admissionController.activeGlobalTools();
            if (admissions == 0 && pendingChildren == 0 && activeRuns == 0 && remainingTools == 0) {
                return new DrainResult(
                        true,
                        0,
                        0,
                        Duration.ofNanos(Math.max(0L, System.nanoTime() - startNanos)));
            }
            if (pendingChildren > 0 && !isClosingOrClosed()) {
                drainPendingWork();
            }
            long elapsed = Math.max(0L, System.nanoTime() - startNanos);
            long remaining = budgetNanos - elapsed;
            if (remaining <= 0L) {
                return new DrainResult(
                        false,
                        activeRuns,
                        remainingTools,
                        Duration.ofNanos(Math.max(0L, elapsed)));
            }
            long sleepMillis = Math.min(DRAIN_POLL_MILLIS, Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remaining)));
            try {
                Thread.sleep(sleepMillis);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return new DrainResult(
                        false,
                        admissionController.activeGlobalRuns(),
                        admissionController.activeGlobalTools(),
                        Duration.ofNanos(Math.max(0L, System.nanoTime() - startNanos)));
            }
        }
    }

    /**
     * Closes the runtime using {@link #shutdownTimeout()} as the finite shutdown deadline.
     */
    @Override
    public void close() {
        close(shutdownTimeout);
    }

    /**
     * Performs two-phase graceful shutdown: drains in-flight work if still {@code RUNNING},
     * transitions to {@code CLOSING}, cleanly detaches remaining sessions without issuing user
     * business cancellations, shuts down executors, closes {@code OWNED} extensions and any
     * runtime-owned {@link ProviderRegistry}, and marks {@code CLOSED}.
     */
    public void close(Duration timeout) {
        Objects.requireNonNull(timeout, "timeout");
        if (timeout.isNegative()) {
            throw JaException.invalidArgument("timeout cannot be negative");
        }
        long startNanos = System.nanoTime();
        long budgetNanos = nanosSaturated(timeout);
        if (runtimeState.get() == RuntimeState.RUNNING) {
            drain(timeout);
        }
        while (true) {
            RuntimeState current = runtimeState.get();
            if (current == RuntimeState.CLOSING || current == RuntimeState.CLOSED) {
                return;
            }
            if (runtimeState.compareAndSet(current, RuntimeState.CLOSING)) {
                break;
            }
        }
        try {
            pendingResumeKeys.clear();
            pendingResumeQueue.clear();
            cancelPendingChildDispatches();
            long scannerElapsed = Math.max(0L, System.nanoTime() - startNanos);
            long scannerRemaining = Math.max(0L, budgetNanos - scannerElapsed);
            closeQuietly("recoveryScanner", () -> recoveryScanner.close(Duration.ofNanos(scannerRemaining)));
            List<AgentSession> openSessions;
            synchronized (sessionLifecycleLock) {
                openSessions = List.copyOf(sessions.values());
                sessions.clear();
                sessionAccessOrder.clear();
            }
            for (AgentSession session : openSessions) {
                long elapsed = Math.max(0L, System.nanoTime() - startNanos);
                long remaining = Math.max(0L, budgetNanos - elapsed);
                try {
                    session.closeForShutdown(Duration.ofNanos(remaining), "Runtime shutting down");
                } catch (RuntimeException error) {
                    LOGGER.warn(
                            "Failed closing session {} during shutdown: {}",
                            session.key().sessionId(),
                            safeMessage(error));
                }
            }
            scheduledDeadlines.values().forEach(future -> future.cancel(false));
            scheduledDeadlines.clear();
            deadlineScheduler.shutdownNow();
            reconcileScheduler.shutdownNow();
            compactionDeadlineScheduler.shutdownNow();
            executor.shutdownNow();
            toolExecutor.shutdownNow();
            awaitExecutorTermination("ja-deadline", deadlineScheduler, startNanos, budgetNanos);
            awaitExecutorTermination("ja-reconcile", reconcileScheduler, startNanos, budgetNanos);
            awaitExecutorTermination(
                    "ja-compaction-deadline", compactionDeadlineScheduler, startNanos, budgetNanos);
            awaitExecutorTermination("ja-run", executor, startNanos, budgetNanos);
            awaitExecutorTermination("ja-tool-invoke", toolExecutor, startNanos, budgetNanos);
            if (ownsEventDelivery) {
                closeQuietly("eventDelivery", eventDelivery::close);
            }
            closeQuietly("extensionRegistry", extensionRegistry::closeOwned);
            if (ownsProviderRegistry) {
                closeQuietly("providerRegistry", providerRegistry::close);
            }
        } finally {
            runtimeState.set(RuntimeState.CLOSED);
            OPEN_INSTANCES.remove(instanceId);
            CLOSED_INSTANCES.add(instanceId);
            trimClosedInstances();
        }
    }

    /** Returns the unified 1.0 execution engine. */
    RunEngine runEngine() {
        return runEngine;
    }

    /** Returns the shared run executor. */
    ExecutorService executor() {
        return executor;
    }

    /** Returns the dedicated tool invocation executor. */
    ExecutorService toolExecutor() {
        return toolExecutor;
    }

    /** Builds the frozen base tool catalog containing local and enabled built-in tools. */
    private static ToolCatalog buildFrozenBaseTools(Builder builder, AgentRuntime runtime) {
        ToolCatalog catalog = builder.tools.copy();
        if (builder.enableAskUserTool && catalog.find(AskUserTool.TOOL_NAME).isEmpty()) {
            catalog.register(AskUserTool.instance());
        }
        if (builder.enableSubtaskTool) {
            catalog.register(new DelegateSubtaskTool(
                    runtime.subRunExecutor, runtime::resolveParentScope));
            catalog.register(new GetSubtaskResultTool(runtime.subRunExecutor, runtime.store));
            catalog.register(new WaitSubtasksTool(runtime.subRunExecutor, runtime.store));
            catalog.register(new CancelSubtaskTool(runtime.subRunExecutor, runtime.store));
        }
        return catalog.freeze();
    }

    /** Builds the narrow runtime adapter keeping {@link DefaultSubRunExecutor} decoupled. */
    private DefaultSubRunExecutor.SubRunRuntimeAdapter createSubRunAdapter() {
        return new DefaultSubRunExecutor.SubRunRuntimeAdapter() {
            @Override
            public Optional<RunProfile> resolveProfile(SessionKey sessionKey, String profileId) {
                return AgentRuntime.this.resolveProfile(sessionKey, profileId);
            }

            @Override
            public Optional<RunProfile> resolveProfile(String profileId) {
                return findProfile(profileId);
            }

            @Override
            public ProfileCeiling profileCeiling() {
                return AgentRuntime.this.profileCeiling;
            }

            @Override
            public Optional<RunProfile> resolveProfileForRecovery(
                    SessionKey sessionKey,
                    String profileId,
                    String version,
                    String expectedFingerprint) {
                return AgentRuntime.this.resolveProfileForRecovery(
                        sessionKey, profileId, version, expectedFingerprint);
            }

            @Override
            public AutoCloseable beginChildAdmission() {
                inFlightAdmissions.incrementAndGet();
                if (runtimeState.get() != RuntimeState.RUNNING) {
                    inFlightAdmissions.decrementAndGet();
                    throw JaException.executionRejected(
                            "Agent runtime is not accepting new child runs (draining or closing)");
                }
                AtomicBoolean released = new AtomicBoolean();
                return () -> {
                    if (released.compareAndSet(false, true)) {
                        inFlightAdmissions.decrementAndGet();
                    }
                };
            }

            @Override
            public boolean acceptsNewWork() {
                return runtimeState.get() == RuntimeState.RUNNING;
            }

            @Override
            public boolean isRuntimeClosing() {
                return isClosingOrClosed();
            }

            @Override
            public <T> CompletionStage<ChildRunResult<T>> startChildSessionRun(
                    ChildRunAdmission admission,
                    UserMessage taskMessage,
                    RunProfileSnapshot effectiveProfile,
                    OutputContract<T> output,
                    CancellationTokenSource childCancellation) {
                AgentSession childSession =
                        openPinnedSessionForAdmittedChild(admission.snapshot().key());
                try {
                    return childSession.startChildRun(
                            admission, taskMessage, effectiveProfile, output, childCancellation);
                } finally {
                    childSession.unpinForAdmission();
                }
            }

            @Override
            public <T> CompletionStage<ChildRunResult<T>> resumeChildSessionRun(
                    RunKey childRun,
                    OutputContract<T> output,
                    CancellationTokenSource childCancellation) {
                AgentSession childSession =
                        openPinnedSessionForAdmittedChild(childRun.sessionKey());
                try {
                    return childSession.resumeChildRun(childRun, output, childCancellation);
                } finally {
                    childSession.unpinForAdmission();
                }
            }

            @Override
            public Optional<StoredRun> findRun(RunKey runKey) {
                return store.findRun(runKey);
            }

            @Override
            public <T> AgentResult<T> resolveTerminalRun(StoredRun stored, OutputContract<T> output) {
                return resultResolver.resolveStrict(stored, output);
            }

            @Override
            public CancellationToken parentRunCancellation(RunKey parentRun) {
                AgentSession cached = sessions.get(parentRun.sessionKey());
                if (cached == null) {
                    return CancellationToken.none();
                }
                return cached.liveCancellation(parentRun.runId());
            }

            @Override
            public String profileFingerprint(RunProfile profile) {
                return AgentRuntime.profileFingerprint(profile);
            }

            @Override
            public void onChildRunEnded(
                    RunKey parentRun, RunKey childRun, RunState terminalState, String errorCode) {
                AgentRuntime.this.onChildRunEnded(parentRun, childRun, terminalState, errorCode);
            }

            @Override
            public void abortRun(RunKey runKey, String reason) {
                RuntimeState state = runtimeState.get();
                if (state == RuntimeState.CLOSING || state == RuntimeState.CLOSED) {
                    interruptLocalForShutdown(runKey, reason);
                    return;
                }
                AgentSession cached = sessions.get(runKey.sessionKey());
                if (cached != null) {
                    cached.abortRun(runKey.runId(), reason);
                }
            }

            @Override
            public void cancelLocalRun(RunKey runKey, String reason) {
                AgentSession cached = sessions.get(runKey.sessionKey());
                if (cached != null) {
                    cached.cancelLocalHandle(runKey.runId(), reason);
                }
            }

            @Override
            public boolean isShutdownCancellation(RunKey parentRun) {
                RuntimeState state = runtimeState.get();
                if (state == RuntimeState.CLOSING || state == RuntimeState.CLOSED) {
                    return true;
                }
                AgentSession cached = sessions.get(parentRun.sessionKey());
                return cached != null && cached.isShutdownRequested(parentRun.runId());
            }

            @Override
            public void interruptLocalForShutdown(RunKey runKey, String reason) {
                AgentSession cached = sessions.get(runKey.sessionKey());
                if (cached != null) {
                    cached.interruptLocalForShutdown(runKey.runId(), reason);
                }
            }
        };
    }

    /**
     * Resolves a {@code wait_subtasks} tool call into a durable {@link ChildWaitRequest} only when
     * every referenced child is owned by {@code parentRun}, timeout is positive, and the wait
     * condition is not already satisfied; otherwise returns empty so {@link WaitSubtasksTool}
     * handles validation errors or immediate completion inline.
     */
    private Optional<ChildWaitRequest> resolveChildWait(RunKey parentRun, ToolCall call) {
        JsonObject arguments = call.arguments();
        if (arguments == null) {
            return Optional.empty();
        }
        for (String field : arguments.fields().keySet()) {
            if (!WAIT_SUBTASKS_FIELDS.contains(field)) {
                return Optional.empty();
            }
        }
        JsonValue idsValue = arguments.get("childRunIds");
        if (!(idsValue instanceof JsonArray idsArray)
                || idsArray.size() == 0
                || idsArray.size() > MAX_CHILD_WAIT_IDS) {
            return Optional.empty();
        }
        LinkedHashSet<String> childRunIds = new LinkedHashSet<>();
        for (JsonValue element : idsArray.values()) {
            if (!(element instanceof JsonString idString) || idString.value().isBlank()) {
                return Optional.empty();
            }
            childRunIds.add(idString.value());
        }
        boolean requireAll = true;
        if (arguments.containsKey("requireAll")) {
            if (!(arguments.get("requireAll") instanceof JsonBoolean flag)) {
                return Optional.empty();
            }
            requireAll = flag.value();
        }
        int timeoutSeconds = DEFAULT_CHILD_WAIT_TIMEOUT_SECONDS;
        if (arguments.containsKey("timeoutSeconds")) {
            if (!(arguments.get("timeoutSeconds") instanceof JsonNumber number)) {
                return Optional.empty();
            }
            try {
                timeoutSeconds = number.intValueExact();
            } catch (ArithmeticException overflow) {
                return Optional.empty();
            }
            if (timeoutSeconds <= 0 || timeoutSeconds > MAX_CHILD_WAIT_TIMEOUT_SECONDS) {
                return Optional.empty();
            }
        }
        Map<String, StoredRun> ownedById = new LinkedHashMap<>();
        for (StoredRun child : store.findChildren(parentRun)) {
            ownedById.put(child.runId(), child);
        }
        List<RunKey> childKeys = new ArrayList<>(childRunIds.size());
        int terminalCount = 0;
        for (String childRunId : childRunIds) {
            StoredRun owned = ownedById.get(childRunId);
            if (owned == null) {
                return Optional.empty();
            }
            childKeys.add(owned.key());
            if (owned.state().isTerminal()) {
                terminalCount++;
            }
        }
        boolean satisfied = requireAll ? terminalCount == childKeys.size() : terminalCount > 0;
        if (satisfied) {
            return Optional.empty();
        }
        Instant waitUntil = clock.instant().plus(Duration.ofSeconds(timeoutSeconds));
        return Optional.of(new ChildWaitRequest(childKeys, requireAll, waitUntil));
    }

    /**
     * Emits {@link AgentEvent.SubRunEnded} on the parent run timeline before checking whether an
     * open durable {@code CHILD_WAIT} suspension can now be resolved or deferred until the parent
     * releases its local session permit.
     */
    private void onChildRunEnded(
            RunKey parentRun, RunKey childRun, RunState terminalState, String errorCode) {
        if (terminalState != null && terminalState.isTerminal()) {
            String safeCode = errorCode == null || errorCode.isBlank() ? null : errorCode;
            publishRunEvent(
                    parentRun,
                    new AgentEvent.SubRunEnded(parentRun, childRun, terminalState, safeCode));
        }
        AgentSession cached = sessions.get(parentRun.sessionKey());
        if (cached != null && cached.deferChildWaitIfBusy(parentRun)) {
            return;
        }
        tryWakeChildWait(parentRun);
    }

    /**
     * Re-checks open durable {@code CHILD_WAIT} suspensions after a parent parks in
     * {@code SUSPENDED} asynchronously so a child completing during parking can never strand it.
     */
    private void onRunParked(RunKey runKey) {
        if (isNotAccepting()) {
            return;
        }
        try {
            executor.execute(() -> {
                try {
                    tryWakeChildWait(runKey);
                } catch (RuntimeException error) {
                    LOGGER.debug(
                            "Post-park child-wait check failed for {}: {}",
                            runKey,
                            safeMessage(error));
                }
                scheduleInInstanceSuspensionDeadlines(runKey, 0);
            });
        } catch (RuntimeException error) {
            LOGGER.debug(
                    "Unable to schedule post-park check for {}: {}",
                    runKey,
                    safeMessage(error));
            retryScheduleGenericSuspensionDeadlines(runKey, 0, error);
        }
    }

    /** Cancels and removes all scheduled deadline timers associated with {@code runKey}. */
    void cancelScheduledDeadlinesForRun(RunKey runKey) {
        String itemPrefix = runKey.tenantId() + ":" + runKey.userId() + ":"
                + runKey.sessionId() + ":" + runKey.runId() + ":";
        String regKey = genericDeadlineRegistrationKey(runKey);
        cancelScheduledDeadline(regKey);
        scheduledDeadlines.forEach((timerKey, future) -> {
            if (timerKey.startsWith(itemPrefix) && scheduledDeadlines.remove(timerKey, future)) {
                future.cancel(false);
            }
        });
    }

    /** Cancels and removes a single scheduled deadline timer when present. */
    private void cancelScheduledDeadline(String timerKey) {
        ScheduledFuture<?> future = scheduledDeadlines.remove(timerKey);
        if (future != null) {
            future.cancel(false);
        }
    }

    /** Cancels only the exact future armed by a stale registration without touching newer batches. */
    private void cancelScheduledDeadline(String timerKey, ScheduledFuture<?> expectedFuture) {
        if (expectedFuture != null && scheduledDeadlines.remove(timerKey, expectedFuture)) {
            expectedFuture.cancel(false);
        }
    }

    /** Returns whether a local deadline timer is currently registered for {@code (runKey, itemId)}. */
    boolean hasScheduledDeadline(RunKey runKey, String itemId) {
        return scheduledDeadlines.containsKey(childWaitDeadlineKey(runKey, itemId));
    }

    /**
     * Arms lightweight local deadline timers for pending non-child-wait items so in-instance
     * approvals and input prompts still expire on time when {@code autoRecovery(false)}.
     */
    void scheduleInInstanceSuspensionDeadlines(RunKey runKey, int errorAttempt) {
        scheduledDeadlines.remove(genericDeadlineRegistrationKey(runKey));
        if (isNotAccepting()) {
            return;
        }
        try {
            Optional<SuspensionBatch> openOpt = store.findOpen(runKey);
            if (openOpt.isEmpty() || openOpt.get().state() != SuspensionState.OPEN) {
                cancelScheduledDeadlinesForRun(runKey);
                return;
            }
            Instant now = clock.instant();
            boolean hasDueItem = false;
            for (SuspensionItem item : openOpt.get().items()) {
                if (item.state() != ItemState.PENDING
                        || item.request() instanceof ChildWaitRequest) {
                    continue;
                }
                Instant deadline = item.effectiveExpiresAt();
                if (deadline != null && !deadline.isAfter(now)) {
                    hasDueItem = true;
                    break;
                }
            }
            if (hasDueItem) {
                suspensionService.expireOpenForRun(runKey, now);
                openOpt = store.findOpen(runKey);
                if (openOpt.isEmpty() || openOpt.get().state() != SuspensionState.OPEN) {
                    return;
                }
                now = clock.instant();
            }
            Map<String, ScheduledFuture<?>> armedFutures = new LinkedHashMap<>();
            for (SuspensionItem item : openOpt.get().items()) {
                if (item.state() != ItemState.PENDING
                        || item.request() instanceof ChildWaitRequest) {
                    continue;
                }
                Instant deadline = item.effectiveExpiresAt();
                if (deadline == null) {
                    continue;
                }
                String timerKey = childWaitDeadlineKey(runKey, item.itemId());
                long delayMillis = Math.max(0L, Duration.between(now, deadline).toMillis());
                ScheduledFuture<?> armed = armGenericSuspensionDeadlineTask(
                        timerKey, runKey, item.itemId(), deadline, delayMillis, 0);
                if (armed != null) {
                    armedFutures.put(item.itemId(), armed);
                }
            }
            if (!armedFutures.isEmpty()) {
                // Revalidate only the exact futures armed by this registration so a stale pass
                // can never cancel a newer suspension batch's timers for the same run.
                if (isNotAccepting()) {
                    armedFutures.forEach((itemId, future) ->
                            cancelScheduledDeadline(childWaitDeadlineKey(runKey, itemId), future));
                    return;
                }
                Optional<SuspensionBatch> verifiedOpt = store.findOpen(runKey);
                if (verifiedOpt.isEmpty() || verifiedOpt.get().state() != SuspensionState.OPEN) {
                    armedFutures.forEach((itemId, future) ->
                            cancelScheduledDeadline(childWaitDeadlineKey(runKey, itemId), future));
                    return;
                }
                Set<String> stillPending = new HashSet<>();
                for (SuspensionItem item : verifiedOpt.get().items()) {
                    if (item.state() == ItemState.PENDING
                            && !(item.request() instanceof ChildWaitRequest)) {
                        stillPending.add(item.itemId());
                    }
                }
                armedFutures.forEach((itemId, future) -> {
                    if (!stillPending.contains(itemId)) {
                        cancelScheduledDeadline(childWaitDeadlineKey(runKey, itemId), future);
                    }
                });
            }
        } catch (SessionNotFoundException notFound) {
            LOGGER.debug(
                    "Generic suspension deadline registration skipped because run/session is missing for {}: {}",
                    runKey,
                    safeMessage(notFound));
        } catch (RuntimeException error) {
            retryScheduleGenericSuspensionDeadlines(runKey, errorAttempt, error);
        }
    }

    /** Registers or refreshes one scheduled generic suspension deadline task under a stable timer key. */
    private ScheduledFuture<?> armGenericSuspensionDeadlineTask(
            String timerKey,
            RunKey runKey,
            String itemId,
            Instant deadline,
            long delayMillis,
            int errorAttempt) {
        return scheduledDeadlines.compute(timerKey, (ignored, existing) -> {
            if (isNotAccepting() || (existing != null && !existing.isDone())) {
                return existing;
            }
            try {
                return deadlineScheduler.schedule(
                        () -> fireGenericSuspensionDeadline(
                                timerKey, runKey, itemId, deadline, errorAttempt),
                        Math.max(0L, delayMillis),
                        TimeUnit.MILLISECONDS);
            } catch (RuntimeException error) {
                LOGGER.debug(
                        "Unable to schedule suspension deadline for {}: {}",
                        runKey,
                        safeMessage(error));
                return null;
            }
        });
    }

    /** Expires one in-instance pending approval/input item when its scheduled deadline arrives. */
    private void fireGenericSuspensionDeadline(
            String timerKey, RunKey runKey, String itemId, Instant deadline, int errorAttempt) {
        scheduledDeadlines.remove(timerKey);
        if (isNotAccepting()) {
            return;
        }
        try {
            Optional<SuspensionBatch> openOpt = store.findOpen(runKey);
            if (openOpt.isEmpty() || openOpt.get().state() != SuspensionState.OPEN) {
                return;
            }
            boolean stillPending = openOpt.get().items().stream()
                    .anyMatch(item -> item.itemId().equals(itemId) && item.state() == ItemState.PENDING);
            if (!stillPending) {
                return;
            }
            Instant now = clock.instant();
            if (now.isBefore(deadline)) {
                long remainingMillis = Math.max(
                        MIN_DEADLINE_RETRY_MILLIS, Duration.between(now, deadline).toMillis());
                armGenericSuspensionDeadlineTask(
                        timerKey, runKey, itemId, deadline, remainingMillis, 0);
                return;
            }
            suspensionService.expireOpenForRun(runKey, now);
        } catch (SessionNotFoundException notFound) {
            LOGGER.debug(
                    "In-instance suspension deadline skipped because run/session is missing for {}: {}",
                    runKey,
                    safeMessage(notFound));
        } catch (SessionConflictException conflict) {
            if (isGenericItemStillPending(runKey, itemId)) {
                retryGenericSuspensionDeadline(
                        timerKey, runKey, itemId, deadline, errorAttempt, conflict);
            }
        } catch (RuntimeException error) {
            if (isNotAccepting()) {
                return;
            }
            if (error instanceof JaException ja
                    && ja.errorCode() == JaErrorCode.SUSPENSION_CONFLICT
                    && !isGenericItemStillPending(runKey, itemId)) {
                return;
            }
            retryGenericSuspensionDeadline(timerKey, runKey, itemId, deadline, errorAttempt, error);
        }
    }

    /** Re-checks whether a non-child-wait item remains pending; treats transient read errors as pending. */
    private boolean isGenericItemStillPending(RunKey runKey, String itemId) {
        if (isNotAccepting()) {
            return false;
        }
        try {
            Optional<SuspensionBatch> openOpt = store.findOpen(runKey);
            return openOpt.isPresent()
                    && openOpt.get().state() == SuspensionState.OPEN
                    && openOpt.get().items().stream().anyMatch(
                            item -> item.itemId().equals(itemId) && item.state() == ItemState.PENDING);
        } catch (SessionNotFoundException notFound) {
            return false;
        } catch (RuntimeException readError) {
            return true;
        }
    }

    /** Schedules bounded exponential-backoff retry after a generic suspension deadline callback error. */
    private void retryGenericSuspensionDeadline(
            String timerKey,
            RunKey runKey,
            String itemId,
            Instant deadline,
            int errorAttempt,
            RuntimeException error) {
        if (isNotAccepting()) {
            return;
        }
        if (errorAttempt >= MAX_DEADLINE_ERROR_RETRIES) {
            LOGGER.warn(
                    "In-instance suspension deadline expiry exhausted {} retries for {}: {}",
                    MAX_DEADLINE_ERROR_RETRIES,
                    runKey,
                    safeMessage(error));
            return;
        }
        long delayMillis = deadlineRetryDelayMillis(errorAttempt);
        LOGGER.debug(
                "In-instance suspension deadline failed for {} (attempt {}/{}), retrying in {}ms: {}",
                runKey,
                errorAttempt + 1,
                MAX_DEADLINE_ERROR_RETRIES,
                delayMillis,
                safeMessage(error));
        armGenericSuspensionDeadlineTask(
                timerKey, runKey, itemId, deadline, delayMillis, errorAttempt + 1);
    }

    /** Schedules bounded exponential-backoff retry for initial generic suspension deadline registration. */
    private void retryScheduleGenericSuspensionDeadlines(
            RunKey runKey, int errorAttempt, RuntimeException error) {
        if (isNotAccepting()) {
            return;
        }
        if (errorAttempt >= MAX_DEADLINE_ERROR_RETRIES) {
            LOGGER.warn(
                    "Generic suspension deadline registration exhausted {} retries for {}: {}",
                    MAX_DEADLINE_ERROR_RETRIES,
                    runKey,
                    safeMessage(error));
            return;
        }
        String registrationKey = genericDeadlineRegistrationKey(runKey);
        long delayMillis = deadlineRetryDelayMillis(errorAttempt);
        LOGGER.debug(
                "Generic suspension deadline registration failed for {} (attempt {}/{}), retrying in {}ms: {}",
                runKey,
                errorAttempt + 1,
                MAX_DEADLINE_ERROR_RETRIES,
                delayMillis,
                safeMessage(error));
        scheduledDeadlines.compute(registrationKey, (ignored, existing) -> {
            if (isNotAccepting() || (existing != null && !existing.isDone())) {
                return existing;
            }
            try {
                return deadlineScheduler.schedule(
                        () -> scheduleInInstanceSuspensionDeadlines(runKey, errorAttempt + 1),
                        delayMillis,
                        TimeUnit.MILLISECONDS);
            } catch (RuntimeException scheduleError) {
                LOGGER.debug(
                        "Unable to schedule generic suspension deadline retry for {}: {}",
                        runKey,
                        safeMessage(scheduleError));
                return null;
            }
        });
    }

    /** Returns the deduplication key for retrying initial generic suspension deadline registration. */
    private static String genericDeadlineRegistrationKey(RunKey runKey) {
        return "generic-reg:" + runKey.tenantId() + ":" + runKey.sessionId() + ":" + runKey.runId();
    }

    /**
     * Starts a lightweight periodic reconciler inspecting only cached sessions that hold pinned
     * non-terminal handles, imposing zero store IO when all cached sessions are idle.
     */
    private void startReconcileLoop() {
        long periodMillis = Math.max(100L, DEFAULT_RECONCILE_INTERVAL.toMillis());
        try {
            reconcileScheduler.scheduleWithFixedDelay(
                    this::reconcileCachedSessionsQuietly,
                    periodMillis,
                    periodMillis,
                    TimeUnit.MILLISECONDS);
        } catch (RuntimeException error) {
            LOGGER.debug("Unable to start periodic run reconciler: {}", safeMessage(error));
        }
    }

    /** Reconciles cached sessions with locally pinned non-terminal handles and drains pending work. */
    private void reconcileCachedSessionsQuietly() {
        if (runtimeState.get() == RuntimeState.CLOSING
                || runtimeState.get() == RuntimeState.CLOSED) {
            return;
        }
        for (AgentSession session : sessions.values()) {
            try {
                session.reconcileLocalHandles();
            } catch (RuntimeException error) {
                LOGGER.debug(
                        "Periodic reconciliation failed for session {}: {}",
                        session.key().sessionId(),
                        safeMessage(error));
            }
        }
        drainPendingWork();
    }

    /** Queues a durably admitted child run to start as soon as a run permit is released. */
    private <T> CompletionStage<ChildRunResult<T>> enqueuePendingChild(
            ChildRunAdmission admission,
            RunProfileSnapshot effectiveProfile,
            OutputContract<T> output,
            CancellationTokenSource childCancellation) {
        CompletableFuture<ChildRunResult<T>> future = new CompletableFuture<>();
        PendingChildDispatch<T> dispatch = new PendingChildDispatch<>(
                admission, effectiveProfile, output, childCancellation, future);
        boolean settleNow;
        synchronized (pendingChildLock) {
            if (pendingChildQueueClosed || isClosingOrClosed()) {
                settleNow = true;
            } else {
                pendingChildDispatches.add(dispatch);
                outstandingPendingChildDispatches++;
                settleNow = false;
            }
        }
        if (settleNow) {
            completePendingChildOnShutdown(dispatch);
            return future;
        }
        drainPendingWork();
        return future;
    }

    /**
     * Enqueues a deferred READY suspension or operator-resolved run into the deduplicated
     * pending-resume set and performs one non-recursive probe to close lost-wakeup races.
     */
    private void enqueuePendingResume(RunKey runKey) {
        if (runKey == null || isNotAccepting()) {
            return;
        }
        if (pendingResumeKeys.add(runKey)) {
            pendingResumeQueue.add(runKey);
        }
        if (Boolean.TRUE.equals(inPendingResumeDispatch.get())) {
            workPumpRescan.set(true);
            return;
        }
        Optional<ExecutionAdmissionController.AdmissionPermit> retry =
                runDispatcher.tryAcquireNonBlockingRunPermit(runKey.tenantId());
        if (retry.isPresent()) {
            if (!pendingResumeKeys.remove(runKey)) {
                retry.get().close();
                return;
            }
            dispatchPendingResumeWithPermit(runKey, retry.get());
        }
    }

    /** Handles any returned run permit by waking deferred resumes and queued child runs. */
    private void onRunPermitReleased() {
        if (isClosingOrClosed()) {
            return;
        }
        workPumpRescan.set(true);
        drainPendingWork();
    }

    /**
     * Drains deduplicated pending resumes (while {@code RUNNING}) and already-admitted queued child
     * dispatches (until {@code CLOSING}/{@code CLOSED}) with a re-scan loop so permit releases
     * arriving during an active drain never lose a wakeup, even when {@code autoRecovery=false}.
     */
    private void drainPendingWork() {
        if (isClosingOrClosed() || !workPumpRunning.compareAndSet(false, true)) {
            return;
        }
        try {
            do {
                workPumpRescan.set(false);
                if (!isNotAccepting()) {
                    drainPendingResumesOnce();
                }
                drainPendingChildDispatchesOnce();
            } while (workPumpRescan.get() && !isClosingOrClosed());
        } finally {
            workPumpRunning.set(false);
            if (workPumpRescan.get() && !isClosingOrClosed()) {
                drainPendingWork();
            }
        }
    }

    /** Performs one bounded sweep over pending resumes so a saturated tenant cannot block others. */
    private void drainPendingResumesOnce() {
        int budget = pendingResumeQueue.size();
        for (int index = 0; index < budget && !isNotAccepting(); index++) {
            RunKey runKey = pendingResumeQueue.poll();
            if (runKey == null) {
                break;
            }
            if (!pendingResumeKeys.contains(runKey)) {
                continue;
            }
            Optional<ExecutionAdmissionController.AdmissionPermit> permitOpt =
                    runDispatcher.tryAcquireNonBlockingRunPermit(runKey.tenantId());
            if (permitOpt.isEmpty()) {
                if (pendingResumeKeys.contains(runKey)) {
                    pendingResumeQueue.add(runKey);
                }
                continue;
            }
            if (!pendingResumeKeys.remove(runKey)) {
                permitOpt.get().close();
                continue;
            }
            dispatchPendingResumeWithPermit(runKey, permitOpt.get());
        }
    }

    /** Transfers a pre-acquired permit to the owning session for a deferred READY or resolved resume. */
    private void dispatchPendingResumeWithPermit(
            RunKey runKey, ExecutionAdmissionController.AdmissionPermit runPermit) {
        boolean transferred = false;
        try {
            Optional<AgentSession> sessionOpt = openPinnedSessionForResume(runKey.sessionKey());
            if (sessionOpt.isEmpty()) {
                return;
            }
            AgentSession session = sessionOpt.get();
            inPendingResumeDispatch.set(Boolean.TRUE);
            try {
                transferred = true;
                session.resumeWithPreAcquiredPermit(runKey, runPermit);
            } finally {
                inPendingResumeDispatch.remove();
                session.unpinForAdmission();
            }
        } catch (RuntimeException error) {
            LOGGER.debug(
                    "Pending resume dispatch failed for {}: {}",
                    runKey,
                    safeMessage(error));
            schedulePendingResumeRetry(runKey);
        } finally {
            if (!transferred) {
                runPermit.close();
            }
        }
    }

    /** Performs one bounded sweep over queued child runs so a saturated tenant cannot block others. */
    private void drainPendingChildDispatchesOnce() {
        int budget;
        synchronized (pendingChildLock) {
            budget = pendingChildDispatches.size();
        }
        List<PendingChildDispatch<?>> rejectedForShutdown = null;
        for (int index = 0; index < budget && !isClosingOrClosed(); index++) {
            PendingChildDispatch<?> next;
            synchronized (pendingChildLock) {
                if (pendingChildQueueClosed || isClosingOrClosed()) {
                    break;
                }
                next = pendingChildDispatches.poll();
            }
            if (next == null) {
                break;
            }
            // Keep outstandingPendingChildDispatches incremented across dequeue and permit acquisition
            // so drain() never observes a transient zero gap before activeGlobalRuns increments.
            Runnable pollHook = pendingChildPollHook;
            if (pollHook != null) {
                pollHook.run();
            }
            String tenantId = next.admission().initialRun().sessionKey().tenantId();
            Optional<ExecutionAdmissionController.AdmissionPermit> permitOpt;
            try {
                permitOpt = runDispatcher.tryAcquireNonBlockingRunPermit(tenantId);
            } catch (RuntimeException error) {
                boolean requeued;
                synchronized (pendingChildLock) {
                    if (pendingChildQueueClosed || isClosingOrClosed()) {
                        outstandingPendingChildDispatches--;
                        requeued = false;
                    } else {
                        pendingChildDispatches.add(next);
                        requeued = true;
                    }
                }
                if (!requeued) {
                    if (rejectedForShutdown == null) {
                        rejectedForShutdown = new ArrayList<>();
                    }
                    rejectedForShutdown.add(next);
                }
                LOGGER.warn(
                        "Failed to probe run permit for queued child {}: {}",
                        next.admission().initialRun().key(),
                        safeMessage(error));
                continue;
            }
            if (permitOpt.isEmpty()) {
                boolean requeued;
                synchronized (pendingChildLock) {
                    if (pendingChildQueueClosed || isClosingOrClosed()) {
                        outstandingPendingChildDispatches--;
                        requeued = false;
                    } else {
                        pendingChildDispatches.add(next);
                        requeued = true;
                    }
                }
                if (!requeued) {
                    if (rejectedForShutdown == null) {
                        rejectedForShutdown = new ArrayList<>();
                    }
                    rejectedForShutdown.add(next);
                }
                continue;
            }
            boolean shutdownAfterPermit;
            synchronized (pendingChildLock) {
                outstandingPendingChildDispatches--;
                shutdownAfterPermit = pendingChildQueueClosed || isClosingOrClosed();
            }
            if (shutdownAfterPermit) {
                permitOpt.get().close();
                if (rejectedForShutdown == null) {
                    rejectedForShutdown = new ArrayList<>();
                }
                rejectedForShutdown.add(next);
                continue;
            }
            dispatchPendingChild(next, permitOpt.get());
        }
        if (rejectedForShutdown != null) {
            for (PendingChildDispatch<?> pending : rejectedForShutdown) {
                completePendingChildOnShutdown(pending);
            }
        }
    }

    /** Bridges wildcard capture to launch one queued child run with its pre-acquired permit. */
    private <T> void dispatchPendingChild(
            PendingChildDispatch<T> pending,
            ExecutionAdmissionController.AdmissionPermit runPermit) {
        try {
            AgentSession childSession =
                    openPinnedSessionForAdmittedChild(pending.admission().snapshot().key());
            CompletionStage<ChildRunResult<T>> stage;
            try {
                stage = childSession.startChildRunWithPermit(
                        pending.admission(),
                        pending.effectiveProfile(),
                        pending.output(),
                        pending.childCancellation(),
                        runPermit);
            } finally {
                childSession.unpinForAdmission();
            }
            stage.whenComplete((result, error) -> {
                if (error != null) {
                    pending.future().completeExceptionally(error);
                } else {
                    pending.future().complete(result);
                }
            });
        } catch (RuntimeException error) {
            runPermit.close();
            pending.future().completeExceptionally(error);
        }
    }

    /**
     * Reconciles still-queued child dispatches against durable state during runtime shutdown so
     * local futures never report a fabricated {@code CANCELLED} terminal outcome for persisted work.
     */
    private void cancelPendingChildDispatches() {
        List<PendingChildDispatch<?>> drained = new ArrayList<>();
        synchronized (pendingChildLock) {
            pendingChildQueueClosed = true;
            PendingChildDispatch<?> pending;
            while ((pending = pendingChildDispatches.poll()) != null) {
                drained.add(pending);
            }
            outstandingPendingChildDispatches -= drained.size();
        }
        for (PendingChildDispatch<?> pending : drained) {
            completePendingChildOnShutdown(pending);
        }
    }

    /** Resolves one queued child future factually from {@link AgentStore#findRun(RunKey)} during shutdown. */
    private <T> void completePendingChildOnShutdown(PendingChildDispatch<T> pending) {
        RunKey childKey = pending.admission().initialRun().key();
        pending.childCancellation().cancel("Runtime shutting down");
        try {
            Optional<StoredRun> storedOpt = store.findRun(childKey);
            if (storedOpt.isEmpty()) {
                pending.future().completeExceptionally(JaException.runAdmissionOutcomeUnknown(
                        "Runtime shut down and durable record for queued child run '"
                                + childKey.runId() + "' is missing; reconcile before retrying",
                        null));
                return;
            }
            StoredRun stored = storedOpt.get();
            if (stored.state().isTerminal()) {
                @SuppressWarnings("unchecked")
                AgentResult<T> resolved = pending.output() != null
                        ? resultResolver.resolveStrict(stored, pending.output())
                        : (AgentResult<T>) resultResolver.resolveWithRegisteredContract(stored);
                pending.future().complete(new ChildRunResult<>(
                        childKey,
                        resolved.state(),
                        resolved.finalMessage() == null ? "" : resolved.finalMessage().text(),
                        resolved.value(),
                        resolved.usage(),
                        resolved.failure()));
                return;
            }
            pending.future().completeExceptionally(JaException.runAdmissionOutcomeUnknown(
                    "Runtime shut down before queued child run '" + childKey.runId()
                            + "' could be dispatched; durable state is " + stored.state(),
                    null));
        } catch (RuntimeException error) {
            pending.future().completeExceptionally(JaException.runAdmissionOutcomeUnknown(
                    "Runtime shut down while reconciling queued child run '" + childKey.runId() + "'",
                    error));
        }
    }

    /** Holds one durably admitted child run waiting for a released run permit. */
    private record PendingChildDispatch<T>(
            ChildRunAdmission admission,
            RunProfileSnapshot effectiveProfile,
            OutputContract<T> output,
            CancellationTokenSource childCancellation,
            CompletableFuture<ChildRunResult<T>> future) {
    }

    /**
     * Scans durable sessions for {@code SUSPENDED} runs holding open {@code CHILD_WAIT} items so
     * children completed on another instance immediately wake restarted parents and still-pending
     * waits receive deadline timers even when {@link #autoRecovery()} is disabled.
     *
     * @return number of open {@code CHILD_WAIT} runs inspected
     */
    public int reconcileOpenChildWaits() {
        if (isNotAccepting()) {
            return 0;
        }
        int inspected = 0;
        int offset = 0;
        while (!isNotAccepting()) {
            List<SessionSnapshot> page;
            try {
                page = store.listAllSessions(RECONCILE_PAGE_SIZE, offset);
            } catch (RuntimeException error) {
                LOGGER.debug("Open child-wait scan failed: {}", safeMessage(error));
                break;
            }
            if (page.isEmpty()) {
                break;
            }
            for (SessionSnapshot session : page) {
                if (isNotAccepting()) {
                    break;
                }
                try {
                    for (StoredRun run : store.listRuns(session.key())) {
                        if (run.state() != RunState.SUSPENDED) {
                            continue;
                        }
                        Optional<SuspensionBatch> openOpt = store.findOpen(run.key());
                        if (openOpt.isEmpty() || openOpt.get().state() != SuspensionState.OPEN) {
                            continue;
                        }
                        if (hasPendingChildWait(openOpt.get())) {
                            inspected++;
                            tryWakeChildWait(run.key());
                        }
                    }
                } catch (RuntimeException error) {
                    LOGGER.debug(
                            "Skipping open child-wait reconciliation for session {}: {}",
                            session.sessionId(),
                            safeMessage(error));
                }
            }
            if (page.size() < RECONCILE_PAGE_SIZE) {
                break;
            }
            offset += page.size();
        }
        return inspected;
    }

    /**
     * Evaluates any pending {@code CHILD_WAIT} items on {@code parentRun}'s open suspension batch,
     * advancing the tracked batch revision after every accepted submission so multiple items in
     * one batch complete in a single wake pass, routing overdue waits through the expiry path so
     * partial child outcomes are preserved instead of stranding the run, and scheduling deadline
     * timers for still-pending waits.
     */
    private void tryWakeChildWait(RunKey parentRun) {
        if (isNotAccepting()) {
            return;
        }
        for (int attempt = 0; attempt < MAX_CHILD_WAIT_RETRIES; attempt++) {
            Optional<SuspensionBatch> openOpt = store.findOpen(parentRun);
            if (openOpt.isEmpty() || openOpt.get().state() != SuspensionState.OPEN) {
                cancelScheduledDeadlinesForRun(parentRun);
                return;
            }
            SuspensionBatch batch = openOpt.get();
            boolean retried = false;
            List<PendingChildWaitDeadline> pendingDeadlines = new ArrayList<>();
            for (SuspensionItem item : batch.items()) {
                if (item.state() != ItemState.PENDING
                        || !(item.request() instanceof ChildWaitRequest waitRequest)) {
                    continue;
                }
                Instant now = clock.instant();
                Instant effectiveDeadline = item.effectiveExpiresAt();
                if (effectiveDeadline != null && !effectiveDeadline.isAfter(now)) {
                    // Route overdue waits directly through expiry even when children already finished
                    // because non-expiry actors are rejected with SUSPENSION_EXPIRED by the store.
                    if (!expireOverdueChildWait(parentRun, item, now)) {
                        scheduleSiblingChildWaitDeadlines(parentRun, batch, item.itemId(), now);
                        return;
                    }
                    retried = true;
                    break;
                }
                Optional<ChildWaitResult> satisfied =
                        subRunExecutor.evaluateChildWait(parentRun, waitRequest);
                if (satisfied.isEmpty()) {
                    if (effectiveDeadline != null) {
                        pendingDeadlines.add(new PendingChildWaitDeadline(item.itemId(), effectiveDeadline));
                    }
                    continue;
                }
                SuspensionSubmission submission = new SuspensionSubmission(
                        item.itemId(),
                        batch.revision(),
                        CHILD_WAIT_OP_PREFIX + batch.batchId() + ":" + item.itemId(),
                        SYSTEM_CHILD_WAIT_ACTOR,
                        satisfied.get());
                try {
                    SuspensionSubmitResult result = suspensionService.submitChildWaitResult(
                            parentRun, batch.batchId(), submission);
                    cancelScheduledDeadline(childWaitDeadlineKey(parentRun, item.itemId()));
                    batch = result.batch();
                    if (result.becameReady() || batch.state() != SuspensionState.OPEN) {
                        cancelScheduledDeadlinesForRun(parentRun);
                        return;
                    }
                } catch (SessionConflictException conflict) {
                    retried = true;
                    break;
                } catch (JaException error) {
                    if (error.errorCode() == JaErrorCode.SUSPENSION_CONFLICT) {
                        retried = true;
                        break;
                    }
                    if (error.errorCode() == JaErrorCode.SUSPENSION_EXPIRED) {
                        Instant expiryNow = clock.instant();
                        if (effectiveDeadline != null && effectiveDeadline.isAfter(expiryNow)) {
                            expiryNow = effectiveDeadline;
                        }
                        if (!expireOverdueChildWait(parentRun, item, expiryNow)) {
                            scheduleSiblingChildWaitDeadlines(parentRun, batch, item.itemId(), expiryNow);
                            return;
                        }
                        retried = true;
                        break;
                    }
                    throw error;
                }
            }
            if (!retried) {
                for (PendingChildWaitDeadline pending : pendingDeadlines) {
                    scheduleChildWaitDeadline(parentRun, pending.itemId(), pending.deadline());
                }
                return;
            }
        }
    }

    /**
     * Expires overdue suspension items for {@code parentRun} via
     * {@link SuspensionService#expireOpenForRun} so {@code CHILD_WAIT} records
     * {@code timedOut = true} with observed partial outcomes. Returns {@code true} when the caller
     * should reload the open batch (success or optimistic conflict), or {@code false} when the run
     * is missing, the runtime is closing, or a transient failure has been handed off to bounded
     * exponential-backoff retry so startup reconciliation never strands overdue waits.
     */
    private boolean expireOverdueChildWait(RunKey parentRun, SuspensionItem item, Instant now) {
        try {
            suspensionService.expireOpenForRun(parentRun, now);
            return true;
        } catch (SessionNotFoundException notFound) {
            LOGGER.debug(
                    "Child-wait expiry skipped because run/session is missing for {}: {}",
                    parentRun,
                    safeMessage(notFound));
            return false;
        } catch (SessionConflictException conflict) {
            // Caller reloads the open batch and converges on the updated revision or terminal state.
            return true;
        } catch (RuntimeException error) {
            if (isNotAccepting()) {
                return false;
            }
            if (error instanceof JaException ja
                    && ja.errorCode() == JaErrorCode.SUSPENSION_CONFLICT) {
                return true;
            }
            Instant retryDeadline = item.effectiveExpiresAt() != null ? item.effectiveExpiresAt() : now;
            retryChildWaitDeadline(
                    childWaitDeadlineKey(parentRun, item.itemId()),
                    parentRun,
                    item.itemId(),
                    retryDeadline,
                    1,
                    error);
            return false;
        }
    }

    /** Returns whether a suspension batch contains at least one pending {@code CHILD_WAIT} item. */
    private static boolean hasPendingChildWait(SuspensionBatch batch) {
        for (SuspensionItem item : batch.items()) {
            if (item.state() == ItemState.PENDING && item.request() instanceof ChildWaitRequest) {
                return true;
            }
        }
        return false;
    }

    /** Builds the deduplication key for a {@code CHILD_WAIT} item's scheduled deadline timer. */
    private static String childWaitDeadlineKey(RunKey parentRun, String itemId) {
        return SuspensionService.itemDeadlineKey(parentRun, itemId);
    }

    /** Schedules a lightweight one-shot deadline wakeup for an unsatisfied {@code CHILD_WAIT} item. */
    private void scheduleChildWaitDeadline(RunKey parentRun, String itemId, Instant deadline) {
        if (isNotAccepting() || deadline == null) {
            return;
        }
        String key = childWaitDeadlineKey(parentRun, itemId);
        long delayMillis = Math.max(0L, Duration.between(clock.instant(), deadline).toMillis());
        armDeadlineTask(key, parentRun, itemId, deadline, delayMillis, 0);
    }

    /**
     * Registers a one-shot deadline task when the runtime is open and no active task is already
     * scheduled for {@code key}, keeping scheduler rejection non-fatal during shutdown.
     */
    private void armDeadlineTask(
            String key,
            RunKey parentRun,
            String itemId,
            Instant deadline,
            long delayMillis,
            int errorAttempt) {
        if (isNotAccepting()) {
            return;
        }
        scheduledDeadlines.compute(key, (ignored, existing) -> {
            if (isNotAccepting() || (existing != null && !existing.isDone())) {
                return existing;
            }
            try {
                return deadlineScheduler.schedule(
                        () -> fireChildWaitDeadline(key, parentRun, itemId, deadline, errorAttempt),
                        Math.max(0L, delayMillis),
                        TimeUnit.MILLISECONDS);
            } catch (RuntimeException error) {
                LOGGER.debug(
                        "Unable to schedule child-wait deadline for {}: {}",
                        parentRun,
                        safeMessage(error));
                return null;
            }
        });
    }

    /**
     * Arms deadline timers for pending sibling {@code CHILD_WAIT} items whose deadlines lie in
     * the future when an earlier overdue item is handed off to retry, preventing siblings from
     * losing their timers when {@code autoRecovery(false)}.
     */
    private void scheduleSiblingChildWaitDeadlines(
            RunKey parentRun, SuspensionBatch batch, String excludedItemId, Instant now) {
        for (SuspensionItem sibling : batch.items()) {
            if (sibling.itemId().equals(excludedItemId)
                    || sibling.state() != ItemState.PENDING
                    || !(sibling.request() instanceof ChildWaitRequest)) {
                continue;
            }
            Instant siblingDeadline = sibling.effectiveExpiresAt();
            if (siblingDeadline != null && siblingDeadline.isAfter(now)) {
                scheduleChildWaitDeadline(parentRun, sibling.itemId(), siblingDeadline);
            }
        }
    }

    /**
     * Re-evaluates any remaining open {@code CHILD_WAIT} items after a deadline callback finishes
     * so sibling waits in a multi-item batch always keep their timers armed.
     */
    private void reevaluateOpenChildWaitsAfterDeadline(RunKey parentRun) {
        if (isNotAccepting()) {
            return;
        }
        try {
            tryWakeChildWait(parentRun);
        } catch (RuntimeException wakeError) {
            LOGGER.debug(
                    "Post-deadline child-wait re-evaluation deferred for {}: {}",
                    parentRun,
                    safeMessage(wakeError));
        }
    }

    /**
     * Expires overdue items for {@code parentRun}, rescheduling briefly on early timer wakeup and
     * re-arming bounded backoff retries on transient store errors so runs are not stranded.
     */
    private void fireChildWaitDeadline(
            String key, RunKey parentRun, String itemId, Instant deadline, int errorAttempt) {
        scheduledDeadlines.remove(key);
        if (isNotAccepting()) {
            return;
        }
        try {
            Optional<SuspensionBatch> openOpt = store.findOpen(parentRun);
            if (openOpt.isEmpty() || openOpt.get().state() != SuspensionState.OPEN) {
                return;
            }
            boolean stillPending = openOpt.get().items().stream()
                    .anyMatch(item -> item.itemId().equals(itemId) && item.state() == ItemState.PENDING);
            if (!stillPending) {
                reevaluateOpenChildWaitsAfterDeadline(parentRun);
                return;
            }
            Instant now = clock.instant();
            if (now.isBefore(deadline)) {
                long remainingMillis = Math.max(
                        MIN_DEADLINE_RETRY_MILLIS, Duration.between(now, deadline).toMillis());
                armDeadlineTask(key, parentRun, itemId, deadline, remainingMillis, 0);
                return;
            }
            suspensionService.expireOpenForRun(parentRun, now);
            reevaluateOpenChildWaitsAfterDeadline(parentRun);
        } catch (SessionNotFoundException notFound) {
            LOGGER.debug(
                    "Child-wait deadline skipped because run/session is missing for {}: {}",
                    parentRun,
                    safeMessage(notFound));
        } catch (SessionConflictException conflict) {
            if (isChildWaitStillPending(parentRun, itemId)) {
                retryChildWaitDeadline(key, parentRun, itemId, deadline, errorAttempt, conflict);
            } else {
                reevaluateOpenChildWaitsAfterDeadline(parentRun);
            }
        } catch (RuntimeException error) {
            if (isNotAccepting()) {
                return;
            }
            if (error instanceof JaException ja
                    && ja.errorCode() == JaErrorCode.SUSPENSION_CONFLICT
                    && !isChildWaitStillPending(parentRun, itemId)) {
                reevaluateOpenChildWaitsAfterDeadline(parentRun);
                return;
            }
            retryChildWaitDeadline(key, parentRun, itemId, deadline, errorAttempt, error);
        }
    }

    /**
     * Re-checks whether {@code itemId} remains pending after a conflict error, treating transient
     * read failures as still pending so the deadline retry loop stays conservative.
     */
    private boolean isChildWaitStillPending(RunKey parentRun, String itemId) {
        if (isNotAccepting()) {
            return false;
        }
        try {
            Optional<SuspensionBatch> openOpt = store.findOpen(parentRun);
            return openOpt.isPresent()
                    && openOpt.get().state() == SuspensionState.OPEN
                    && openOpt.get().items().stream().anyMatch(
                            item -> item.itemId().equals(itemId) && item.state() == ItemState.PENDING);
        } catch (SessionNotFoundException notFound) {
            return false;
        } catch (RuntimeException readError) {
            return true;
        }
    }

    /** Schedules a bounded exponential-backoff retry after a transient deadline callback error. */
    private void retryChildWaitDeadline(
            String key,
            RunKey parentRun,
            String itemId,
            Instant deadline,
            int errorAttempt,
            RuntimeException error) {
        if (isNotAccepting()) {
            return;
        }
        if (errorAttempt >= MAX_DEADLINE_ERROR_RETRIES) {
            LOGGER.warn(
                    "Child-wait deadline expiry exhausted {} retries for {}: {}",
                    MAX_DEADLINE_ERROR_RETRIES,
                    parentRun,
                    safeMessage(error));
            return;
        }
        long delayMillis = deadlineRetryDelayMillis(errorAttempt);
        LOGGER.debug(
                "Child-wait deadline expiry failed for {} (attempt {}/{}), retrying in {}ms: {}",
                parentRun,
                errorAttempt + 1,
                MAX_DEADLINE_ERROR_RETRIES,
                delayMillis,
                safeMessage(error));
        armDeadlineTask(key, parentRun, itemId, deadline, delayMillis, errorAttempt + 1);
    }

    /** Computes capped exponential backoff for transient child-wait deadline retry attempts. */
    private static long deadlineRetryDelayMillis(int errorAttempt) {
        int shift = Math.min(Math.max(errorAttempt, 0), 5);
        long delay = DEADLINE_ERROR_RETRY_BASE_MILLIS << shift;
        return Math.min(DEADLINE_ERROR_RETRY_MAX_MILLIS, delay);
    }

    /** Tracks one unsatisfied {@code CHILD_WAIT} item needing a scheduled deadline expiry task. */
    private record PendingChildWaitDeadline(String itemId, Instant deadline) {
    }

    /**
     * Publishes a runtime-originated lifecycle event through the owning session's live or
     * suspended handle so middleware observers ({@code observeRun}) and {@link LiveEventChannel}
     * both receive it, falling back to the live channel when no session facade is cached.
     */
    private void publishRunEvent(RunKey runKey, AgentEvent event) {
        AgentSession cached = sessions.get(runKey.sessionKey());
        if (cached != null) {
            cached.publishRunEvent(runKey, event);
            return;
        }
        if (liveEventChannel == null) {
            return;
        }
        try {
            publishLiveEnvelope(runKey, null, event);
        } catch (RuntimeException error) {
            LOGGER.debug(
                    "Failed fallback live event publish for {}: {}",
                    runKey,
                    safeMessage(error));
        } finally {
            try {
                if (event instanceof AgentEvent.RunCompleted
                        || event instanceof AgentEvent.RunFailed
                        || (event instanceof AgentEvent.SubRunEnded
                                && isRunTerminalForSequenceCleanup(runKey))) {
                    releaseLiveSequence(runKey);
                }
            } catch (RuntimeException ignored) {
                // Auxiliary sequence cleanup must never suppress child-wait wakeup.
            }
        }
    }

    /**
     * Delegates live sequence allocation and publication atomically to the authoritative
     * {@link EventDelivery} owner so overlapping runtime generations never reorder live frames.
     */
    void publishLiveEnvelope(RunKey runKey, Long journalCursor, AgentEvent event) {
        if (liveEventChannel == null) {
            return;
        }
        eventDelivery.publishLive(runKey, journalCursor, event);
    }

    /** Returns whether {@code runKey} is already terminal or absent for fallback sequence cleanup. */
    private boolean isRunTerminalForSequenceCleanup(RunKey runKey) {
        try {
            return store.findRun(runKey)
                    .map(run -> run.state().isTerminal())
                    .orElse(true);
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    /** Releases the per-run live sequence counter while advancing {@link EventDelivery}'s high water. */
    private void releaseLiveSequence(RunKey runKey) {
        eventDelivery.releaseLiveSequence(runKey);
    }

    /** Resolves parent profile and depth for built-in delegation tools. */
    private Optional<SubRunParentScope> resolveParentScope(RunKey parentRun) {
        return store.findRun(parentRun)
                .map(run -> new SubRunParentScope(run.profile(), run.subrunDepth()));
    }

    /** Schedules a delayed pending-resume retry after a transient lookup or dispatch failure. */
    private void schedulePendingResumeRetry(RunKey runKey) {
        schedulePendingResumeRetry(runKey, 100L);
    }

    /** Schedules a delayed pending-resume retry with a caller-supplied backoff delay. */
    private void schedulePendingResumeRetry(RunKey runKey, long delayMillis) {
        if (isNotAccepting()) {
            return;
        }
        long boundedDelay = Math.max(10L, delayMillis);
        try {
            reconcileScheduler.schedule(
                    () -> {
                        if (!isNotAccepting()) {
                            enqueuePendingResume(runKey);
                        }
                    },
                    boundedDelay,
                    TimeUnit.MILLISECONDS);
        } catch (RuntimeException ignored) {
            // Runtime shutting down; durable state remains recoverable on restart.
        }
    }

    /** Routes a {@code READY} suspension wakeup with eviction pinning and transient retry. */
    private void onSuspensionReady(RunKey runKey) {
        cancelScheduledDeadlinesForRun(runKey);
        if (isNotAccepting()) {
            return;
        }
        try {
            Optional<AgentSession> sessionOpt = openPinnedSessionForResume(runKey.sessionKey());
            if (sessionOpt.isEmpty()) {
                return;
            }
            AgentSession session = sessionOpt.get();
            try {
                session.resumeReadyRun(runKey);
            } finally {
                session.unpinForAdmission();
            }
        } catch (RuntimeException error) {
            LOGGER.debug(
                    "Initial READY wakeup failed for {}: {}",
                    runKey,
                    safeMessage(error));
            schedulePendingResumeRetry(runKey);
        }
    }

    /** Submits one fenced {@code RunEngine.advance} execution transferring ownership of {@code runPermit}. */
    private void dispatchAdvance(
            RunKey runKey,
            ExecutionFence fence,
            ExecutionAdmissionController.AdmissionPermit runPermit) {
        if (isNotAccepting()) {
            if (runPermit != null) {
                runPermit.close();
            }
            return;
        }
        boolean transferred = false;
        try {
            Optional<AgentSession> sessionOpt = openPinnedSessionForResume(runKey.sessionKey());
            if (sessionOpt.isEmpty()) {
                return;
            }
            AgentSession session = sessionOpt.get();
            try {
                transferred = true;
                session.advanceClaimedRun(runKey, fence, runPermit);
            } finally {
                session.unpinForAdmission();
            }
        } catch (RuntimeException error) {
            LOGGER.warn(
                    "Run advance failed for {}: {}",
                    runKey,
                    safeMessage(error));
            schedulePendingResumeRetry(runKey);
        } finally {
            if (!transferred && runPermit != null) {
                runPermit.close();
            }
        }
    }

    /** Captures one atomic extension view yielding aligned tools, sections, and contributors. */
    private RunEngine.TurnCatalogSnapshot captureTurnCatalog(RunProfile profile) {
        ExtensionRegistry.CatalogView view = extensionRegistry.currentView();
        ToolCatalog toolCatalog = extensionRegistry.mergeToolCatalog(baseTools, view);
        Map<String, PromptSection> merged = new LinkedHashMap<>();
        for (PromptSection section : basePromptSections) {
            merged.put(section.name(), section);
        }
        if (profile != null) {
            for (PromptSection section : profile.promptSections()) {
                merged.put(section.name(), section);
            }
        }
        List<PromptSection> sections =
                extensionRegistry.mergePromptSections(List.copyOf(merged.values()), view);
        List<ContextContributor> contributors =
                extensionRegistry.mergeContextContributors(contextContributors, view);
        return new RunEngine.TurnCatalogSnapshot(toolCatalog, sections, contributors);
    }

    /** Builds the decoupled collaborator bundle passed into each {@link AgentSession}. */
    private AgentSession.SessionDependencies sessionDependencies() {
        return new AgentSession.SessionDependencies(
                store,
                store,
                store,
                store,
                liveEventChannel,
                streamEpoch,
                suspensionService,
                recoveryValidator,
                subRunExecutor,
                runEngine,
                runDispatcher,
                runReconciler,
                resultResolver,
                compactionStrategy,
                contextPolicy,
                tokenEstimator,
                providerRegistry,
                attachmentPolicy,
                profileResolver,
                defaultProfile(),
                defaultProfileId,
                profileCeiling,
                maxTurns,
                this::findOutputContract,
                this::tools,
                approvalPolicy,
                systemPrompt,
                basePromptSections,
                extensionRegistry::currentPromptSections,
                this::captureTurnCatalog,
                maxTokens,
                temperature,
                pendingQueuePolicy,
                middlewares,
                executor,
                clock,
                instanceId,
                executingClaimLease,
                shutdownTimeout,
                this::removeSession,
                this::onRunParked,
                admissionController,
                () -> runtimeState.get() == RuntimeState.RUNNING,
                this::enqueuePendingChild,
                new AgentSession.PendingResumeScheduler() {
                    @Override
                    public void enqueue(RunKey runKey) {
                        enqueuePendingResume(runKey);
                    }

                    @Override
                    public void scheduleRetry(RunKey runKey, long delayMillis) {
                        schedulePendingResumeRetry(runKey, delayMillis);
                    }
                },
                inFlightAdmissions::incrementAndGet,
                inFlightAdmissions::decrementAndGet,
                costEstimator,
                ttftTimeout,
                toolOutputProjector,
                compactionDeadlineScheduler,
                operationalMetrics,
                eventDelivery::nextLiveSequence,
                this::releaseLiveSequence,
                this::publishLiveEnvelope,
                this::cancelScheduledDeadlinesForRun);
    }

    /** Logs pre-claim recovery rejections with sanitized diagnostics. */
    private void logRecoveryRejection(
            RunKey runKey, RecoveryValidationResult.Rejected rejected) {
        String reason = SensitiveDataSanitizer.sanitizeDiagnostic(rejected.reason(), MAX_DIAGNOSTIC_CHARS);
        if (!rejected.terminal()) {
            LOGGER.debug(
                    "Skipping recovery for {}: code={}, reason={}", runKey, rejected.code(), reason);
            return;
        }
        String registrationHint = "OUTPUT_CONTRACT_MISSING".equals(rejected.code())
                        || "OUTPUT_CONTRACT_MISMATCH".equals(rejected.code())
                ? "; recoverable structured runs require a matching contract registered with AgentRuntime.Builder.outputContract(...)"
                : "";
        LOGGER.warn(
                "Recovery rejected for {}: code={}, reason={}{}",
                runKey,
                rejected.code(),
                reason,
                registrationHint);
        AgentSession localSession = sessions.get(runKey.sessionKey());
        if (localSession != null) {
            localSession.failLiveObserversForRecoveryRejection(runKey, rejected);
        }
    }

    /** Resolves a same-runtime contract pinned to an observer of the exact run key. */
    private Optional<OutputContract<?>> findPinnedOutputContract(RunKey runKey, String contractId) {
        AgentSession localSession = sessions.get(runKey.sessionKey());
        return localSession == null
                ? Optional.empty()
                : localSession.findPinnedOutputContract(runKey, contractId);
    }

    /** Checks whether a model route is resolvable by the configured provider registry. */
    private boolean isModelRegistered(ModelRef modelRef) {
        try {
            providerRegistry.resolve(modelRef);
            return true;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    /** Creates the same redacted profile summary for static and session-scoped diagnostics. */
    private static RuntimeDescription.ProfileSummary summarizeProfile(RunProfile profile) {
        return new RuntimeDescription.ProfileSummary(
                profile.id(),
                profile.displayName(),
                profile.defaultModel().provider(),
                profile.defaultModel().model(),
                profile.candidateModels().stream()
                        .map(ref -> ref.provider() + ":" + ref.model())
                        .toList(),
                profile.allowedTools(),
                profile.mcpServerIds(),
                profile.defaultOutputContractId() != null);
    }

    /** Returns whether the live merged catalog still contains the named tool. */
    private boolean isToolRegistered(String toolName) {
        try {
            return tools().find(toolName).isPresent();
        } catch (RuntimeException error) {
            return false;
        }
    }

    /** Validates one profile locally without invoking remote providers. */
    private void validateProfile(
            RunProfile profile,
            Set<String> availableTools,
            List<ValidationIssue> issues) {
        String prefix = "profiles." + profile.id();
        validateModel(profile.defaultModel(), prefix + ".defaultModel", issues);
        for (int index = 0; index < profile.candidateModels().size(); index++) {
            ModelRef candidate = profile.candidateModels().get(index);
            if (!candidate.equals(profile.defaultModel())) {
                validateModel(candidate, prefix + ".candidateModels[" + index + "]", issues);
            }
        }
        if (profile.defaultOutputContractId() != null
                && !outputContracts.containsKey(profile.defaultOutputContractId())) {
            issues.add(ValidationIssue.error(
                    "OUTPUT_CONTRACT_NOT_FOUND",
                    prefix + ".defaultOutputContractId",
                    "Output contract '" + profile.defaultOutputContractId() + "' is not registered",
                    "Register the contract via outputContract(...) or clear defaultOutputContractId"));
        }
        for (String toolName : profile.allowedTools()) {
            if (!availableTools.contains(toolName)) {
                issues.add(ValidationIssue.warning(
                        "UNKNOWN_ALLOWED_TOOL",
                        prefix + ".allowedTools",
                        "Allowed tool '" + toolName + "' is not currently registered",
                        "Register the tool or refresh the extension supplying it"));
            }
        }
    }

    /** Validates provider resolution and local credential availability for one model reference. */
    private void validateModel(ModelRef modelRef, String field, List<ValidationIssue> issues) {
        ModelProvider provider = null;
        try {
            provider = providerRegistry.resolve(modelRef);
        } catch (RuntimeException error) {
            issues.add(ValidationIssue.error(
                    "PROVIDER_NOT_FOUND",
                    field,
                    "No provider registered for api '" + modelRef.api() + "'",
                    "Register a matching ModelProvider in providerRegistry"));
        }
        validateModelWithProvider(modelRef, provider, field, issues);
    }

    /**
     * Validates local credential availability against a concrete {@link ModelProvider} without
     * re-querying {@link ProviderRegistry}, allowing standalone providers (such as
     * {@link ModelSummaryGenerator}) to report accurate credential requirements.
     */
    private void validateModelWithProvider(
            ModelRef modelRef,
            ModelProvider provider,
            String field,
            List<ValidationIssue> issues) {
        boolean requiresCredential = provider != null
                ? provider.requiresCredential(modelRef)
                : (!ModelApi.MOCK.equals(modelRef.api()) && !modelRef.isAnonymous());
        if (!requiresCredential) {
            return;
        }
        String credentialId = modelRef.credentialId();
        if (credentialId == null || credentialId.isBlank()) {
            issues.add(ValidationIssue.warning(
                    "CREDENTIAL_ID_MISSING",
                    field + ".credentialId",
                    "Credential id is missing for built-in authenticated route",
                    "Configure a credentialId or call withoutCredential() for keyless endpoints"));
            return;
        }
        Optional<Boolean> providerAvailability =
                provider != null ? provider.hasCredential(modelRef) : Optional.empty();
        boolean credentialAvailable;
        if (providerAvailability.isPresent()) {
            credentialAvailable = Boolean.TRUE.equals(providerAvailability.get());
        } else {
            Optional<String> secret = credentialResolver.resolve(credentialId);
            credentialAvailable = secret != null && secret.isPresent() && !secret.get().isBlank();
        }
        if (!credentialAvailable) {
            issues.add(ValidationIssue.warning(
                    "CREDENTIAL_MISSING",
                    field + ".credentialId",
                    "Credential '" + credentialId + "' is not resolved locally",
                    "Provide the credential via environment or CredentialResolver"));
        }
    }

    /** Records a redacted capability summary for one model route. */
    private static void recordModelCapabilities(Map<String, String> target, ModelRef modelRef) {
        if (modelRef == null) {
            return;
        }
        String key = formatModelRef(modelRef);
        if (target.containsKey(key)) {
            return;
        }
        ModelCapabilities caps = modelRef.capabilities();
        target.put(
                key,
                "tools=" + caps.tools()
                        + ",nativeJsonSchema=" + caps.nativeJsonSchema()
                        + ",nativeJsonSchemaWithTools=" + caps.nativeJsonSchemaWithTools()
                        + ",namedToolChoice=" + caps.namedToolChoice()
                        + ",modalities=" + caps.inputModalities());
    }

    /** Records the latest access sequence for LRU idle-session eviction. */
    private void touchSession(AgentSession session) {
        sessions.computeIfPresent(session.key(), (ignored, current) -> {
            if (current == session) {
                sessionAccessOrder.put(session, accessSequence.incrementAndGet());
            }
            return current;
        });
    }

    /**
     * Evicts least-recently-used idle session facades when the cache exceeds
     * {@link #maxCachedSessions()}, leaving active, suspended, unknown, or compacting sessions pinned.
     */
    private void evictIdleSessionsIfNeeded(SessionKey protectedKey) {
        if (sessions.size() <= maxCachedSessions) {
            return;
        }
        List<AgentSession> evicted = new ArrayList<>();
        try {
            synchronized (evictionLock) {
                int excess = sessions.size() - maxCachedSessions;
                if (excess <= 0) {
                    return;
                }
                List<Map.Entry<SessionKey, AgentSession>> candidates = new ArrayList<>(sessions.entrySet());
                candidates.sort(Comparator.comparingLong(
                        entry -> sessionAccessOrder.getOrDefault(entry.getValue(), 0L)));
                for (Map.Entry<SessionKey, AgentSession> entry : candidates) {
                    if (excess <= 0) {
                        break;
                    }
                    SessionKey candidateKey = entry.getKey();
                    if (candidateKey.equals(protectedKey)) {
                        continue;
                    }
                    AgentSession candidate = entry.getValue();
                    if (!candidate.tryClaimIdleForEviction()) {
                        continue;
                    }
                    evicted.add(candidate);
                    if (sessions.remove(candidateKey, candidate)) {
                        sessionAccessOrder.remove(candidate);
                        excess--;
                    }
                }
            }
        } finally {
            for (AgentSession session : evicted) {
                closeQuietly("evictedSession:" + session.key().sessionId(), session::finishEvictedClose);
            }
        }
    }

    /** Removes a closed facade without affecting durable store state. */
    private void removeSession(AgentSession session) {
        sessions.remove(session.key(), session);
        sessionAccessOrder.remove(session);
    }

    /** Waits briefly within the remaining shutdown budget for an executor to terminate. */
    private void awaitExecutorTermination(
            String executorName, ExecutorService service, long startNanos, long budgetNanos) {
        long elapsed = Math.max(0L, System.nanoTime() - startNanos);
        long remaining = budgetNanos > elapsed ? budgetNanos - elapsed : 0L;
        long waitNanos = Math.min(
                TimeUnit.MILLISECONDS.toNanos(EXECUTOR_TERMINATION_WAIT_MILLIS), remaining);
        long waitedMillis = TimeUnit.NANOSECONDS.toMillis(waitNanos);
        boolean terminated;
        try {
            terminated = service.awaitTermination(waitNanos, TimeUnit.NANOSECONDS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            LOGGER.warn(
                    "Runtime close interrupted while awaiting executor termination: executor={}, waitedMs={}, activeThreads={}",
                    executorName,
                    waitedMillis,
                    activeExecutorThreads(service));
            return;
        }
        if (!terminated) {
            LOGGER.warn(
                    "Runtime close timed out awaiting executor termination: executor={}, waitedMs={}, activeThreads={}, shutdownNowIssued=true",
                    executorName,
                    waitedMillis,
                    activeExecutorThreads(service));
        }
    }

    /** Reports active global runs or tools from {@link ExecutionAdmissionController} for diagnostics. */
    private int activeExecutorThreads(ExecutorService service) {
        if (service == executor) {
            return admissionController.activeGlobalRuns();
        }
        if (service == toolExecutor) {
            return admissionController.activeGlobalTools();
        }
        return -1;
    }

    /** Executes one cleanup step while isolating runtime exceptions so shutdown always proceeds. */
    private static void closeQuietly(String label, Runnable action) {
        try {
            action.run();
        } catch (RuntimeException error) {
            LOGGER.warn("Failed closing {} during runtime shutdown: {}", label, safeMessage(error));
        }
    }

    /** Converts a duration to nanoseconds with saturation for very large caller timeouts. */
    private static long nanosSaturated(Duration timeout) {
        try {
            return timeout.toNanos();
        } catch (ArithmeticException error) {
            return Long.MAX_VALUE;
        }
    }

    /** Bounds the closed-instance registry so long-running processes do not leak ids. */
    private static void trimClosedInstances() {
        while (CLOSED_INSTANCES.size() > MAX_CLOSED_INSTANCES) {
            var iterator = CLOSED_INSTANCES.iterator();
            if (iterator.hasNext()) {
                iterator.next();
                iterator.remove();
            } else {
                break;
            }
        }
    }

    /** Rejects new operations once draining, closing, or closed. */
    private void ensureOpen() {
        RuntimeState current = runtimeState.get();
        if (current != RuntimeState.RUNNING) {
            throw JaException.executionRejected("Agent runtime is " + current);
        }
    }

    /** Returns {@code true} when background scheduling must stop admitting new work. */
    private boolean isNotAccepting() {
        return runtimeState.get() != RuntimeState.RUNNING;
    }

    /** Returns {@code true} once forced shutdown ({@code CLOSING}/{@code CLOSED}) has begun. */
    private boolean isClosingOrClosed() {
        RuntimeState state = runtimeState.get();
        return state == RuntimeState.CLOSING || state == RuntimeState.CLOSED;
    }

    /** Validates unique section names and stably sorts by {@code (order, name)}. */
    private static List<PromptSection> sortedPromptSections(List<PromptSection> sections) {
        List<PromptSection> sorted = new ArrayList<>(sections);
        sorted.sort(Comparator.comparingInt(PromptSection::order).thenComparing(PromptSection::name));
        Set<String> names = new HashSet<>();
        for (PromptSection section : sorted) {
            if (!names.add(section.name())) {
                throw JaException.invalidArgument("Duplicate prompt section: " + section.name());
            }
        }
        return List.copyOf(sorted);
    }

    /** Stably sorts middleware by ascending order while preserving registration order on ties. */
    private static List<AgentMiddleware> sortedMiddlewares(List<AgentMiddleware> middlewares) {
        List<AgentMiddleware> sorted = new ArrayList<>(middlewares);
        sorted.sort(Comparator.comparingInt(AgentMiddleware::order));
        return List.copyOf(sorted);
    }

    /** Formats a model reference without endpoint secrets. */
    private static String formatModelRef(ModelRef modelRef) {
        return modelRef.provider() + ":" + modelRef.api() + ":" + modelRef.model();
    }

    /** Sanitizes throwable diagnostics before logging or reporting in validation issues. */
    private static String safeMessage(Throwable error) {
        String raw = error.getMessage() == null || error.getMessage().isBlank()
                ? error.getClass().getSimpleName()
                : error.getMessage();
        return SensitiveDataSanitizer.sanitizeDiagnostic(raw, MAX_DIAGNOSTIC_CHARS);
    }

    /** Internal result of normalizing builder profiles, default model, and settings credentials. */
    private record ProfileResolution(
            Map<String, RunProfile> profiles,
            String defaultProfileId,
            ModelRef defaultModel,
            CredentialResolver credentialResolver) {
    }

    /**
     * Mutable composition builder producing an immutable {@link AgentRuntime}.
     *
     * @author kongweiguang
     */
    public static final class Builder {
        private RuntimeSettings settings;
        private ModelRef model;
        private ProviderRegistry providerRegistry;
        private CredentialResolver credentialResolver = Credentials.fromEnvironment();
        private boolean customCredentialResolver;
        private String systemPrompt = "";
        private final List<PromptSection> promptSections = new ArrayList<>();
        private final Map<String, RunProfile> profiles = new LinkedHashMap<>();
        private String defaultProfileId;
        private RunProfileResolver profileResolver;
        private ProfileCeiling profileCeiling = ProfileCeiling.unrestricted();
        private final ToolCatalog tools = new ToolCatalog();
        private final List<AgentMiddleware> middlewares = new ArrayList<>();
        private final List<ToolGuardrail> guardrails = new ArrayList<>();
        private final List<ContextContributor> contextContributors = new ArrayList<>();
        private TurnPlanner turnPlanner;
        private ModelRouter modelRouter;
        private CostEstimator costEstimator;
        private CostPolicy costPolicy = CostPolicy.TRACK_IF_AVAILABLE;
        private OkHttpTransportOptions transportOptions = OkHttpTransportOptions.defaults();
        private ExecutionTraceBridge traceBridge;
        private OperationalMetrics operationalMetrics = OperationalMetrics.noop();
        private final List<AgentExtension> extensions = new ArrayList<>();
        private final Set<String> extensionIds = new HashSet<>();
        private AgentStore store;
        private LiveEventChannel liveEventChannel;
        private EventDelivery eventDelivery;
        private Long streamEpoch;
        private Duration journalPollInterval = DEFAULT_JOURNAL_POLL_INTERVAL;
        private Duration maxSubscriptionLifetime;
        private Duration ttftTimeout;
        private ContextBudget contextBudget = ContextBudget.defaults();
        private ContextPolicy contextPolicy;
        private TokenEstimator tokenEstimator = new DefaultTokenEstimator();
        private Integer maxTokens;
        private Double temperature;
        private CompactionStrategy compactionStrategy = new DefaultCompactionStrategy();
        private RunBudget defaultBudget = RunBudget.unlimited();
        private ToolExecutionPolicy toolExecutionPolicy = ToolExecutionPolicy.defaults();
        private LoopGuardPolicy loopGuardPolicy = LoopGuardPolicy.defaults();
        private PromptCachePolicy promptCachePolicy = PromptCachePolicy.off();
        private ExecutionAdmissionPolicy admissionPolicy = ExecutionAdmissionPolicy.defaults();
        private PendingQueuePolicy pendingQueuePolicy = PendingQueuePolicy.defaults();
        private QueueDrainMode steeringMode = QueueDrainMode.ONE_AT_A_TIME;
        private QueueDrainMode followUpMode = QueueDrainMode.ONE_AT_A_TIME;
        private int maxTurns = Integer.MAX_VALUE;
        private ToolOutputProjector toolOutputProjector = new DefaultToolOutputProjector();
        private ThinkingLevel thinkingLevel = ThinkingLevel.OFF;
        private JsonSchemaValidator schemaValidator = new NetworkntJsonSchemaValidator();
        private Duration shutdownTimeout = Duration.ofSeconds(5L);
        private ApprovalPolicy approvalPolicy = ApprovalPolicy.defaults();
        private Clock clock = Clock.systemUTC();
        private AttachmentLimits attachmentLimits = AttachmentLimits.defaults();
        private final Map<String, OutputContract<?>> outputContracts = new LinkedHashMap<>();
        private SubRunPolicy subRunPolicy = SubRunPolicy.defaults();
        private boolean enableAskUserTool = true;
        private boolean enableSubtaskTool;
        private boolean autoRecovery;
        private Duration recoveryInterval = DEFAULT_RECOVERY_INTERVAL;
        private int maxCachedSessions = DEFAULT_MAX_CACHED_SESSIONS;
        private String instanceId;
        private Duration executingClaimLease = Duration.ofMinutes(5L);

        /** Creates an empty builder with local deterministic defaults. */
        private Builder() {
        }

        /**
         * Applies a validated {@link RuntimeSettings} snapshot onto this builder.
         *
         * <p>Starters bind Spring or Solon properties into {@link RuntimeSettings} first, then call
         * this method once before applying explicit bean overrides.
         */
        public Builder settings(RuntimeSettings value) {
            settings = Objects.requireNonNull(value, "settings");
            if (value.systemPrompt() != null) {
                systemPrompt = value.systemPrompt();
            }
            thinkingLevel = value.thinkingLevel();
            maxTokens = value.maxTokens();
            temperature = value.temperature();
            transportOptions = value.httpOptions();
            maxTurns = value.maxTurns();
            contextBudget = value.contextBudget();
            contextPolicy = value.contextPolicy();
            defaultBudget = value.runBudget();
            toolExecutionPolicy = value.toolExecutionPolicy();
            loopGuardPolicy = value.loopGuardPolicy();
            promptCachePolicy = value.promptCachePolicy();
            admissionPolicy = value.admissionPolicy();
            shutdownTimeout = value.shutdownTimeout();
            executingClaimLease = value.executingClaimLease();
            maxSubscriptionLifetime = value.sseMaxTimeout();
            ttftTimeout = value.ttftTimeout();
            return this;
        }

        /** Registers a server-owned {@link RunProfile} by its unique identifier. */
        public Builder profile(RunProfile value) {
            Objects.requireNonNull(value, "profile");
            if (profiles.containsKey(value.id())) {
                throw JaException.invalidArgument("Duplicate profile id: " + value.id());
            }
            profiles.put(value.id(), value);
            return this;
        }

        /**
         * Sets the session-scoped dynamic profile resolver.
         *
         * <p>Dynamic resolution and static {@link #profile(RunProfile)} registrations are
         * mutually exclusive and are rejected together at {@link #build()} time. This prevents a
         * revoked dynamic profile from silently falling back to a static definition. A separate
         * {@link #model(ModelRef)} remains allowed for compaction summary defaults and other
         * runtime-level model uses; it does not create a static run profile in dynamic mode.
         */
        public Builder profileResolver(RunProfileResolver value) {
            profileResolver = Objects.requireNonNull(value, "profileResolver");
            return this;
        }

        /** Sets the runtime-wide upper bound applied to every static or dynamic run profile. */
        public Builder profileCeiling(ProfileCeiling value) {
            profileCeiling = Objects.requireNonNull(value, "profileCeiling");
            return this;
        }

        /** Selects which registered profile serves as the default for runs omitting {@code profileId}. */
        public Builder defaultProfile(String profileId) {
            if (profileId == null || profileId.isBlank()) {
                throw JaException.invalidArgument("defaultProfile cannot be blank");
            }
            defaultProfileId = profileId.strip();
            return this;
        }

        /** Sets the default model route. */
        public Builder model(ModelRef value) {
            model = Objects.requireNonNull(value, "model");
            return this;
        }

        /** Sets an explicit provider registry, bypassing default provider discovery. */
        public Builder providerRegistry(ProviderRegistry value) {
            providerRegistry = Objects.requireNonNull(value, "providerRegistry");
            return this;
        }

        /** Sets the credential resolution port used by default providers. */
        public Builder credentialResolver(CredentialResolver value) {
            credentialResolver = Objects.requireNonNull(value, "credentialResolver");
            customCredentialResolver = true;
            return this;
        }

        /** Sets the base system prompt without replacing extension prompt sections. */
        public Builder systemPrompt(String value) {
            systemPrompt = Objects.requireNonNull(value, "systemPrompt");
            return this;
        }

        /** Adds one named prompt section. */
        public Builder promptSection(String name, int order, String content) {
            return promptSection(new PromptSection(name, order, content));
        }

        /** Adds one named prompt section. */
        public Builder promptSection(PromptSection value) {
            promptSections.add(Objects.requireNonNull(value, "promptSection"));
            return this;
        }

        /** Registers one tool strategy while reserving the synthetic structured-output tool name. */
        public Builder tool(AgentTool value) {
            Objects.requireNonNull(value, "tool");
            rejectReservedToolName(value.definition().name());
            tools.register(value);
            return this;
        }

        /** Scans and registers all {@code @JaTool}-annotated methods on an object. */
        public Builder toolsFromObject(Object bean) {
            tools.registerObject(bean);
            return this;
        }

        /**
         * Registers a dynamic extension whose snapshot tools and prompt sections are managed
         * atomically by {@link ExtensionRegistry} rather than copied statically at build time.
         */
        public Builder extension(AgentExtension value) {
            Objects.requireNonNull(value, "extension");
            var snapshot = Objects.requireNonNull(value.snapshot(), "extension snapshot");
            String id = snapshot.extensionId();
            if (!extensionIds.add(id)) {
                throw JaException.invalidArgument("Duplicate extension id: " + id);
            }
            extensions.add(value);
            return this;
        }

        /** Adds one middleware to the stable order chain. */
        public Builder middleware(AgentMiddleware value) {
            middlewares.add(Objects.requireNonNull(value, "middleware"));
            return this;
        }

        /** Adds one preflight guardrail. */
        public Builder guardrail(ToolGuardrail value) {
            guardrails.add(Objects.requireNonNull(value, "guardrail"));
            return this;
        }

        /** Registers a dynamic token-budgeted context contributor. */
        public Builder contextContributor(ContextContributor value) {
            contextContributors.add(Objects.requireNonNull(value, "contextContributor"));
            return this;
        }

        /** Sets the optional per-turn planning hook constrained by frozen run profiles. */
        public Builder turnPlanner(TurnPlanner value) {
            turnPlanner = Objects.requireNonNull(value, "turnPlanner");
            return this;
        }

        /** Sets the model router ordering candidate fallback models. */
        public Builder modelRouter(ModelRouter value) {
            modelRouter = Objects.requireNonNull(value, "modelRouter");
            return this;
        }

        /** Sets the cost estimator used for monetary budget accounting. */
        public Builder costEstimator(CostEstimator value) {
            costEstimator = Objects.requireNonNull(value, "costEstimator");
            return this;
        }

        /** Sets the explicit pricing-strictness policy applied to default run budgets. */
        public Builder costPolicy(CostPolicy value) {
            costPolicy = Objects.requireNonNull(value, "costPolicy");
            return this;
        }

        /** Sets HTTP transport options used when this runtime creates its default provider registry. */
        public Builder transportOptions(OkHttpTransportOptions value) {
            transportOptions = Objects.requireNonNull(value, "transportOptions");
            return this;
        }

        /** Sets the positive journal catch-up poll interval used by {@link EventDeliveryOptions}. */
        public Builder journalPollInterval(Duration value) {
            Objects.requireNonNull(value, "journalPollInterval");
            if (value.isZero() || value.isNegative()) {
                throw JaException.invalidArgument("journalPollInterval must be positive");
            }
            journalPollInterval = value;
            return this;
        }

        /** Sets the positive maximum SSE subscription lifetime used by {@link EventDeliveryOptions}. */
        public Builder maxSubscriptionLifetime(Duration value) {
            Objects.requireNonNull(value, "maxSubscriptionLifetime");
            if (value.isZero() || value.isNegative()) {
                throw JaException.invalidArgument("maxSubscriptionLifetime must be positive");
            }
            maxSubscriptionLifetime = value;
            return this;
        }

        /** Sets the memory bounds enforced on per-session steering and follow-up queues. */
        public Builder pendingQueuePolicy(PendingQueuePolicy value) {
            pendingQueuePolicy = Objects.requireNonNull(value, "pendingQueuePolicy");
            return this;
        }

        /** Sets the framework-neutral trace propagation bridge. */
        public Builder traceBridge(ExecutionTraceBridge value) {
            traceBridge = Objects.requireNonNull(value, "traceBridge");
            return this;
        }

        /** Sets the framework-neutral operational metrics SPI wired into live runtime gauges. */
        public Builder operationalMetrics(OperationalMetrics value) {
            operationalMetrics = Objects.requireNonNull(value, "operationalMetrics");
            return this;
        }

        /**
         * Sets the authoritative positive stream epoch shared across live event publishing,
         * {@link EventDelivery}, and embedding application SSE headers.
         */
        public Builder streamEpoch(long value) {
            if (value <= 0L) {
                throw JaException.invalidArgument("streamEpoch must be positive");
            }
            streamEpoch = value;
            return this;
        }

        /**
         * Sets an optional positive time-to-first-token (TTFT) ceiling enforced on effective
         * streamed model output (never reset by keepalives or headers).
         */
        public Builder ttftTimeout(Duration value) {
            if (value != null && (value.isZero() || value.isNegative())) {
                throw JaException.invalidArgument("ttftTimeout must be positive");
            }
            ttftTimeout = value;
            return this;
        }

        /** Sets the unified durable {@link AgentStore} implementing all five storage ports. */
        public Builder store(AgentStore value) {
            store = Objects.requireNonNull(value, "store");
            return this;
        }

        /** Sets the transient live event channel backing real-time streaming delivery. */
        public Builder liveEventChannel(LiveEventChannel value) {
            liveEventChannel = Objects.requireNonNull(value, "liveEventChannel");
            return this;
        }

        /**
         * Supplies an externally owned (borrowed) {@link EventDelivery} instance.
         *
         * <p>The runtime requires the borrowed delivery to share the exact same store instance for
         * both {@link EventDelivery#runStore()} and {@link EventDelivery#journal()}, inherits
         * {@link EventDelivery#liveEventChannel()} when unset (rejecting mismatches), binds active
         * SSE subscription metrics to it, inherits its {@link EventDelivery#streamEpoch()}, and
         * delegates monotonic per-run live sequence allocation to it without closing it during
         * {@link AgentRuntime#close()}.
         *
         * @param value non-null borrowed delivery engine
         * @return this builder
         */
        public Builder eventDelivery(EventDelivery value) {
            eventDelivery = Objects.requireNonNull(value, "eventDelivery");
            return this;
        }

        /** Sets the default cumulative run budget. */
        public Builder budget(RunBudget value) {
            defaultBudget = Objects.requireNonNull(value, "budget");
            return this;
        }

        /** Sets the default tool execution timeout, concurrency, and replay policy. */
        public Builder toolExecutionPolicy(ToolExecutionPolicy value) {
            toolExecutionPolicy = Objects.requireNonNull(value, "toolExecutionPolicy");
            return this;
        }

        /** Sets the default loop-detection policy. */
        public Builder loopGuardPolicy(LoopGuardPolicy value) {
            loopGuardPolicy = Objects.requireNonNull(value, "loopGuardPolicy");
            return this;
        }

        /** Sets the default provider-neutral prompt-cache policy. */
        public Builder promptCachePolicy(PromptCachePolicy value) {
            promptCachePolicy = Objects.requireNonNull(value, "promptCachePolicy");
            return this;
        }

        /** Sets the concurrency admission policy governing runs and tool invocations. */
        public Builder admissionPolicy(ExecutionAdmissionPolicy value) {
            admissionPolicy = Objects.requireNonNull(value, "admissionPolicy");
            return this;
        }

        /** Sets the explicit context policy and compaction strategy. */
        public Builder compaction(ContextPolicy policy, CompactionStrategy strategy) {
            contextPolicy = Objects.requireNonNull(policy, "contextPolicy");
            contextBudget = policy.budget();
            compactionStrategy = Objects.requireNonNull(strategy, "compactionStrategy");
            return this;
        }

        /** Sets the approval timeout, argument projection, and policy revision. */
        public Builder approvalPolicy(ApprovalPolicy policy) {
            approvalPolicy = Objects.requireNonNull(policy, "approvalPolicy");
            return this;
        }

        /** Sets the child-run depth, concurrency, inheritance, and tool allow-list policy. */
        public Builder subRunPolicy(SubRunPolicy policy) {
            subRunPolicy = Objects.requireNonNull(policy, "subRunPolicy");
            return this;
        }

        /** Registers one structured-output contract by its stable identity. */
        public Builder outputContract(OutputContract<?> contract) {
            Objects.requireNonNull(contract, "outputContract");
            OutputContract<?> existing = outputContracts.get(contract.id());
            if (existing != null) {
                if (!existing.fingerprint().equals(contract.fingerprint())) {
                    throw JaException.invalidArgument(
                            "OutputContract '" + contract.id()
                                    + "' is already registered with a different fingerprint");
                }
                return this;
            }
            outputContracts.put(contract.id(), contract);
            return this;
        }

        /** Enables the built-in delegation, result, wait, and cancel subtask tools when true. */
        public Builder enableSubtaskTool(boolean enabled) {
            enableSubtaskTool = enabled;
            return this;
        }

        /** Enables the built-in interactive {@code ask_user} tool (enabled by default). */
        public Builder enableAskUserTool(boolean enabled) {
            enableAskUserTool = enabled;
            return this;
        }

        /** Enables automatic periodic background recovery scanning on build. */
        public Builder autoRecovery(boolean enabled) {
            autoRecovery = enabled;
            return this;
        }

        /** Sets the positive sweep interval used by the background recovery scanner. */
        public Builder recoveryInterval(Duration value) {
            Objects.requireNonNull(value, "recoveryInterval");
            if (value.isZero() || value.isNegative()) {
                throw JaException.invalidArgument("recoveryInterval must be positive");
            }
            recoveryInterval = value;
            return this;
        }

        /** Sets the maximum number of idle session facades retained in memory. */
        public Builder maxCachedSessions(int value) {
            if (value <= 0) {
                throw JaException.invalidArgument("maxCachedSessions must be positive");
            }
            maxCachedSessions = value;
            return this;
        }

        /** Sets the finite shutdown deadline applied by runtime closure. */
        public Builder shutdownTimeout(Duration value) {
            Objects.requireNonNull(value, "shutdownTimeout");
            if (value.isNegative()) {
                throw JaException.invalidArgument("shutdownTimeout cannot be negative");
            }
            shutdownTimeout = value;
            return this;
        }

        /** Sets the positive lease duration for active execution claims. */
        public Builder executingClaimLease(Duration value) {
            Objects.requireNonNull(value, "executingClaimLease");
            if (value.isNegative() || value.isZero()) {
                throw JaException.invalidArgument("executingClaimLease must be positive");
            }
            executingClaimLease = value;
            return this;
        }

        /** Sets an explicit stable identity for this runtime instance. */
        public Builder instanceId(String value) {
            if (value != null && value.isBlank()) {
                throw JaException.invalidArgument("instanceId cannot be blank");
            }
            instanceId = value;
            return this;
        }

        /** Sets the server clock used for durable timestamps and leases. */
        public Builder clock(Clock value) {
            clock = Objects.requireNonNull(value, "clock");
            return this;
        }

        /** Sets the attachment byte and count budget enforced before model requests. */
        public Builder attachmentLimits(AttachmentLimits limits) {
            attachmentLimits = Objects.requireNonNull(limits, "attachmentLimits");
            return this;
        }

        /** Sets the token estimator used for context budgeting and compaction decisions. */
        public Builder tokenEstimator(TokenEstimator value) {
            tokenEstimator = Objects.requireNonNull(value, "tokenEstimator");
            return this;
        }

        /** Sets the replaceable JSON Schema validator port. */
        public Builder schemaValidator(JsonSchemaValidator value) {
            schemaValidator = Objects.requireNonNull(value, "schemaValidator");
            return this;
        }

        /** Sets the tool output projection strategy. */
        public Builder toolOutputProjector(ToolOutputProjector value) {
            toolOutputProjector = Objects.requireNonNull(value, "toolOutputProjector");
            return this;
        }

        /** Sets the inner-loop steering drain policy. */
        public Builder steeringMode(QueueDrainMode value) {
            steeringMode = Objects.requireNonNull(value, "steeringMode");
            return this;
        }

        /** Sets the outer-loop follow-up drain policy. */
        public Builder followUpMode(QueueDrainMode value) {
            followUpMode = Objects.requireNonNull(value, "followUpMode");
            return this;
        }

        /** Sets an explicit fail-fast circuit-breaker turn cap. */
        public Builder maxTurns(int value) {
            if (value <= 0) {
                throw JaException.invalidArgument("maxTurns must be positive");
            }
            maxTurns = value;
            return this;
        }

        /** Sets an optional explicit model output token cap forwarded to providers. */
        public Builder maxTokens(Integer value) {
            if (value != null && value <= 0) {
                throw JaException.invalidArgument("maxTokens must be positive");
            }
            maxTokens = value;
            return this;
        }

        /** Sets an optional default sampling temperature override forwarded to providers. */
        public Builder temperature(Double value) {
            if (value != null && (!Double.isFinite(value) || value < 0.0)) {
                throw JaException.invalidArgument("temperature must be finite and non-negative");
            }
            temperature = value;
            return this;
        }

        /** Sets the default reasoning effort level. */
        public Builder thinkingLevel(ThinkingLevel value) {
            thinkingLevel = Objects.requireNonNull(value, "thinkingLevel");
            return this;
        }

        /** Validates required state, synthesizes the default profile when needed, and builds. */
        public AgentRuntime build() {
            for (AgentTool tool : tools.tools()) {
                rejectReservedToolName(tool.definition().name());
            }
            ProfileResolution resolution = resolveProfiles();
            return new AgentRuntime(this, resolution);
        }

        /**
         * Resolves static profiles or selects pure dynamic mode without synthesizing a profile.
         *
         * <p>Static and dynamic ownership are mutually exclusive. Dynamic mode may retain an
         * independent model for compaction, but it never requires one and never creates a static
         * fallback which could resurrect a revoked dynamic profile.
         */
        private ProfileResolution resolveProfiles() {
            boolean dynamic = profileResolver != null;
            if (dynamic && !profiles.isEmpty()) {
                throw JaException.invalidArgument(
                        "Static profile(...) registrations cannot be combined with profileResolver(...); "
                                + "choose one profile owner so revocation cannot fall back to static profiles");
            }
            ModelRef resolvedModel = model;
            CredentialResolver resolvedCredentials = credentialResolver;
            Map<String, RunProfile> resolvedProfiles = new LinkedHashMap<>(profiles);
            if (resolvedModel == null
                    && settings != null
                    && (settings.model() != null || (!dynamic && resolvedProfiles.isEmpty()))) {
                ModelRouteResolver.PrimaryRouteSpec routeSpec = primaryRouteSpec(settings);
                resolvedModel = ModelRouteResolver.resolvePrimary(routeSpec);
                if (!customCredentialResolver && settings.apiKey() != null) {
                    String apiKey = settings.apiKey();
                    String boundCredentialId = ModelRouteResolver.explicitCredentialId(routeSpec);
                    CredentialResolver fallback = credentialResolver;
                    resolvedCredentials = id -> Objects.equals(boundCredentialId, id)
                            ? Optional.of(apiKey)
                            : fallback.resolve(id);
                }
            }
            if (dynamic) {
                String resolvedDefaultId = defaultProfileId == null
                        ? DEFAULT_PROFILE_ID
                        : defaultProfileId;
                return new ProfileResolution(
                        Map.of(), resolvedDefaultId, resolvedModel, resolvedCredentials);
            }

            String resolvedDefaultId = defaultProfileId;
            if (resolvedDefaultId != null) {
                RunProfile selected = resolvedProfiles.get(resolvedDefaultId);
                if (selected == null) {
                    throw JaException.invalidArgument(
                            "Default profile '" + resolvedDefaultId + "' is not registered");
                }
                if (resolvedModel == null) {
                    resolvedModel = selected.defaultModel();
                }
            } else if (resolvedProfiles.containsKey(DEFAULT_PROFILE_ID)) {
                resolvedDefaultId = DEFAULT_PROFILE_ID;
                if (resolvedModel == null) {
                    resolvedModel = resolvedProfiles.get(DEFAULT_PROFILE_ID).defaultModel();
                }
            } else if (resolvedModel == null && !resolvedProfiles.isEmpty()) {
                RunProfile first = resolvedProfiles.values().iterator().next();
                resolvedDefaultId = first.id();
                resolvedModel = first.defaultModel();
            } else {
                if (resolvedModel == null) {
                    throw JaException.invalidArgument("model or profile is required");
                }
                resolvedDefaultId = DEFAULT_PROFILE_ID;
                RunBudget effectiveDefaultBudget = defaultBudget.costPolicy() == CostPolicy.REQUIRE_PRICING
                        || costPolicy == CostPolicy.TRACK_IF_AVAILABLE
                        ? defaultBudget
                        : new RunBudget(
                                defaultBudget.maxModelCalls(),
                                defaultBudget.maxToolCalls(),
                                defaultBudget.maxInputTokens(),
                                defaultBudget.maxOutputTokens(),
                                defaultBudget.maxTotalTokens(),
                                defaultBudget.maxActiveDuration(),
                                defaultBudget.deadline(),
                                defaultBudget.maxCost(),
                                costPolicy);
                RunProfile defaultProfile = RunProfile.builder(DEFAULT_PROFILE_ID, resolvedModel)
                        .displayName("Default")
                        .systemPrompt(systemPrompt)
                        .promptSections(promptSections)
                        .defaultBudget(effectiveDefaultBudget)
                        .toolExecutionPolicy(toolExecutionPolicy)
                        .loopGuardPolicy(loopGuardPolicy)
                        .cachePolicy(promptCachePolicy)
                        .thinkingLevel(thinkingLevel)
                        .subRunPolicy(subRunPolicy)
                        .build();
                resolvedProfiles.put(DEFAULT_PROFILE_ID, defaultProfile);
            }
            return new ProfileResolution(
                    Map.copyOf(resolvedProfiles),
                    resolvedDefaultId,
                    resolvedModel,
                    resolvedCredentials);
        }

        /**
         * Builds the canonical {@link ModelRouteResolver.PrimaryRouteSpec} from
         * {@link RuntimeSettings} without retaining plaintext secrets inside the spec.
         */
        private static ModelRouteResolver.PrimaryRouteSpec primaryRouteSpec(RuntimeSettings value) {
            return new ModelRouteResolver.PrimaryRouteSpec(
                    value.apiProtocol(),
                    value.provider(),
                    value.model(),
                    value.baseUrl(),
                    value.credentialId(),
                    value.apiKey() != null,
                    value.anonymous());
        }

        /** Rejects user tools colliding with the synthetic structured-output protocol tool. */
        private static void rejectReservedToolName(String name) {
            if (ToolFallbackStrategy.isSyntheticTool(name)) {
                throw JaException.invalidArgument(
                        "Tool name '" + name + "' is reserved for structured-output submission");
            }
        }
    }
}
