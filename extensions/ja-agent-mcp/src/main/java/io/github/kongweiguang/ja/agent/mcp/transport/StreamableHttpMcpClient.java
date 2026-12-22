/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.mcp.transport;

import io.github.kongweiguang.ja.agent.trace.ExecutionTraceBridge;
import io.github.kongweiguang.ja.agent.trace.TraceContext;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.error.SensitiveDataSanitizer;
import io.github.kongweiguang.ja.ai.json.JsonArray;
import io.github.kongweiguang.ja.ai.json.JsonCodec;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.json.JsonValue;
import io.github.kongweiguang.ja.ai.spi.HttpRequestSpec;
import io.github.kongweiguang.ja.ai.spi.HttpResponseSpec;
import io.github.kongweiguang.ja.ai.spi.HttpTransport;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.stream.CancellationTokenSource;
import io.github.kongweiguang.ja.ai.json.JacksonJsonCodec;
import io.github.kongweiguang.ja.agent.mcp.McpCallResult;
import io.github.kongweiguang.ja.agent.mcp.McpClient;
import io.github.kongweiguang.ja.agent.mcp.McpCredentialResolver;
import io.github.kongweiguang.ja.agent.mcp.McpPromptClient;
import io.github.kongweiguang.ja.agent.mcp.McpPromptDescriptor;
import io.github.kongweiguang.ja.agent.mcp.McpPromptResult;
import io.github.kongweiguang.ja.agent.mcp.McpRequestContext;
import io.github.kongweiguang.ja.agent.mcp.McpResourceClient;
import io.github.kongweiguang.ja.agent.mcp.McpResourceContent;
import io.github.kongweiguang.ja.agent.mcp.McpResourceDescriptor;
import io.github.kongweiguang.ja.agent.mcp.McpServerConfig;
import io.github.kongweiguang.ja.agent.mcp.McpServerStatus;
import io.github.kongweiguang.ja.agent.mcp.McpToolDescriptor;
import io.github.kongweiguang.ja.agent.mcp.McpTransport;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * MCP 2025-03-26 Streamable HTTP client built on the shared HTTP, JSON, credential, and trace ports.
 *
 * <p>Remote {@code Mcp-Session-Id} state is isolated per {@code (serverId, tenantId, [userId],
 * credentialScopeHash)} so distinct tenants, optional users, or rotated credentials never share a
 * remote MCP session. Dynamic auth headers and W3C trace headers are resolved per outbound request.
 * Optional {@code resources/*} and {@code prompts/*} capabilities share the same session isolation
 * and cancellation semantics.
 *
 * @author kongweiguang
 */
public final class StreamableHttpMcpClient
        implements McpClient, McpResourceClient, McpPromptClient {
    /** Protocol revision implemented by this client. */
    public static final String PROTOCOL_VERSION = "2025-03-26";
    /** Default upper bound on cached remote MCP sessions before idle LRU eviction triggers. */
    public static final int DEFAULT_MAX_SESSIONS = 512;
    /** Default idle lifetime for cached remote MCP sessions. */
    public static final Duration DEFAULT_SESSION_TTL = Duration.ofMinutes(30L);

    private static final Logger LOGGER = LoggerFactory.getLogger(StreamableHttpMcpClient.class);
    private static final String JSON_MEDIA_TYPE = "application/json";
    private static final String SSE_MEDIA_TYPE = "text/event-stream";
    private static final String SESSION_HEADER = "Mcp-Session-Id";
    private static final String PROTOCOL_HEADER = "MCP-Protocol-Version";
    private static final String TRACEPARENT_HEADER = "traceparent";
    private static final String TRACESTATE_HEADER = "tracestate";
    private static final String SYSTEM_SCOPE = "";
    private static final int MAX_ERROR_BODY_CHARS = 256;
    private static final int MAX_LIST_PAGES = 1_000;
    private static final Set<String> NON_CREDENTIAL_HEADERS = Set.of(
            "accept",
            "content-type",
            "mcp-session-id",
            "mcp-protocol-version",
            "traceparent",
            "tracestate",
            "baggage");

    private final McpServerConfig config;
    private final HttpTransport transport;
    private final JsonCodec codec;
    private final McpResponseDecoder decoder;
    private final McpCredentialResolver credentialResolver;
    private final ExecutionTraceBridge traceBridge;
    private final McpEndpointPolicy endpointPolicy;
    private final int maxSessions;
    private final Duration sessionTtl;
    private final Clock clock;
    private final ExecutorService executor;
    private final boolean ownsTransport;
    private final boolean streamingTransportNotifies;
    private final AtomicLong requestIds = new AtomicLong(1L);
    private final AtomicLong sessionGenerations = new AtomicLong(0L);
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Object activeLock = new Object();
    private final Object sessionsLock = new Object();
    private final Map<CancellationTokenSource, CompletableFuture<HttpResponseSpec>> activeRequests =
            new ConcurrentHashMap<>();
    private final LinkedHashMap<SessionScopeKey, ScopeSession> sessions =
            new LinkedHashMap<>(16, 0.75f, true);
    private final List<Runnable> listChangedListeners = new CopyOnWriteArrayList<>();
    private final AutoCloseable transportListChangedRegistration;

    private volatile SessionScopeKey defaultScopeKey;

    /** Creates a client with an owned OkHttp transport and the default Jackson codec. */
    public StreamableHttpMcpClient(McpServerConfig config) {
        this(config, new JacksonJsonCodec());
    }

    /** Creates a client with an owned OkHttp transport and a caller-supplied codec. */
    public StreamableHttpMcpClient(McpServerConfig config, JsonCodec codec) {
        this(
                config,
                defaultTransport(config, codec, McpEndpointPolicy.allowAbsoluteHttp()),
                codec,
                true,
                McpCredentialResolver.empty(),
                ExecutionTraceBridge.noop());
    }

    /**
     * Creates a client with an owned OkHttp transport, dynamic credential resolution, and trace
     * propagation bridge.
     *
     * @param config server connection and session-isolation policy
     * @param credentialResolver dynamic per-request header resolver
     * @param traceBridge framework-neutral W3C trace propagation bridge
     */
    public StreamableHttpMcpClient(
            McpServerConfig config,
            McpCredentialResolver credentialResolver,
            ExecutionTraceBridge traceBridge) {
        this(config, new JacksonJsonCodec(), credentialResolver, traceBridge);
    }

    /** Creates a client with an owned transport, explicit codec, credential resolver, and trace bridge. */
    public StreamableHttpMcpClient(
            McpServerConfig config,
            JsonCodec codec,
            McpCredentialResolver credentialResolver,
            ExecutionTraceBridge traceBridge) {
        this(
                config,
                defaultTransport(config, codec, McpEndpointPolicy.allowAbsoluteHttp()),
                codec,
                true,
                credentialResolver,
                traceBridge);
    }

    /** Creates a client with an injected transport and the default Jackson codec. */
    public StreamableHttpMcpClient(McpServerConfig config, HttpTransport transport) {
        this(config, transport, new JacksonJsonCodec(), false, McpCredentialResolver.empty(),
                ExecutionTraceBridge.noop());
    }

    /**
     * Creates a client with explicit ports; injected transport lifecycle remains with its caller.
     *
     * @param config server connection and timeout policy
     * @param transport shared HTTP transport port
     * @param codec shared JSON codec port
     */
    public StreamableHttpMcpClient(McpServerConfig config, HttpTransport transport, JsonCodec codec) {
        this(
                config,
                transport,
                codec,
                false,
                McpCredentialResolver.empty(),
                ExecutionTraceBridge.noop());
    }

    /**
     * Creates a client with explicit transport, codec, credential resolver, and trace bridge.
     *
     * @param config server connection and session-isolation policy
     * @param transport shared HTTP transport port
     * @param codec shared JSON codec port
     * @param credentialResolver dynamic per-request header resolver
     * @param traceBridge framework-neutral W3C trace propagation bridge
     */
    public StreamableHttpMcpClient(
            McpServerConfig config,
            HttpTransport transport,
            JsonCodec codec,
            McpCredentialResolver credentialResolver,
            ExecutionTraceBridge traceBridge) {
        this(
                config,
                transport,
                codec,
                false,
                credentialResolver,
                traceBridge,
                McpEndpointPolicy.allowAbsoluteHttp(),
                DEFAULT_MAX_SESSIONS,
                DEFAULT_SESSION_TTL,
                Clock.systemUTC());
    }

    /**
     * Creates a client with explicit session cache bounds and TTL policy.
     *
     * @param config server connection and session-isolation policy
     * @param transport shared HTTP transport port
     * @param codec shared JSON codec port
     * @param credentialResolver dynamic per-request header resolver
     * @param traceBridge framework-neutral W3C trace propagation bridge
     * @param maxSessions maximum idle-eligible cached sessions (must be positive)
     * @param sessionTtl idle TTL before cached sessions are evicted (must be positive)
     */
    public StreamableHttpMcpClient(
            McpServerConfig config,
            HttpTransport transport,
            JsonCodec codec,
            McpCredentialResolver credentialResolver,
            ExecutionTraceBridge traceBridge,
            int maxSessions,
            Duration sessionTtl) {
        this(
                config,
                transport,
                codec,
                false,
                credentialResolver,
                traceBridge,
                McpEndpointPolicy.allowAbsoluteHttp(),
                maxSessions,
                sessionTtl,
                Clock.systemUTC());
    }

    /**
     * Creates a client with an owned OkHttp transport enforcing the supplied endpoint policy and
     * session cache bounds.
     *
     * @param config server connection and session-isolation policy
     * @param credentialResolver dynamic per-request header resolver
     * @param traceBridge framework-neutral W3C trace propagation bridge
     * @param endpointPolicy outbound endpoint SSRF validation policy
     * @param maxSessions maximum idle-eligible cached sessions (must be positive)
     * @param sessionTtl idle TTL before cached sessions are evicted (must be positive)
     */
    public StreamableHttpMcpClient(
            McpServerConfig config,
            McpCredentialResolver credentialResolver,
            ExecutionTraceBridge traceBridge,
            McpEndpointPolicy endpointPolicy,
            int maxSessions,
            Duration sessionTtl) {
        this(
                config,
                defaultTransport(config, new JacksonJsonCodec(), endpointPolicy),
                new JacksonJsonCodec(),
                true,
                credentialResolver,
                traceBridge,
                endpointPolicy,
                maxSessions,
                sessionTtl,
                Clock.systemUTC());
    }

    /** Creates a client with explicit ports and defaults; injected transport stays caller-owned. */
    private StreamableHttpMcpClient(
            McpServerConfig config,
            HttpTransport transport,
            JsonCodec codec,
            boolean ownsTransport,
            McpCredentialResolver credentialResolver,
            ExecutionTraceBridge traceBridge) {
        this(
                config,
                transport,
                codec,
                ownsTransport,
                credentialResolver,
                traceBridge,
                McpEndpointPolicy.allowAbsoluteHttp(),
                DEFAULT_MAX_SESSIONS,
                DEFAULT_SESSION_TTL,
                Clock.systemUTC());
    }

    /** Full constructor permitting deterministic clock injection for TTL and LRU testing. */
    StreamableHttpMcpClient(
            McpServerConfig config,
            HttpTransport transport,
            JsonCodec codec,
            boolean ownsTransport,
            McpCredentialResolver credentialResolver,
            ExecutionTraceBridge traceBridge,
            McpEndpointPolicy endpointPolicy,
            int maxSessions,
            Duration sessionTtl,
            Clock clock) {
        this.config = Objects.requireNonNull(config, "config");
        this.transport = Objects.requireNonNull(transport, "transport");
        this.codec = Objects.requireNonNull(codec, "codec");
        this.decoder = new McpResponseDecoder(codec);
        this.ownsTransport = ownsTransport;
        this.credentialResolver = credentialResolver == null
                ? McpCredentialResolver.empty()
                : credentialResolver;
        this.traceBridge = traceBridge == null ? ExecutionTraceBridge.noop() : traceBridge;
        this.endpointPolicy = endpointPolicy == null
                ? McpEndpointPolicy.allowAbsoluteHttp()
                : endpointPolicy;
        if (maxSessions <= 0) {
            throw JaException.invalidArgument("MCP maxSessions must be positive");
        }
        Objects.requireNonNull(sessionTtl, "sessionTtl");
        if (sessionTtl.isNegative() || sessionTtl.isZero()) {
            throw JaException.invalidArgument("MCP sessionTtl must be positive");
        }
        this.maxSessions = maxSessions;
        this.sessionTtl = sessionTtl;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.endpointPolicy.validate(config.endpoint());
        this.executor = Executors.newVirtualThreadPerTaskExecutor();
        this.streamingTransportNotifies = transport instanceof OkHttpStreamableTransport;
        if (transport instanceof McpTransport mcpTransport) {
            this.transportListChangedRegistration =
                    mcpTransport.onToolsListChanged(this::notifyToolsListChanged);
        } else {
            this.transportListChangedRegistration = null;
        }
    }

    /** Returns the immutable configuration associated with this client. */
    public McpServerConfig config() {
        return config;
    }

    /** Returns the session identifier for the last default-scope interaction, or {@code null}. */
    public String sessionId() {
        SessionScopeKey key = defaultScopeKey;
        if (key == null) {
            return null;
        }
        ScopeSession session = peekActiveSession(key);
        return session == null ? null : session.sessionId;
    }

    /** Returns the isolated remote session identifier associated with {@code context}, if any. */
    public String sessionId(McpRequestContext context) {
        ScopeSession session = peekSession(context);
        return session == null ? null : session.sessionId;
    }

    /** Returns whether the default-scope initialize handshake has completed. */
    public boolean isInitialized() {
        SessionScopeKey key = defaultScopeKey;
        if (key == null) {
            return false;
        }
        ScopeSession session = peekActiveSession(key);
        return session != null && session.initialized;
    }

    /** Returns whether the isolated session associated with {@code context} is initialized. */
    public boolean isInitialized(McpRequestContext context) {
        ScopeSession session = peekSession(context);
        return session != null && session.initialized;
    }

    /** Performs an idempotent initialize handshake under the default scope. */
    @Override
    public void initialize(CancellationToken cancellation) {
        initialize(McpRequestContext.of(config.id()), cancellation);
    }

    /** Performs an idempotent initialize handshake isolated to {@code context}'s session scope. */
    public void initialize(McpRequestContext context, CancellationToken cancellation) {
        Objects.requireNonNull(cancellation, "cancellation");
        ensureOpen();
        cancellation.throwIfCancelled();
        ResolvedScope scope = acquireScope(context);
        try {
            initializeScope(scope, cancellation);
        } finally {
            releaseSession(scope.session());
        }
    }

    /** Discovers tools under the default scope, following {@code nextCursor} pagination safely. */
    @Override
    public List<McpToolDescriptor> listTools(CancellationToken cancellation) {
        return listTools(McpRequestContext.of(config.id()), cancellation);
    }

    /** Discovers tools under {@code context}'s isolated session scope. */
    public List<McpToolDescriptor> listTools(
            McpRequestContext context, CancellationToken cancellation) {
        Objects.requireNonNull(cancellation, "cancellation");
        ensureOpen();
        cancellation.throwIfCancelled();
        ResolvedScope scope = acquireScope(context);
        try {
            ensureInitialized(scope, cancellation);
            return paginateList(
                    scope,
                    "tools/list",
                    "tools",
                    decoder::toolDescriptor,
                    cancellation);
        } finally {
            releaseSession(scope.session());
        }
    }

    /** Calls a remote tool under the default scope and preserves tool-level {@code isError}. */
    @Override
    public McpCallResult callTool(
            String toolName, JsonObject arguments, CancellationToken cancellation) {
        return callTool(toolName, arguments, McpRequestContext.of(config.id()), cancellation);
    }

    /** Calls a remote tool under {@code context}'s isolated session, credentials, and trace headers. */
    @Override
    public McpCallResult callTool(
            String toolName,
            JsonObject arguments,
            McpRequestContext context,
            CancellationToken cancellation) {
        Objects.requireNonNull(toolName, "toolName");
        Objects.requireNonNull(arguments, "arguments");
        Objects.requireNonNull(cancellation, "cancellation");
        if (toolName.isBlank()) {
            throw McpTransportException.notSent(
                    JaException.invalidArgument("MCP tool name cannot be blank"));
        }
        try {
            ensureOpen();
            cancellation.throwIfCancelled();
        } catch (JaException error) {
            throw McpTransportException.notSent(error);
        }
        ResolvedScope scope = acquireScope(context);
        try {
            try {
                // Any handshake/auth failure before tools/call leaves the tool definitively unsent.
                ensureInitialized(scope, cancellation);
            } catch (JaException error) {
                throw McpTransportException.notSent(error);
            }
            JsonObject params = JsonObject.builder()
                    .put("name", toolName)
                    .put("arguments", arguments)
                    .build();
            JsonObject response = requestEnvelope(scope, "tools/call", params, cancellation, true);
            try {
                return decoder.callResult(
                        decoder.resultObject(response, "tools/call"), config.id(), toolName);
            } catch (McpTransportException error) {
                throw error;
            } catch (JaException error) {
                throw McpTransportException.maybeSent(error);
            }
        } finally {
            releaseSession(scope.session());
        }
    }

    /** Lists resources advertised by the server under the default scope. */
    @Override
    public List<McpResourceDescriptor> listResources(CancellationToken cancellation) {
        return listResources(McpRequestContext.of(config.id()), cancellation);
    }

    /** Lists resources advertised by the server under {@code context}'s isolated session scope. */
    @Override
    public List<McpResourceDescriptor> listResources(
            McpRequestContext context, CancellationToken cancellation) {
        Objects.requireNonNull(cancellation, "cancellation");
        ensureOpen();
        cancellation.throwIfCancelled();
        ResolvedScope scope = acquireScope(context);
        try {
            ensureInitialized(scope, cancellation);
            return paginateList(
                    scope,
                    "resources/list",
                    "resources",
                    decoder::resourceDescriptor,
                    cancellation);
        } finally {
            releaseSession(scope.session());
        }
    }

    /** Reads one resource by URI under the default scope. */
    @Override
    public McpResourceContent readResource(String uri, CancellationToken cancellation) {
        return readResource(uri, McpRequestContext.of(config.id()), cancellation);
    }

    /** Reads one resource by URI under {@code context}'s isolated session scope. */
    @Override
    public McpResourceContent readResource(
            String uri, McpRequestContext context, CancellationToken cancellation) {
        Objects.requireNonNull(uri, "uri");
        Objects.requireNonNull(cancellation, "cancellation");
        if (uri.isBlank()) {
            throw JaException.invalidArgument("MCP resource uri cannot be blank");
        }
        ensureOpen();
        cancellation.throwIfCancelled();
        ResolvedScope scope = acquireScope(context);
        try {
            ensureInitialized(scope, cancellation);
            JsonObject params = JsonObject.builder().put("uri", uri).build();
            JsonObject response = requestEnvelope(scope, "resources/read", params, cancellation, true);
            return decoder.resourceContent(decoder.resultObject(response, "resources/read"), uri);
        } finally {
            releaseSession(scope.session());
        }
    }

    /** Lists prompts advertised by the server under the default scope. */
    @Override
    public List<McpPromptDescriptor> listPrompts(CancellationToken cancellation) {
        return listPrompts(McpRequestContext.of(config.id()), cancellation);
    }

    /** Lists prompts advertised by the server under {@code context}'s isolated session scope. */
    @Override
    public List<McpPromptDescriptor> listPrompts(
            McpRequestContext context, CancellationToken cancellation) {
        Objects.requireNonNull(cancellation, "cancellation");
        ensureOpen();
        cancellation.throwIfCancelled();
        ResolvedScope scope = acquireScope(context);
        try {
            ensureInitialized(scope, cancellation);
            return paginateList(
                    scope,
                    "prompts/list",
                    "prompts",
                    decoder::promptDescriptor,
                    cancellation);
        } finally {
            releaseSession(scope.session());
        }
    }

    /** Resolves one prompt template under the default scope. */
    @Override
    public McpPromptResult getPrompt(
            String name, Map<String, String> arguments, CancellationToken cancellation) {
        return getPrompt(name, arguments, McpRequestContext.of(config.id()), cancellation);
    }

    /** Resolves one prompt template under {@code context}'s isolated session scope. */
    @Override
    public McpPromptResult getPrompt(
            String name,
            Map<String, String> arguments,
            McpRequestContext context,
            CancellationToken cancellation) {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(cancellation, "cancellation");
        if (name.isBlank()) {
            throw JaException.invalidArgument("MCP prompt name cannot be blank");
        }
        Map<String, String> safeArgs = arguments == null ? Map.of() : arguments;
        JsonObject.Builder argBuilder = JsonObject.builder();
        safeArgs.forEach((key, value) -> argBuilder.put(
                Objects.requireNonNull(key, "prompt argument name"),
                Objects.requireNonNull(value, "prompt argument value")));
        ensureOpen();
        cancellation.throwIfCancelled();
        ResolvedScope scope = acquireScope(context);
        try {
            ensureInitialized(scope, cancellation);
            JsonObject.Builder params = JsonObject.builder().put("name", name);
            if (!safeArgs.isEmpty()) {
                params.put("arguments", argBuilder.build());
            }
            JsonObject response = requestEnvelope(scope, "prompts/get", params.build(), cancellation, true);
            return decoder.promptResult(decoder.resultObject(response, "prompts/get"));
        } finally {
            releaseSession(scope.session());
        }
    }

    /** Registers a callback triggered when {@code notifications/tools/list_changed} is received. */
    @Override
    public AutoCloseable onToolsListChanged(Runnable listener) {
        Objects.requireNonNull(listener, "listener");
        listChangedListeners.add(listener);
        return () -> listChangedListeners.remove(listener);
    }

    /** Probes initialization and discovery, converting ordinary server failures into a status snapshot. */
    @Override
    public McpServerStatus probe(CancellationToken cancellation) {
        Objects.requireNonNull(cancellation, "cancellation");
        try {
            initialize(cancellation);
            List<McpToolDescriptor> tools = listTools(cancellation);
            return new McpServerStatus(
                    config.id(), config.endpoint(), true, tools.size(), null, Instant.now());
        } catch (RuntimeException error) {
            if (cancellation.isCancelled()) {
                cancellation.throwIfCancelled();
            }
            if (error instanceof JaException jaException
                    && jaException.errorCode() == JaErrorCode.CANCELLED) {
                throw jaException;
            }
            return new McpServerStatus(
                    config.id(),
                    config.endpoint(),
                    false,
                    0,
                    safeMessage(error),
                    Instant.now());
        }
    }

    /** Closes active requests, listeners, isolated sessions, executor, and owned transport. */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        closeRegistration(transportListChangedRegistration);
        listChangedListeners.clear();
        synchronized (sessionsLock) {
            for (ScopeSession session : sessions.values()) {
                session.evicted = true;
            }
            sessions.clear();
        }
        defaultScopeKey = null;
        Map<CancellationTokenSource, CompletableFuture<HttpResponseSpec>> requests;
        synchronized (activeLock) {
            requests = new LinkedHashMap<>(activeRequests);
            activeRequests.clear();
        }
        requests.forEach((cancellation, outcome) -> {
            cancellation.cancel("MCP client closed");
            outcome.cancel(true);
        });
        executor.shutdownNow();
        if (ownsTransport && transport instanceof AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (Exception error) {
                LOGGER.warn("Failed to close MCP HTTP transport for server {}", config.id(), error);
            }
        }
    }

    /** Performs handshake inside the target scope's lock so distinct tenants initialize concurrently. */
    private void initializeScope(ResolvedScope scope, CancellationToken cancellation) {
        ScopeSession session = scope.session();
        synchronized (session.lock) {
            ensureOpen();
            cancellation.throwIfCancelled();
            if (session.initialized) {
                return;
            }
            session.sessionId = null;
            session.protocolVersion = PROTOCOL_VERSION;
            JsonObject params = JsonObject.builder()
                    .put("protocolVersion", PROTOCOL_VERSION)
                    .put("capabilities", JsonObject.empty())
                    .put("clientInfo", JsonObject.builder()
                            .put("name", "Ja Agent MCP")
                            .put("version", "1.0.0")
                            .build())
                    .build();
            try {
                JsonObject response = requestEnvelope(scope, "initialize", params, cancellation, false);
                JsonObject result = decoder.resultObject(response, "initialize");
                String negotiatedVersion = decoder.optionalString(result, "protocolVersion");
                if (negotiatedVersion != null && !negotiatedVersion.isBlank()) {
                    session.protocolVersion = negotiatedVersion;
                }
                notify(scope, "notifications/initialized", null, cancellation);
                ensureOpen();
                if (isCurrentGeneration(session)) {
                    session.initialized = true;
                }
            } catch (RuntimeException error) {
                if (isCurrentGeneration(session)) {
                    session.initialized = false;
                    session.sessionId = null;
                    session.protocolVersion = PROTOCOL_VERSION;
                }
                throw error;
            }
        }
    }

    /** Ensures the borrowed session scope has completed its initialize handshake. */
    private void ensureInitialized(ResolvedScope scope, CancellationToken cancellation) {
        if (!scope.session().initialized) {
            initializeScope(scope, cancellation);
        }
    }

    /** Computes the isolated session key, borrows a ref-counted session, and resolves headers/trace. */
    private ResolvedScope acquireScope(McpRequestContext context) {
        McpRequestContext effective = context == null ? McpRequestContext.of(config.id()) : context;
        Map<String, String> mergedHeaders = resolveMergedHeaders(effective);
        SessionScopeKey key = computeScopeKey(effective, mergedHeaders);
        ScopeSession session = borrowSession(key);
        if (effective.sessionKey() == null) {
            defaultScopeKey = key;
        }
        TraceContext captured = effective.traceContext();
        TraceContext trace = captured == null || captured.isEmpty() ? traceBridge.capture() : captured;
        return new ResolvedScope(session, mergedHeaders, trace);
    }

    /** Peeks an existing unexpired session without allocating a cache entry or incrementing borrows. */
    private ScopeSession peekSession(McpRequestContext context) {
        McpRequestContext effective = context == null ? McpRequestContext.of(config.id()) : context;
        Map<String, String> mergedHeaders = resolveMergedHeaders(effective);
        SessionScopeKey key = computeScopeKey(effective, mergedHeaders);
        return peekActiveSession(key);
    }

    /** Returns an active unexpired session for {@code key}, or {@code null} when absent or expired. */
    private ScopeSession peekActiveSession(SessionScopeKey key) {
        synchronized (sessionsLock) {
            ScopeSession session = sessions.get(key);
            if (session == null || session.evicted) {
                return null;
            }
            if (isExpired(session, clock.instant()) && session.activeBorrows == 0) {
                session.evicted = true;
                sessions.remove(key, session);
                return null;
            }
            return session;
        }
    }

    /**
     * Borrows a live session entry from the bounded LRU+TTL cache so active requests are never
     * evicted mid-flight and stale generations cannot mutate newer sessions.
     */
    private ScopeSession borrowSession(SessionScopeKey key) {
        synchronized (sessionsLock) {
            Instant now = clock.instant();
            evictExpiredIdleLocked(now);
            ScopeSession session = sessions.get(key);
            if (session != null && (session.evicted || (isExpired(session, now) && session.activeBorrows == 0))) {
                session.evicted = true;
                sessions.remove(key, session);
                session = null;
            }
            if (session == null) {
                session = new ScopeSession(key, sessionGenerations.incrementAndGet(), now);
                sessions.put(key, session);
            }
            session.activeBorrows++;
            session.lastAccessedAt = now;
            evictOverflowIdleLocked();
            return session;
        }
    }

    /** Releases one borrow and evicts the session immediately if expired, or trims idle LRU overflow. */
    private void releaseSession(ScopeSession session) {
        synchronized (sessionsLock) {
            if (session.activeBorrows > 0) {
                session.activeBorrows--;
            }
            Instant now = clock.instant();
            session.lastAccessedAt = now;
            if (session.activeBorrows == 0) {
                if (!session.evicted && isExpired(session, now)) {
                    session.evicted = true;
                    sessions.remove(session.key, session);
                }
                evictExpiredIdleLocked(now);
                evictOverflowIdleLocked();
            }
        }
    }

    /** Removes all idle sessions whose TTL has elapsed. Caller holds {@code sessionsLock}. */
    private void evictExpiredIdleLocked(Instant now) {
        Iterator<Map.Entry<SessionScopeKey, ScopeSession>> iterator = sessions.entrySet().iterator();
        while (iterator.hasNext()) {
            ScopeSession entry = iterator.next().getValue();
            if (entry.activeBorrows == 0 && isExpired(entry, now)) {
                entry.evicted = true;
                iterator.remove();
            }
        }
    }

    /** Evicts oldest idle sessions until cache size is within {@code maxSessions}. Caller holds {@code sessionsLock}. */
    private void evictOverflowIdleLocked() {
        if (sessions.size() <= maxSessions) {
            return;
        }
        Iterator<Map.Entry<SessionScopeKey, ScopeSession>> iterator = sessions.entrySet().iterator();
        while (sessions.size() > maxSessions && iterator.hasNext()) {
            ScopeSession entry = iterator.next().getValue();
            if (entry.activeBorrows == 0) {
                entry.evicted = true;
                iterator.remove();
            }
        }
    }

    /** Checks whether {@code session} is still the active generation mapped for its key. */
    private boolean isCurrentGeneration(ScopeSession session) {
        synchronized (sessionsLock) {
            return !session.evicted && sessions.get(session.key) == session;
        }
    }

    /** Checks whether {@code session} has been idle for at least {@code sessionTtl}. */
    private boolean isExpired(ScopeSession session, Instant now) {
        return !Duration.between(session.lastAccessedAt, now).minus(sessionTtl).isNegative();
    }

    /**
     * Returns the current count of live cached MCP HTTP sessions after evicting expired idle
     * entries.
     */
    public int activeSessionCount() {
        synchronized (sessionsLock) {
            evictExpiredIdleLocked(clock.instant());
            return sessions.size();
        }
    }

    /** Returns current cached session count for deterministic cache tests. */
    int cachedSessionCount() {
        synchronized (sessionsLock) {
            return sessions.size();
        }
    }

    /** Runs an explicit idle TTL + overflow eviction sweep for deterministic cache tests. */
    void evictIdleSessions() {
        synchronized (sessionsLock) {
            evictExpiredIdleLocked(clock.instant());
            evictOverflowIdleLocked();
        }
    }

    /** Merges static and dynamically resolved outbound headers for the request scope. */
    private Map<String, String> resolveMergedHeaders(McpRequestContext effective) {
        Map<String, String> mergedHeaders = new LinkedHashMap<>(config.headers());
        Map<String, String> resolvedDynamic = credentialResolver.resolveHeaders(effective);
        if (resolvedDynamic != null && !resolvedDynamic.isEmpty()) {
            resolvedDynamic.forEach((name, value) -> {
                Objects.requireNonNull(name, "resolved header name");
                Objects.requireNonNull(value, "resolved header value");
                setHeader(mergedHeaders, name, value);
            });
        }
        return mergedHeaders;
    }

    /** Computes the isolated session cache key from server, tenant, optional user, and credential hash. */
    private SessionScopeKey computeScopeKey(
            McpRequestContext effective, Map<String, String> mergedHeaders) {
        String tenantScope = effective.sessionKey() == null
                ? SYSTEM_SCOPE
                : effective.sessionKey().tenantId();
        String userScope = config.includeUserInSessionScope()
                ? (effective.sessionKey() == null ? SYSTEM_SCOPE : effective.sessionKey().userId())
                : SYSTEM_SCOPE;
        String credentialHash = hashCredentialHeaders(mergedHeaders);
        return new SessionScopeKey(config.id(), tenantScope, userScope, credentialHash);
    }

    /** Shared cursor-based pagination loop guarding against repeated cursors and runaway streams. */
    private <T> List<T> paginateList(
            ResolvedScope scope,
            String method,
            String arrayField,
            Function<JsonValue, T> mapper,
            CancellationToken cancellation) {
        List<T> items = new ArrayList<>();
        Set<String> cursors = new HashSet<>();
        String cursor = null;
        int pages = 0;
        do {
            cancellation.throwIfCancelled();
            JsonObject params = cursor == null
                    ? JsonObject.empty()
                    : JsonObject.builder().put("cursor", cursor).build();
            JsonObject response = requestEnvelope(scope, method, params, cancellation, true);
            JsonObject result = decoder.resultObject(response, method);
            JsonValue value = result.get(arrayField);
            if (!(value instanceof JsonArray array)) {
                throw JaException.protocolError(
                        "MCP " + method + " result is missing a " + arrayField + " array");
            }
            for (JsonValue item : array.values()) {
                items.add(mapper.apply(item));
            }
            String nextCursor = decoder.optionalString(result, "nextCursor");
            cursor = nextCursor == null || nextCursor.isBlank() ? null : nextCursor;
            if (cursor != null && !cursors.add(cursor)) {
                throw JaException.protocolError(
                        "MCP " + method + " returned a repeated nextCursor");
            }
            pages++;
            if (pages >= MAX_LIST_PAGES && cursor != null) {
                throw JaException.protocolError(
                        "MCP " + method + " exceeded the pagination safety limit");
            }
        } while (cursor != null);
        return List.copyOf(items);
    }

    /** Writes one JSON-RPC request and decodes its correlated response inside {@code scope}. */
    private JsonObject requestEnvelope(
            ResolvedScope scope,
            String method,
            JsonObject params,
            CancellationToken cancellation,
            boolean includeProtocol) {
        ensureOpen();
        cancellation.throwIfCancelled();
        long requestId = requestIds.getAndIncrement();
        JsonObject payload = JsonObject.builder()
                .put("jsonrpc", "2.0")
                .put("id", requestId)
                .put("method", method)
                .put("params", params)
                .build();
        HttpResponseSpec response;
        try {
            response = executeRequest(scope, payload, cancellation, includeProtocol);
            ensureSuccessful(response, scope.session());
            captureSession(response, scope.session());
        } catch (JaException error) {
            throw translateSessionFailure(error, scope.session());
        }
        if (!streamingTransportNotifies && decoder.countToolsListChanged(response) > 0) {
            notifyToolsListChanged();
        }
        JsonObject decoded = decoder.decode(response, requestId);
        if (decoded == null) {
            throw JaException.protocolError("MCP response did not contain request id " + requestId);
        }
        return decoded;
    }

    /** Writes one JSON-RPC notification and accepts the specification's empty 202/204 acknowledgement. */
    private void notify(
            ResolvedScope scope, String method, JsonObject params, CancellationToken cancellation) {
        ensureOpen();
        cancellation.throwIfCancelled();
        JsonObject.Builder payload = JsonObject.builder()
                .put("jsonrpc", "2.0")
                .put("method", method);
        if (params != null) {
            payload.put("params", params);
        }
        try {
            HttpResponseSpec response = executeRequest(scope, payload.build(), cancellation, true);
            ensureSuccessful(response, scope.session());
            captureSession(response, scope.session());
        } catch (JaException error) {
            throw translateSessionFailure(error, scope.session());
        }
    }

    /** Executes a transport call on a virtual thread so timeout and caller cancellation win the race. */
    private HttpResponseSpec executeRequest(
            ResolvedScope scope,
            JsonObject payload,
            CancellationToken cancellation,
            boolean includeProtocol) {
        final HttpRequestSpec request;
        try {
            endpointPolicy.validate(config.endpoint());
            request = new HttpRequestSpec(
                    config.endpoint(),
                    "POST",
                    requestHeaders(scope, includeProtocol),
                    codec.toJson(payload));
        } catch (JaException error) {
            throw McpTransportException.notSent(error);
        }
        CancellationTokenSource requestCancellation = new CancellationTokenSource();
        CompletableFuture<HttpResponseSpec> outcome = new CompletableFuture<>();
        AutoCloseable parentRegistration = cancellation.onCancel(() -> {
            requestCancellation.cancel(cancellation.reason());
            outcome.cancel(true);
        });
        boolean submitted = false;
        try {
            registerActiveRequest(requestCancellation, outcome);
            cancellation.throwIfCancelled();
            submitted = true;
            executor.execute(() -> {
                try {
                    outcome.complete(transport.execute(request, requestCancellation));
                } catch (Throwable error) {
                    outcome.completeExceptionally(error);
                }
            });
            if (cancellation.isCancelled()) {
                outcome.cancel(true);
            }
            return outcome.get(timeoutNanos(config.timeout()), TimeUnit.NANOSECONDS);
        } catch (TimeoutException error) {
            requestCancellation.cancel("MCP request timed out");
            outcome.cancel(true);
            throw McpTransportException.maybeSent(JaException.networkTimeout(
                    "MCP request timed out after " + config.timeout(), error));
        } catch (InterruptedException error) {
            requestCancellation.cancel("MCP request interrupted");
            outcome.cancel(true);
            Thread.currentThread().interrupt();
            JaException cancelled = JaException.cancelled("MCP request was interrupted", error);
            throw submitted
                    ? McpTransportException.maybeSent(cancelled)
                    : McpTransportException.notSent(cancelled);
        } catch (CancellationException error) {
            requestCancellation.cancel(cancellation.reason());
            String reason = cancellation.reason();
            JaException cancelled = JaException.cancelled(
                    reason == null ? "MCP request was cancelled" : reason, error);
            throw submitted
                    ? McpTransportException.maybeSent(cancelled)
                    : McpTransportException.notSent(cancelled);
        } catch (ExecutionException error) {
            Throwable cause = unwrap(error);
            if (cause instanceof McpTransportException transportError) {
                throw transportError;
            }
            if (cause instanceof JaException jaException) {
                throw OkHttpStreamableTransport.isPreSendFailure(cause)
                        ? McpTransportException.notSent(jaException)
                        : McpTransportException.maybeSent(jaException);
            }
            if (cancellation.isCancelled()) {
                JaException cancelled = JaException.cancelled(cancellation.reason(), cause);
                throw OkHttpStreamableTransport.isPreSendFailure(cause)
                        ? McpTransportException.notSent(cancelled)
                        : McpTransportException.maybeSent(cancelled);
            }
            JaException providerError = JaException.providerError(
                    "MCP HTTP transport failed: " + safeMessage(cause), true, null, cause);
            throw OkHttpStreamableTransport.isPreSendFailure(cause)
                    ? McpTransportException.notSent(providerError)
                    : McpTransportException.maybeSent(providerError);
        } catch (McpTransportException error) {
            throw error;
        } catch (RuntimeException error) {
            if (error instanceof JaException jaException) {
                throw submitted
                        ? McpTransportException.maybeSent(jaException)
                        : McpTransportException.notSent(jaException);
            }
            if (cancellation.isCancelled()) {
                JaException cancelled = JaException.cancelled(cancellation.reason(), error);
                throw submitted
                        ? McpTransportException.maybeSent(cancelled)
                        : McpTransportException.notSent(cancelled);
            }
            JaException providerError = JaException.providerError(
                    "MCP HTTP transport failed: " + safeMessage(error), true, null, error);
            throw submitted
                    ? McpTransportException.maybeSent(providerError)
                    : McpTransportException.notSent(providerError);
        } finally {
            activeRequests.remove(requestCancellation);
            closeRegistration(parentRegistration);
            requestCancellation.close();
        }
    }

    /** Registers an in-flight call atomically with the closed check so close cannot miss it. */
    private void registerActiveRequest(
            CancellationTokenSource cancellation, CompletableFuture<HttpResponseSpec> outcome) {
        synchronized (activeLock) {
            ensureOpen();
            activeRequests.put(cancellation, outcome);
        }
    }

    /**
     * Merges resolved credential headers, W3C trace headers, and protocol-owned headers without
     * permitting static or dynamic headers to forge remote MCP session identity.
     */
    private Map<String, String> requestHeaders(ResolvedScope scope, boolean includeProtocol) {
        Map<String, String> headers = new LinkedHashMap<>(scope.baseHeaders());
        injectTraceHeaders(headers, scope.traceContext());
        setHeader(headers, "Accept", JSON_MEDIA_TYPE + ", " + SSE_MEDIA_TYPE);
        setHeader(headers, "Content-Type", JSON_MEDIA_TYPE);
        setHeader(headers, SESSION_HEADER, null);
        setHeader(headers, PROTOCOL_HEADER, null);
        String currentSessionId = scope.session().sessionId;
        if (currentSessionId != null && !currentSessionId.isBlank()) {
            setHeader(headers, SESSION_HEADER, currentSessionId);
        }
        if (includeProtocol) {
            setHeader(headers, PROTOCOL_HEADER, scope.session().protocolVersion);
        }
        return headers;
    }

    /** Injects W3C trace headers through {@link ExecutionTraceBridge}, falling back to raw carrier fields. */
    private void injectTraceHeaders(Map<String, String> headers, TraceContext trace) {
        if (trace == null || trace.isEmpty()) {
            return;
        }
        Map<String, String> injected = traceBridge.injectHeaders(trace);
        boolean hasTraceparent = false;
        if (injected != null && !injected.isEmpty()) {
            for (Map.Entry<String, String> entry : injected.entrySet()) {
                if (entry.getKey() == null || entry.getValue() == null) {
                    continue;
                }
                setHeader(headers, entry.getKey(), entry.getValue());
                if (TRACEPARENT_HEADER.equalsIgnoreCase(entry.getKey())) {
                    hasTraceparent = true;
                }
            }
        }
        if (!hasTraceparent && trace.traceparent() != null && !trace.traceparent().isBlank()) {
            setHeader(headers, TRACEPARENT_HEADER, trace.traceparent());
        }
        if (!hasHeaderIgnoreCase(headers, TRACESTATE_HEADER)
                && trace.tracestate() != null
                && !trace.tracestate().isBlank()) {
            setHeader(headers, TRACESTATE_HEADER, trace.tracestate());
        }
    }

    /** Returns whether {@code headers} already contains {@code name} case-insensitively. */
    private static boolean hasHeaderIgnoreCase(Map<String, String> headers, String name) {
        for (String existing : headers.keySet()) {
            if (name.equalsIgnoreCase(existing)) {
                return true;
            }
        }
        return false;
    }

    /** Sets or removes one header using case-insensitive HTTP field-name semantics. */
    private static void setHeader(Map<String, String> headers, String name, String value) {
        headers.keySet().removeIf(name::equalsIgnoreCase);
        if (value != null) {
            headers.put(name, value);
        }
    }

    /**
     * Hashes canonicalized credential headers via SHA-256 so raw secrets are never retained in
     * session-map keys while volatile trace and protocol headers do not fragment sessions.
     */
    private static String hashCredentialHeaders(Map<String, String> headers) {
        if (headers.isEmpty()) {
            return "";
        }
        TreeMap<String, String> canonical = new TreeMap<>();
        headers.forEach((name, value) -> {
            String lower = name.toLowerCase(Locale.ROOT);
            if (!NON_CREDENTIAL_HEADERS.contains(lower)) {
                canonical.put(lower, value);
            }
        });
        if (canonical.isEmpty()) {
            return "";
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (Map.Entry<String, String> entry : canonical.entrySet()) {
                digest.update(entry.getKey().getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
                digest.update(entry.getValue().getBytes(StandardCharsets.UTF_8));
                digest.update((byte) '\n');
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException error) {
            throw JaException.internalError(
                    "SHA-256 is unavailable for MCP session scope isolation", error);
        }
    }

    /** Rejects non-2xx responses even when an injected transport returns them instead of throwing. */
    private void ensureSuccessful(HttpResponseSpec response, ScopeSession session) {
        if (response == null) {
            throw McpTransportException.maybeSent(
                    JaException.protocolError("MCP HTTP transport returned a null response"));
        }
        if (response.isSuccessful()) {
            return;
        }
        int status = response.statusCode();
        if (status == 404 && session.sessionId != null) {
            throw sessionExpired(session, null);
        }
        throw OkHttpStreamableTransport.classifyHttpError(status, httpErrorMessage(response));
    }

    /** Converts a transport-thrown 404 into an isolated scope session expiry boundary. */
    private JaException translateSessionFailure(JaException error, ScopeSession session) {
        if (Integer.valueOf(404).equals(error.httpStatus()) && session.sessionId != null) {
            return sessionExpired(session, error);
        }
        return error;
    }

    /** Invalidates only the matching generation so stale 404s cannot corrupt a newer session. */
    private McpTransportException sessionExpired(ScopeSession session, Throwable cause) {
        synchronized (sessionsLock) {
            if (!session.evicted && sessions.get(session.key) == session) {
                session.evicted = true;
                sessions.remove(session.key, session);
                session.initialized = false;
                session.sessionId = null;
                session.protocolVersion = PROTOCOL_VERSION;
            }
        }
        return McpTransportException.responseReceived(
                JaException.of(
                        JaErrorCode.CLIENT_ERROR,
                        false,
                        404,
                        null,
                        "MCP session expired; call initialize() or retry the operation to re-handshake",
                        cause),
                true);
    }

    /** Captures a newly assigned session id only while this session remains the active generation. */
    private void captureSession(HttpResponseSpec response, ScopeSession session) {
        String captured = response.header(SESSION_HEADER);
        if (captured != null && !captured.isBlank() && isCurrentGeneration(session)) {
            session.sessionId = captured;
        }
    }

    /** Dispatches {@code notifications/tools/list_changed} to every registered listener safely. */
    private void notifyToolsListChanged() {
        for (Runnable listener : listChangedListeners) {
            try {
                listener.run();
            } catch (RuntimeException error) {
                LOGGER.warn("MCP tools/list_changed listener failed for server {}: {}",
                        config.id(), safeMessage(error));
            }
        }
    }

    /**
     * Builds a bounded, redacted HTTP diagnostic; authentication failures discard the upstream body
     * because gateways may echo rejected credentials or internal policy details in it.
     */
    private static String httpErrorMessage(HttpResponseSpec response) {
        int status = response.statusCode();
        if (status == 401 || status == 403) {
            return "MCP server HTTP " + status + " authentication failed";
        }
        String body = response.body() == null ? "" : response.body().trim();
        if (body.isEmpty()) {
            return "MCP HTTP request failed with status " + status;
        }
        return "MCP HTTP request failed with status " + status + ": "
                + SensitiveDataSanitizer.sanitizeDiagnostic(body, MAX_ERROR_BODY_CHARS);
    }

    /** Creates the owned streaming transport only after the endpoint passes {@code endpointPolicy}. */
    private static HttpTransport defaultTransport(
            McpServerConfig config, JsonCodec codec, McpEndpointPolicy endpointPolicy) {
        Objects.requireNonNull(config, "config");
        Objects.requireNonNull(codec, "codec");
        McpEndpointPolicy policy = endpointPolicy == null
                ? McpEndpointPolicy.allowAbsoluteHttp()
                : endpointPolicy;
        policy.validate(config.endpoint());
        return new OkHttpStreamableTransport(config, codec, policy);
    }

    /** Converts a duration to nanoseconds while saturating unusually large valid configurations. */
    private static long timeoutNanos(Duration timeout) {
        try {
            return Math.max(1L, timeout.toNanos());
        } catch (ArithmeticException error) {
            return Long.MAX_VALUE;
        }
    }

    /** Unwraps asynchronous wrappers while retaining the original transport failure. */
    private static Throwable unwrap(Throwable error) {
        Throwable current = error;
        while ((current instanceof ExecutionException || current instanceof CompletionException)
                && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    /** Returns a concise, redacted diagnostic without dumping configuration headers or tool arguments. */
    private static String safeMessage(Throwable error) {
        Throwable unwrapped = unwrap(error);
        String message = unwrapped.getMessage();
        if (message == null || message.isBlank()) {
            return unwrapped.getClass().getSimpleName();
        }
        return SensitiveDataSanitizer.sanitizeDiagnostic(message, MAX_ERROR_BODY_CHARS);
    }

    /** Rejects operations after close as definitively not sent. */
    private void ensureOpen() {
        if (closed.get()) {
            throw McpTransportException.notSent(JaException.invalidArgument("MCP client is closed"));
        }
    }

    /** Closes a cancellation or notification registration without masking the primary outcome. */
    private static void closeRegistration(AutoCloseable registration) {
        if (registration == null) {
            return;
        }
        try {
            registration.close();
        } catch (Exception error) {
            LOGGER.warn("Failed to close MCP registration", error);
        }
    }

    /** Composite isolation key separating remote MCP sessions by server, tenant, user, and credentials. */
    private record SessionScopeKey(
            String serverId,
            String tenantScope,
            String userScope,
            String credentialScopeHash) {
    }

    /** Mutable generation-stamped session state confined strictly to one {@link SessionScopeKey}. */
    private static final class ScopeSession {
        private final SessionScopeKey key;
        private final long generation;
        private final Object lock = new Object();
        private volatile boolean initialized;
        private volatile String sessionId;
        private volatile String protocolVersion = PROTOCOL_VERSION;
        private volatile boolean evicted;
        private int activeBorrows;
        private Instant lastAccessedAt;

        /** Creates a new generation entry stamped with its initial access instant. */
        private ScopeSession(SessionScopeKey key, long generation, Instant now) {
            this.key = key;
            this.generation = generation;
            this.lastAccessedAt = now;
        }
    }

    /** Per-request resolved scope pairing isolated session state with dynamic headers and trace carrier. */
    private record ResolvedScope(
            ScopeSession session,
            Map<String, String> baseHeaders,
            TraceContext traceContext) {
    }
}
