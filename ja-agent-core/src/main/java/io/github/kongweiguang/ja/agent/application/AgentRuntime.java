/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.domain.spi.CredentialResolver;
import io.github.kongweiguang.ja.ai.domain.spi.Credentials;
import io.github.kongweiguang.ja.ai.domain.spi.ProviderRegistry;
import io.github.kongweiguang.ja.ai.application.media.AttachmentPolicy;
import io.github.kongweiguang.ja.ai.domain.model.AttachmentLimits;
import io.github.kongweiguang.ja.agent.application.output.ToolFallbackStrategy;
import io.github.kongweiguang.ja.agent.application.subrun.DelegateSubtaskTool;
import io.github.kongweiguang.ja.agent.application.subrun.GetSubtaskResultTool;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalPolicy;
import io.github.kongweiguang.ja.agent.domain.context.CompactionStrategy;
import io.github.kongweiguang.ja.agent.domain.context.ContextBudget;
import io.github.kongweiguang.ja.agent.domain.context.ContextPolicy;
import io.github.kongweiguang.ja.agent.domain.context.DefaultCompactionStrategy;
import io.github.kongweiguang.ja.agent.domain.context.DefaultTokenEstimator;
import io.github.kongweiguang.ja.agent.domain.context.PromptSection;
import io.github.kongweiguang.ja.agent.domain.context.TokenEstimator;
import io.github.kongweiguang.ja.agent.domain.extension.AgentExtension;
import io.github.kongweiguang.ja.agent.domain.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.domain.middleware.ToolGuardrail;
import io.github.kongweiguang.ja.agent.domain.output.OutputContract;
import io.github.kongweiguang.ja.agent.domain.session.QueueDrainMode;
import io.github.kongweiguang.ja.agent.domain.session.SessionConflictException;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionNotFoundException;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.domain.session.SessionStore;
import io.github.kongweiguang.ja.agent.domain.subrun.SubRunPolicy;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.DefaultToolOutputProjector;
import io.github.kongweiguang.ja.agent.domain.tool.JsonSchemaValidator;
import io.github.kongweiguang.ja.agent.domain.tool.ToolCatalog;
import io.github.kongweiguang.ja.agent.domain.tool.ToolExecutionMode;
import io.github.kongweiguang.ja.agent.domain.tool.ToolOutputProjector;
import io.github.kongweiguang.ja.agent.infrastructure.schema.NetworkntJsonSchemaValidator;
import io.github.kongweiguang.ja.agent.infrastructure.store.InMemorySessionStore;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Immutable shared runtime configuration and composition root for concurrent isolated sessions.
 *
 * @author kongweiguang
 */
