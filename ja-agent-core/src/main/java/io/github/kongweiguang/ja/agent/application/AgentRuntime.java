/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.domain.spi.CredentialResolver;
import io.github.kongweiguang.ja.ai.domain.spi.Credentials;
import io.github.kongweiguang.ja.ai.domain.spi.ProviderRegistry;
import io.github.kongweiguang.ja.agent.domain.context.CompactionStrategy;
import io.github.kongweiguang.ja.agent.domain.context.ContextBudget;
import io.github.kongweiguang.ja.agent.domain.context.DefaultCompactionStrategy;
import io.github.kongweiguang.ja.agent.domain.context.PromptSection;
import io.github.kongweiguang.ja.agent.domain.extension.AgentExtension;
import io.github.kongweiguang.ja.agent.domain.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.domain.middleware.ToolGuardrail;
import io.github.kongweiguang.ja.agent.domain.session.QueueDrainMode;
import io.github.kongweiguang.ja.agent.domain.session.SessionConflictException;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionNotFoundException;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.domain.session.SessionStore;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.DefaultToolOutputProjector;
import io.github.kongweiguang.ja.agent.domain.tool.JsonSchemaValidator;
import io.github.kongweiguang.ja.agent.domain.tool.ToolCatalog;
import io.github.kongweiguang.ja.agent.domain.tool.ToolExecutionMode;
import io.github.kongweiguang.ja.agent.domain.tool.ToolOutputProjector;
import io.github.kongweiguang.ja.agent.infrastructure.schema.NetworkntJsonSchemaValidator;
import io.github.kongweiguang.ja.agent.infrastructure.store.InMemorySessionStore;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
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

/**
 * Immutable shared runtime configuration and composition root for concurrent isolated sessions.
 *
 * @author kongweiguang
 */
public final class AgentRuntime implements AutoCloseable {
    private static final int MAX_CONCURRENT_RUNS = 10_000;
    private static final String DEFAULT_TITLE = "New session";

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
    private final CompactionStrategy compactionStrategy;
    private final ToolExecutionMode toolExecutionMode;
    private final QueueDrainMode steeringMode;
    private final QueueDrainMode followUpMode;
    private final int maxTurns;
    private final ToolOutputProjector toolOutputProjector;
    private final ThinkingLevel thinkingLevel;
    private final JsonSchemaValidator schemaValidator;
    private final ExecutorService executor;
    private final ExecutorService toolExecutor;
    private final ConcurrentHashMap<String, AgentSession> sessions = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AgentLoop loop;

    /** Freezes builder state and creates the shared named-virtual-thread run executor. */
    private AgentRuntime(Builder builder) {
        model = builder.model;
        credentialResolver = builder.credentialResolver;
        providerRegistry = builder.providerRegistry == null
                ? ProviderRegistry.createDefault(credentialResolver)
                : builder.providerRegistry;
        systemPrompt = builder.systemPrompt;
        promptSections = sortedPromptSections(builder.promptSections);
        tools = builder.tools.freeze();
        middlewares = sortedMiddlewares(builder.middlewares);
        guardrails = List.copyOf(builder.guardrails);
        extensions = List.copyOf(builder.extensions);
        sessionStore = builder.sessionStore;
        contextBudget = builder.contextBudget;
        compactionStrategy = builder.compactionStrategy;
        toolExecutionMode = builder.toolExecutionMode;
        steeringMode = builder.steeringMode;
        followUpMode = builder.followUpMode;
        maxTurns = builder.maxTurns;
        toolOutputProjector = builder.toolOutputProjector;
        thinkingLevel = builder.thinkingLevel;
        schemaValidator = builder.schemaValidator;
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
        return sessions.computeIfAbsent(key.sessionId(), sessionId -> {
            Optional<SessionSnapshot> existing = sessionStore.findSession(sessionId);
            if (existing.isEmpty()) {
                sessionStore.createSession(key, DEFAULT_TITLE, Map.of());
                return new AgentSession(this, key, this::removeSession);
            }
            if (!existing.get().key().equals(key)) {
                throw new SessionConflictException(
                        sessionId, "Session identity is already bound to a different tenant or user");
            }
            return new AgentSession(this, existing.get().key(), this::removeSession);
        });
    }

    /** Returns an existing session facade or throws the domain missing-session exception. */
    public AgentSession getSession(String sessionId) {
        ensureOpen();
        AgentSession cached = sessions.get(sessionId);
        if (cached != null) {
            return cached;
        }
        SessionSnapshot snapshot = sessionStore.findSession(sessionId)
                .orElseThrow(() -> new SessionNotFoundException(sessionId));
        return sessions.computeIfAbsent(
                sessionId, ignored -> new AgentSession(this, snapshot.key(), this::removeSession));
    }

    /** Returns an existing session facade when present. */
    public Optional<AgentSession> findSession(String sessionId) {
        ensureOpen();
        if (sessions.containsKey(sessionId) || sessionStore.findSession(sessionId).isPresent()) {
            return Optional.of(getSession(sessionId));
        }
        return Optional.empty();
    }

    /** Lists session headers through the configured store. */
    public List<SessionSnapshot> listSessions(String tenantId, String userId, int limit, int offset) {
        ensureOpen();
        return sessionStore.listSessions(tenantId, userId, limit, offset);
    }

    /** Closes a cached facade and deletes the durable session. */
    public void deleteSession(String sessionId) {
        ensureOpen();
        AgentSession session = sessions.remove(sessionId);
        if (session != null) {
            session.close();
        }
        sessionStore.deleteSession(sessionId);
    }

    /** Returns the frozen tool catalog. */
    public ToolCatalog tools() {
        return tools;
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

    /** Closes every session and then releases the shared run executor. */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        List<AgentSession> openSessions = List.copyOf(sessions.values());
        openSessions.forEach(AgentSession::close);
        sessions.clear();
        executor.shutdownNow();
        toolExecutor.shutdownNow();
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
        sessions.remove(session.sessionId(), session);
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
        private CompactionStrategy compactionStrategy = new DefaultCompactionStrategy();
        private ToolExecutionMode toolExecutionMode = ToolExecutionMode.PARALLEL;
        private QueueDrainMode steeringMode = QueueDrainMode.ONE_AT_A_TIME;
        private QueueDrainMode followUpMode = QueueDrainMode.ONE_AT_A_TIME;
        private int maxTurns = Integer.MAX_VALUE;
        private ToolOutputProjector toolOutputProjector = new DefaultToolOutputProjector();
        private ThinkingLevel thinkingLevel = ThinkingLevel.OFF;
        private JsonSchemaValidator schemaValidator = new NetworkntJsonSchemaValidator();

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

        /** Registers one tool strategy. */
        public Builder tool(AgentTool value) {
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

        /** Sets the complete compaction policy. */
        public Builder compaction(ContextBudget budget, CompactionStrategy strategy) {
            contextBudget = Objects.requireNonNull(budget, "contextBudget");
            compactionStrategy = Objects.requireNonNull(strategy, "compactionStrategy");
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

        /** Validates required state and builds an immutable shared runtime. */
        public AgentRuntime build() {
            if (model == null) {
                throw JaException.invalidArgument("model is required");
            }
            return new AgentRuntime(this);
        }
    }
}