public final class AgentRuntime implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(AgentRuntime.class);
    private static final int MAX_CONCURRENT_RUNS = 10_000;
    private static final long EXECUTOR_TERMINATION_WAIT_MILLIS = 500L;
    private static final Duration APPROVAL_SCAN_INTERVAL = Duration.ofSeconds(30);
    private static final String DEFAULT_TITLE = "New session";
    private static final int MAX_CLOSED_INSTANCES = 1_024;
    /** Tracks runtime instances currently open in this JVM for cross-instance claim ownership. */
    private static final Set<String> OPEN_INSTANCES = ConcurrentHashMap.newKeySet();
    /** Bounded record of recently closed runtime instances for confirmed-owner-loss detection. */
    private static final Set<String> CLOSED_INSTANCES = ConcurrentHashMap.newKeySet();

    private final ModelRef model;
    private final ProviderRegistry providerRegistry;
    private final CredentialResolver credentialResolver;
    private final String systemPrompt;
    private final List<PromptSection> promptSections;
    private final ToolCatalog tools;
    private final List<AgentMiddleware> middlewares;
    private final List<ToolGuardrail> guardrails;
    private final List<AgentExtension> extensions;
    private final SessionStore sessionStore;
    private final ContextBudget contextBudget;
    private final ContextPolicy contextPolicy;
    private final TokenEstimator tokenEstimator;
    private final Integer maxTokens;
    private final CompactionStrategy compactionStrategy;
    private final ToolExecutionMode toolExecutionMode;
    private final QueueDrainMode steeringMode;
    private final QueueDrainMode followUpMode;
    private final int maxTurns;
    private final ToolOutputProjector toolOutputProjector;
    private final ThinkingLevel thinkingLevel;
    private final JsonSchemaValidator schemaValidator;
    private final ApprovalPolicy approvalPolicy;
    private final Clock clock;
    private final AttachmentLimits attachmentLimits;
    private final Map<String, OutputContract<?>> outputContracts;
    private final SubRunPolicy subRunPolicy;
    private final boolean subtaskToolEnabled;
    private final AttachmentPolicy attachmentPolicy;
    private final ExecutorService executor;
    private final ExecutorService toolExecutor;
    private final Duration shutdownTimeout;
    private final String instanceId;
    private final Duration executingClaimLease;
    private final ConcurrentHashMap<SessionKey, AgentSession> sessions = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AgentLoop loop;
    private final ApprovalCoordinator approvalCoordinator;
    private final SubRunExecutor subRunExecutor;
    private final ApprovalExpiryScheduler expiryScheduler;

    /** Freezes builder state, registers built-ins, and creates shared named-virtual-thread executors. */
    private AgentRuntime(Builder builder) {
        model = builder.model;
        credentialResolver = builder.credentialResolver;
        providerRegistry = builder.providerRegistry == null
                ? ProviderRegistry.createDefault(credentialResolver)
                : builder.providerRegistry;
        systemPrompt = builder.systemPrompt;
        promptSections = sortedPromptSections(builder.promptSections);
        approvalPolicy = builder.approvalPolicy;
        clock = builder.clock;
        attachmentLimits = builder.attachmentLimits;
        outputContracts = Map.copyOf(builder.outputContracts);
        subRunPolicy = builder.subRunPolicy;
        subtaskToolEnabled = builder.enableSubtaskTool;
        attachmentPolicy = new AttachmentPolicy(attachmentLimits);
        tools = buildFrozenTools(builder, this);
        middlewares = sortedMiddlewares(builder.middlewares);
        guardrails = List.copyOf(builder.guardrails);
        extensions = List.copyOf(builder.extensions);
        sessionStore = builder.sessionStore;
        contextBudget = builder.contextBudget;
        contextPolicy = builder.contextPolicy == null
                ? ContextPolicy.fromBudget(builder.contextBudget)
                : builder.contextPolicy;
        tokenEstimator = builder.tokenEstimator;
        maxTokens = builder.maxTokens;
        compactionStrategy = builder.compactionStrategy;
        toolExecutionMode = builder.toolExecutionMode;
        steeringMode = builder.steeringMode;
        followUpMode = builder.followUpMode;
        maxTurns = builder.maxTurns;
        toolOutputProjector = builder.toolOutputProjector;
        thinkingLevel = builder.thinkingLevel;
        schemaValidator = builder.schemaValidator;
        shutdownTimeout = builder.shutdownTimeout;
        instanceId = builder.instanceId != null
                ? builder.instanceId
                : "rt-" + UUID.randomUUID();
        executingClaimLease = builder.executingClaimLease;
        OPEN_INSTANCES.add(instanceId);
        CLOSED_INSTANCES.remove(instanceId);
        executor = new ThreadPoolExecutor(
                0,
                MAX_CONCURRENT_RUNS,
                60L,
                TimeUnit.SECONDS,
                new SynchronousQueue<>(),
                new NamedVirtualThreadFactory("ja-run-"));
        toolExecutor = new ThreadPoolExecutor(
                0,
                MAX_CONCURRENT_RUNS,
                60L,
                TimeUnit.SECONDS,
                new SynchronousQueue<>(),
                new NamedVirtualThreadFactory("ja-tool-invoke-"));
        loop = new AgentLoop(this);
        approvalCoordinator = new ApprovalCoordinator(this);
        subRunExecutor = new DefaultSubRunExecutor(this);
        expiryScheduler = new ApprovalExpiryScheduler(this, APPROVAL_SCAN_INTERVAL);
        expiryScheduler.start();
    }

    /**
     * Copies user-registered tools, appends enabled built-in delegation tools, and freezes the catalog.
     *
     * <p>Copying prevents a rebuilt or reused builder from receiving duplicate built-in registrations
     * while keeping the published catalog immutable for all sessions sharing this runtime.
     */
    private static ToolCatalog buildFrozenTools(Builder builder, AgentRuntime runtime) {
        ToolCatalog catalog = builder.tools.copy();
        if (builder.enableSubtaskTool) {
            catalog.register(new DelegateSubtaskTool(runtime));
            catalog.register(new GetSubtaskResultTool(runtime));
        }
        return catalog.freeze();
    }

    /** Creates a runtime builder with local deterministic infrastructure defaults. */
    public static Builder builder() {
        return new Builder();
    }

    /** Opens a new session in the default tenant and user partitions. */
    public AgentSession openSession() {
        return openSession(SessionKey.of(UUID.randomUUID().toString()));
    }

    /** Opens or creates one session and caches only its facade, while the store remains the state owner. */
    public AgentSession openSession(SessionKey key) {
        ensureOpen();
        Objects.requireNonNull(key, "key");
        return sessions.computeIfAbsent(key, requested -> {
            Optional<SessionSnapshot> existing = sessionStore.findSession(requested);
            if (existing.isEmpty()) {
                sessionStore.createSession(requested, DEFAULT_TITLE, Map.of());
                return new AgentSession(this, requested, this::removeSession);
            }
            if (!existing.get().key().equals(requested)) {
                throw new SessionConflictException(
                        requested.sessionId(), "Session identity is already bound to a different tenant or user");
            }
            return new AgentSession(this, existing.get().key(), this::removeSession);
        });
    }

    /** Returns an existing session facade by full tenant-scoped identity. */
    public AgentSession getSession(SessionKey key) {
        ensureOpen();
        Objects.requireNonNull(key, "key");
        AgentSession cached = sessions.get(key);
        if (cached != null) {
            return cached;
        }
        SessionSnapshot snapshot = sessionStore.findSession(key)
                .orElseThrow(() -> new SessionNotFoundException(key.sessionId()));
        if (!snapshot.key().equals(key)) {
            throw new SessionConflictException(
                    key.sessionId(), "Session identity mismatch for requested tenant or user");
        }
        return sessions.computeIfAbsent(
                key, ignored -> new AgentSession(this, snapshot.key(), this::removeSession));
    }

    /** Returns an existing session facade by default-tenant session id only. */
    public AgentSession getSession(String sessionId) {
        return getSession(SessionKey.of(sessionId));
    }

    /** Returns an existing session facade when present by full tenant-scoped identity. */
    public Optional<AgentSession> findSession(SessionKey key) {
        ensureOpen();
        Objects.requireNonNull(key, "key");
        if (sessions.containsKey(key)) {
            return Optional.of(getSession(key));
        }
        Optional<SessionSnapshot> snapshot = sessionStore.findSession(key);
        if (snapshot.isEmpty()) {
            return Optional.empty();
        }
        if (!snapshot.get().key().equals(key)) {
            throw new SessionConflictException(
                    key.sessionId(), "Session identity mismatch for requested tenant or user");
        }
        return Optional.of(sessions.computeIfAbsent(
                key, ignored -> new AgentSession(this, snapshot.get().key(), this::removeSession)));
    }

    /** Returns an existing session facade by default-tenant session id only. */
    public Optional<AgentSession> findSession(String sessionId) {
        return findSession(SessionKey.of(sessionId));
    }

    /** Lists session headers through the configured store. */
    public List<SessionSnapshot> listSessions(String tenantId, String userId, int limit, int offset) {
        ensureOpen();
        return sessionStore.listSessions(tenantId, userId, limit, offset);
    }

    /** Closes a cached facade and deletes the durable session by full tenant-scoped identity. */
    public void deleteSession(SessionKey key) {
        ensureOpen();
        Objects.requireNonNull(key, "key");
        AgentSession session = sessions.remove(key);
        if (session != null) {
            session.close();
        }
        sessionStore.deleteSession(key);
    }

    /** Closes and deletes only the default-tenant session with this id. */
    public void deleteSession(String sessionId) {
        deleteSession(SessionKey.of(sessionId));
    }

    /** Returns the frozen tool catalog. */
    public ToolCatalog tools() {
        return tools;
    }

    /**
     * Returns the run-scoped effective tool definitions after applying the sub-run allowlist.
     *
     * <p>Child runs ({@code depth > 0}) only see business tools permitted by
     * {@link SubRunPolicy#isToolAllowed(String)}; top-level runs see the full catalog. The synthetic
     * structured-output tool is governed separately by the active output contract and is never
     * filtered here.
     *
     * @param depth sub-run nesting depth of the requesting run
     * @return immutable tool definitions visible to a run at the given depth
     */
    public List<io.github.kongweiguang.ja.ai.domain.model.ToolDefinition> effectiveToolDefinitions(int depth) {
        if (depth <= 0) {
            return tools.definitions();
        }
        SubRunPolicy policy = subRunPolicy;
        return tools.tools().stream()
                .filter(tool -> policy.isToolAllowed(tool.definition().name()))
                .map(AgentTool::definition)
                .toList();
    }

    /**
     * Returns whether a tool name is permitted for a run at the given sub-run depth.
     *
     * <p>Used at preflight and dispatch boundaries to enforce the child tool allowlist even when
     * a provider hallucinates a call for a tool omitted from the request schema.
     */
    public boolean isToolAllowedForDepth(String toolName, int depth) {
        if (depth <= 0) {
            return true;
        }
        return subRunPolicy.isToolAllowed(toolName);
    }

    /** Returns registered extensions in composition order. */
    public List<AgentExtension> extensions() {
        return extensions;
    }

    /** Returns the default model route. */
    public ModelRef model() {
        return model;
    }

    /** Returns the open provider registry. */
    public ProviderRegistry providerRegistry() {
        return providerRegistry;
    }

    /** Returns the credential port used by the default composition. */
    public CredentialResolver credentialResolver() {
        return credentialResolver;
    }

    /** Returns the base system prompt. */
    public String systemPrompt() {
        return systemPrompt;
    }

    /** Returns ordered named prompt sections. */
    public List<PromptSection> promptSections() {
        return promptSections;
    }

    /** Returns the stably sorted middleware chain. */
    public List<AgentMiddleware> middlewares() {
        return middlewares;
    }

    /** Returns guardrails in registration order. */
    public List<ToolGuardrail> guardrails() {
        return guardrails;
    }

    /** Returns the session storage port. */
    public SessionStore sessionStore() {
        return sessionStore;
    }

    /** Returns the context budget. */
    public ContextBudget contextBudget() {
        return contextBudget;
    }

    /** Returns the unified context-management policy derived from or replacing the budget. */
    public ContextPolicy contextPolicy() {
        return contextPolicy;
    }

    /** Returns the configured token estimator used for context budgeting and compaction. */
    public TokenEstimator tokenEstimator() {
        return tokenEstimator;
    }

    /** Returns the optional explicit model output token cap, or null when left to the provider. */
    public Integer maxTokens() {
        return maxTokens;
    }

    /** Returns the compaction strategy. */
    public CompactionStrategy compactionStrategy() {
        return compactionStrategy;
    }

    /** Returns the global tool execution mode. */
    public ToolExecutionMode toolExecutionMode() {
        return toolExecutionMode;
    }

    /** Returns the inner-loop queue drain mode. */
    public QueueDrainMode steeringMode() {
        return steeringMode;
    }

    /** Returns the outer-loop queue drain mode. */
    public QueueDrainMode followUpMode() {
        return followUpMode;
    }

    /** Returns the explicit circuit-breaker turn limit. */
    public int maxTurns() {
        return maxTurns;
    }

    /** Returns the model-output protection strategy. */
    public ToolOutputProjector toolOutputProjector() {
        return toolOutputProjector;
    }

    /** Returns the default reasoning level. */
    public ThinkingLevel thinkingLevel() {
        return thinkingLevel;
    }

    /** Returns the Schema validation port. */
    public JsonSchemaValidator schemaValidator() {
        return schemaValidator;
    }

    /** Returns the frozen approval policy shared by suspension and resume validation. */
    public ApprovalPolicy approvalPolicy() {
        return approvalPolicy;
    }

    /** Returns the server clock used for durable approval and entry timestamps. */
    public Clock clock() {
        return clock;
    }

    /** Returns the configured attachment limits used for request validation. */
    public AttachmentLimits attachmentLimits() {
        return attachmentLimits;
    }

    /** Returns the immutable registered structured-output contracts keyed by contract identity. */
    public Map<String, OutputContract<?>> outputContracts() {
        return outputContracts;
    }

    /** Returns the frozen sub-run policy controlling depth, concurrency, and tool inheritance. */
    public SubRunPolicy subRunPolicy() {
        return subRunPolicy;
    }

    /** Returns whether the built-in delegation tools are exposed in the frozen tool catalog. */
    public boolean subtaskToolEnabled() {
        return subtaskToolEnabled;
    }

    /** Resolves one registered structured-output contract by its stable identity. */
    public Optional<OutputContract<?>> findOutputContract(String contractId) {
        if (contractId == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(outputContracts.get(contractId));
    }

    /** Returns the runtime-scoped approval coordinator. */
    public ApprovalCoordinator approvalCoordinator() {
        return approvalCoordinator;
    }

    /** Returns the runtime-scoped sub-run executor. */
    public SubRunExecutor subRunExecutor() {
        return subRunExecutor;
    }

    /** Returns the attachment validation policy configured for this runtime. */
    public AttachmentPolicy attachmentPolicy() {
        return attachmentPolicy;
    }

    /** Returns the shared expiry scheduler scanning open sessions. */
    public ApprovalExpiryScheduler expiryScheduler() {
        return expiryScheduler;
    }

    /** Returns a snapshot of currently cached open session facades for expiry scanning. */
    public List<AgentSession> cachedSessions() {
        return List.copyOf(sessions.values());
    }

    /** Returns the finite shutdown deadline applied by runtime and session closure. */
    public Duration shutdownTimeout() {
        return shutdownTimeout;
    }

    /** Returns the immutable identity uniquely distinguishing this runtime instance across a store. */
    public String instanceId() {
        return instanceId;
    }

    /** Returns the lease duration after which a remote owner's executing claim is considered orphaned. */
    public Duration executingClaimLease() {
        return executingClaimLease;
    }

    /**
     * Returns whether another runtime instance with this identity is currently open in this JVM.
     *
     * <p>Used by approval recovery to avoid marking a live peer runtime's executing batch as
     * orphaned when both runtimes share one store inside the same process.
     */
    public static boolean isInstanceOpen(String ownerId) {
        return ownerId != null && OPEN_INSTANCES.contains(ownerId);
    }

    /**
     * Returns whether a runtime instance with this identity was explicitly closed in this JVM.
     *
     * <p>A closed owner is confirmed lost, so its executing claims may be transitioned to
     * {@code OUTCOME_UNKNOWN} without waiting for the remote lease to elapse.
     */
    public static boolean isInstanceClosed(String ownerId) {
        return ownerId != null && CLOSED_INSTANCES.contains(ownerId);
    }

    /**
     * Aborts every session, waits only up to {@link #shutdownTimeout()}, then releases shared executors.
     *
     * <p>A worker which ignores cancellation cannot make runtime closure hang forever: the bounded wait
     * logs a structured warning and forcibly shuts down the virtual-thread executors before returning.
     */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        try {
            expiryScheduler.close();
            List<AgentSession> openSessions = List.copyOf(sessions.values());
            long startNanos = System.nanoTime();
            long budgetNanos = nanosSaturated(shutdownTimeout);
            for (AgentSession session : openSessions) {
                long elapsed = Math.max(0L, System.nanoTime() - startNanos);
                long remaining = Math.max(0L, budgetNanos - elapsed);
                session.closeForShutdown(Duration.ofNanos(remaining), "Runtime shutting down");
            }
            sessions.clear();
            executor.shutdownNow();
            toolExecutor.shutdownNow();
            awaitExecutorTermination("ja-run", executor, startNanos, budgetNanos);
            awaitExecutorTermination("ja-tool-invoke", toolExecutor, startNanos, budgetNanos);
        } finally {
            // P1-01/P1-02: Only after every active session has finished shutting down do we
            // publish owner loss so peers cannot orphan or steal still-closing execution work.
            OPEN_INSTANCES.remove(instanceId);
            CLOSED_INSTANCES.add(instanceId);
            trimClosedInstances();
        }
    }

    /**
     * Waits briefly within the remaining shutdown budget for one executor to terminate and logs a
     * structured warning when worker threads still have not exited, keeping closure observable.
     */
    private static void awaitExecutorTermination(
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

    /** Reports currently active worker threads when the executor exposes a thread pool. */
    private static int activeExecutorThreads(ExecutorService service) {
        return service instanceof ThreadPoolExecutor pool ? pool.getActiveCount() : -1;
    }

    /** Returns the internal loop factory used by session facades. */
    AgentLoop loop() {
        return loop;
    }

    /** Returns the shared run executor. */
    ExecutorService executor() {
        return executor;
    }

    /** Returns the separate invocation executor so synchronous tools cannot block cancellation waiters. */
    ExecutorService toolExecutor() {
        return toolExecutor;
    }

    /** Removes a closed facade without affecting the durable store. */
    private void removeSession(AgentSession session) {
        sessions.remove(session.key(), session);
    }

    /** Converts a timeout to nanos with saturation for very large caller-configured durations. */
    private static long nanosSaturated(Duration timeout) {
        try {
            return timeout.toNanos();
        } catch (ArithmeticException error) {
            return Long.MAX_VALUE;
        }
    }

    /**
     * Bounds the closed-instance registry so long-running processes do not accumulate unbounded
     * identity strings; the oldest entries are dropped once the cap is exceeded.
     */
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

    /** Rejects new work after runtime closure. */
    private void ensureOpen() {
        if (closed.get()) {
            throw JaException.invalidArgument("Agent runtime is closed");
        }
    }

    /** Validates unique section names and stably sorts by ascending order. */
    private static List<PromptSection> sortedPromptSections(List<PromptSection> sections) {
        List<PromptSection> sorted = new ArrayList<>(sections);
        sorted.sort(Comparator.comparingInt(PromptSection::order));
        Set<String> names = new HashSet<>();
        for (PromptSection section : sorted) {
            if (!names.add(section.name())) {
                throw JaException.invalidArgument("Duplicate prompt section: " + section.name());
            }
        }
        return List.copyOf(sorted);
    }

    /** Uses Java's stable list sort to preserve registration order for equal middleware orders. */
    private static List<AgentMiddleware> sortedMiddlewares(List<AgentMiddleware> middlewares) {
        List<AgentMiddleware> sorted = new ArrayList<>(middlewares);
        sorted.sort(Comparator.comparingInt(AgentMiddleware::order));
        return List.copyOf(sorted);
    }

    /**
     * Mutable composition builder which becomes immutable after {@link #build()}.
     *
     * @author kongweiguang
     */
    public static final class Builder {
        private ModelRef model;
        private ProviderRegistry providerRegistry;
        private CredentialResolver credentialResolver = Credentials.fromEnvironment();
        private String systemPrompt = "";
        private final List<PromptSection> promptSections = new ArrayList<>();
        private final ToolCatalog tools = new ToolCatalog();
        private final List<AgentMiddleware> middlewares = new ArrayList<>();
        private final List<ToolGuardrail> guardrails = new ArrayList<>();
        private final List<AgentExtension> extensions = new ArrayList<>();
        private final Set<String> extensionIds = new HashSet<>();
        private SessionStore sessionStore = new InMemorySessionStore();
        private ContextBudget contextBudget = ContextBudget.defaults();
        private ContextPolicy contextPolicy;
        private TokenEstimator tokenEstimator = new DefaultTokenEstimator();
        private Integer maxTokens;
        private CompactionStrategy compactionStrategy = new DefaultCompactionStrategy();
        private ToolExecutionMode toolExecutionMode = ToolExecutionMode.PARALLEL;
        private QueueDrainMode steeringMode = QueueDrainMode.ONE_AT_A_TIME;
        private QueueDrainMode followUpMode = QueueDrainMode.ONE_AT_A_TIME;
        private int maxTurns = Integer.MAX_VALUE;
        private ToolOutputProjector toolOutputProjector = new DefaultToolOutputProjector();
        private ThinkingLevel thinkingLevel = ThinkingLevel.OFF;
        private JsonSchemaValidator schemaValidator = new NetworkntJsonSchemaValidator();
        private Duration shutdownTimeout = Duration.ofSeconds(5);
        private ApprovalPolicy approvalPolicy = ApprovalPolicy.defaults();
        private Clock clock = Clock.systemUTC();
        private AttachmentLimits attachmentLimits = AttachmentLimits.defaults();
        private final Map<String, OutputContract<?>> outputContracts = new LinkedHashMap<>();
        private SubRunPolicy subRunPolicy = SubRunPolicy.defaults();
        private boolean enableSubtaskTool;
        private String instanceId;
        private Duration executingClaimLease = Duration.ofMinutes(5);

        /** Creates an empty builder. */
        private Builder() {
        }

        /** Sets the default model route. */
        public Builder model(ModelRef value) {
            model = Objects.requireNonNull(value, "model");
            return this;
        }

        /** Sets an explicit provider registry, bypassing default provider construction. */
        public Builder providerRegistry(ProviderRegistry value) {
            providerRegistry = Objects.requireNonNull(value, "providerRegistry");
            return this;
        }

        /** Sets the credential resolution port used by default providers. */
        public Builder credentialResolver(CredentialResolver value) {
            credentialResolver = Objects.requireNonNull(value, "credentialResolver");
            return this;
        }

        /** Sets the base system prompt without replacing extension sections. */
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

        /** Scans and registers all annotated methods on an object. */
        public Builder toolsFromObject(Object bean) {
            tools.registerObject(bean);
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

        /** Adds an extension and all of its contributed capabilities exactly once. */
        public Builder extension(AgentExtension value) {
            Objects.requireNonNull(value, "extension");
            if (value.id() == null || value.id().isBlank() || !extensionIds.add(value.id())) {
                throw JaException.invalidArgument("Duplicate or blank extension id: " + value.id());
            }
            extensions.add(value);
            tools.registerAll(Objects.requireNonNull(value.tools(), "extension tools"));
            middlewares.addAll(Objects.requireNonNull(value.middlewares(), "extension middlewares"));
            guardrails.addAll(Objects.requireNonNull(value.guardrails(), "extension guardrails"));
            promptSections.addAll(Objects.requireNonNull(value.promptSections(), "extension prompt sections"));
            return this;
        }

        /** Sets the versioned session storage port. */
        public Builder sessionStore(SessionStore value) {
            sessionStore = Objects.requireNonNull(value, "sessionStore");
            return this;
        }

        /** Sets the complete compaction policy derived from the supplied budget. */
        public Builder compaction(ContextBudget budget, CompactionStrategy strategy) {
            contextBudget = Objects.requireNonNull(budget, "contextBudget");
            contextPolicy = ContextPolicy.fromBudget(contextBudget);
            compactionStrategy = Objects.requireNonNull(strategy, "compactionStrategy");
            return this;
        }

        /** Sets an explicit context policy and compaction strategy. */
        public Builder compaction(ContextPolicy policy, CompactionStrategy strategy) {
            contextPolicy = Objects.requireNonNull(policy, "contextPolicy");
            contextBudget = policy.budget();
            compactionStrategy = Objects.requireNonNull(strategy, "compactionStrategy");
            return this;
        }

        /** Sets the token estimator used for request budgeting and compaction decisions. */
        public Builder tokenEstimator(TokenEstimator value) {
            tokenEstimator = Objects.requireNonNull(value, "tokenEstimator");
            return this;
        }

        /**
         * Sets an explicit model output token cap forwarded to providers; distinct from
         * {@link ContextBudget#outputReserveTokens()}, which only reserves context budget.
         */
        public Builder maxTokens(Integer value) {
            if (value != null && value <= 0) {
                throw JaException.invalidArgument("maxTokens must be positive");
            }
            maxTokens = value;
            return this;
        }

        /** Sets the global parallel/sequential tool policy. */
        public Builder toolExecutionMode(ToolExecutionMode value) {
            toolExecutionMode = Objects.requireNonNull(value, "toolExecutionMode");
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

        /** Sets an explicit fail-fast circuit breaker; the default does not impose a practical turn cap. */
        public Builder maxTurns(int value) {
            if (value <= 0) {
                throw JaException.invalidArgument("maxTurns must be positive");
            }
            maxTurns = value;
            return this;
        }

        /** Sets the tool output projection strategy. */
        public Builder toolOutputProjector(ToolOutputProjector value) {
            toolOutputProjector = Objects.requireNonNull(value, "toolOutputProjector");
            return this;
        }

        /** Sets the default reasoning level. */
        public Builder thinkingLevel(ThinkingLevel value) {
            thinkingLevel = Objects.requireNonNull(value, "thinkingLevel");
            return this;
        }

        /** Sets the replaceable JSON Schema validator port. */
        public Builder schemaValidator(JsonSchemaValidator value) {
            schemaValidator = Objects.requireNonNull(value, "schemaValidator");
            return this;
        }

        /** Sets the finite shutdown deadline applied by session and runtime closure. */
        public Builder shutdownTimeout(Duration value) {
            Objects.requireNonNull(value, "shutdownTimeout");
            if (value.isNegative()) {
                throw JaException.invalidArgument("shutdownTimeout cannot be negative");
            }
            shutdownTimeout = value;
            return this;
        }

        /** Sets the approval lifetime, argument projection, and policy revision. */
        public Builder approvalPolicy(ApprovalPolicy policy) {
            approvalPolicy = Objects.requireNonNull(policy, "approvalPolicy");
            return this;
        }

        /** Sets the server clock used for durable entry and approval timestamps. */
        public Builder clock(Clock value) {
            clock = Objects.requireNonNull(value, "clock");
            return this;
        }

        /** Sets the attachment byte and count budget enforced before model requests. */
        public Builder attachmentLimits(AttachmentLimits limits) {
            attachmentLimits = Objects.requireNonNull(limits, "attachmentLimits");
            return this;
        }

        /**
         * Registers one structured-output contract by its stable identity.
         *
         * <p>Re-registering the same shape fingerprint is an idempotent no-op; reusing an identity with
         * a different result type or schema is rejected so persisted runs cannot bind the wrong type.
         */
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

        /** Sets the child-run depth, concurrency, inheritance, and tool allow-list policy. */
        public Builder subRunPolicy(SubRunPolicy policy) {
            subRunPolicy = Objects.requireNonNull(policy, "subRunPolicy");
            return this;
        }

        /** Enables the built-in delegate_subtask and get_subtask_result tools when true. */
        public Builder enableSubtaskTool(boolean enabled) {
            enableSubtaskTool = enabled;
            return this;
        }

        /**
         * Sets an explicit stable identity for this runtime instance used in durable claim ownership.
         *
         * <p>When unset, a random {@code rt-<uuid>} identity is generated at build time. Supplying a
         * stable identity allows operators to correlate claims across restarts in logs and stores.
         */
        public Builder instanceId(String value) {
            if (value != null && value.isBlank()) {
                throw JaException.invalidArgument("instanceId cannot be blank");
            }
            instanceId = value;
            return this;
        }

        /**
         * Sets the lease after which an executing claim owned by an unknown remote runtime is
         * considered orphaned and may be transitioned to {@code OUTCOME_UNKNOWN}.
         */
        public Builder executingClaimLease(Duration value) {
            Objects.requireNonNull(value, "executingClaimLease");
            if (value.isNegative() || value.isZero()) {
                throw JaException.invalidArgument("executingClaimLease must be positive");
            }
            executingClaimLease = value;
            return this;
        }

        /** Validates required state, rejects reserved tool names, and builds an immutable runtime. */
        public AgentRuntime build() {
            if (model == null) {
                throw JaException.invalidArgument("model is required");
            }
            for (AgentTool tool : tools.tools()) {
                rejectReservedToolName(tool.definition().name());
            }
            return new AgentRuntime(this);
        }

        /** Rejects user tools which collide with the synthetic structured-output protocol tool. */
        private static void rejectReservedToolName(String name) {
            if (ToolFallbackStrategy.isSyntheticTool(name)) {
                throw JaException.invalidArgument(
                        "Tool name '" + name + "' is reserved for structured-output submission");
            }
        }
    }
}
