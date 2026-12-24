/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.mcp.transport;

import io.github.kongweiguang.ja.agent.mcp.McpCallResult;
import io.github.kongweiguang.ja.agent.mcp.McpClient;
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
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.error.SensitiveDataSanitizer;
import io.github.kongweiguang.ja.ai.json.JacksonJsonCodec;
import io.github.kongweiguang.ja.ai.json.JsonArray;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.json.JsonValue;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * MCP client for one fixed local subprocess execution identity over line-delimited stdio.
 *
 * <p>Unlike the multi-tenant {@link StreamableHttpMcpClient}, one instance represents one command,
 * environment, working directory, and process scope. Request context therefore cannot select a
 * different remote identity. Protocol semantics are composed through {@link McpProtocolOperations}
 * while {@link StdioMcpTransport} retains process, generation, and pinned-session lifecycle state.
 *
 * @author kongweiguang
 */
public final class StdioMcpClient implements McpClient, McpResourceClient, McpPromptClient {
    private static final Logger LOGGER = LoggerFactory.getLogger(StdioMcpClient.class);
    private static final int MAX_ERROR_CHARS = 256;

    private final McpServerConfig config;
    private final StdioMcpTransport transport;
    private final JacksonJsonCodec codec;
    private final McpResponseDecoder decoder;
    private final McpProtocolOperations protocol;
    private final boolean ownsTransport;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final List<Runnable> listChangedListeners = new CopyOnWriteArrayList<>();
    private final ExecutorService notificationExecutor;
    private final AutoCloseable transportListChangedRegistration;
    private final AtomicReference<CatalogSnapshot> catalogRef =
            new AtomicReference<>(CatalogSnapshot.EMPTY);

    /** Creates an owned transport with no additional environment, working directory, or revision. */
    public StdioMcpClient(McpServerConfig config, List<String> command) {
        this(config, command, Map.of(), null, null);
    }

    /** Creates an owned transport with an explicit environment and optional working directory. */
    public StdioMcpClient(
            McpServerConfig config,
            List<String> command,
            Map<String, String> environment,
            Path workingDirectory) {
        this(config, command, environment, workingDirectory, null);
    }

    /** Creates an owned transport including an exact optional environment revision fingerprint. */
    public StdioMcpClient(
            McpServerConfig config,
            List<String> command,
            Map<String, String> environment,
            Path workingDirectory,
            String environmentRevision) {
        this(
                config,
                command,
                environment,
                workingDirectory,
                environmentRevision,
                new JacksonJsonCodec());
    }

    /** Creates a client around one codec so request, response, and digest canonicalization agree. */
    private StdioMcpClient(
            McpServerConfig config,
            List<String> command,
            Map<String, String> environment,
            Path workingDirectory,
            String environmentRevision,
            JacksonJsonCodec codec) {
        this(
                config,
                ownedTransport(
                        config, command, environment, workingDirectory, environmentRevision, codec),
                true,
                codec);
    }

    /**
     * Creates a borrowed-client view without taking ownership of the caller's transport.
     *
     * <p>Closing this client detaches its listeners but deliberately leaves the transport and its
     * subprocess available to the owner.
     */
    public StdioMcpClient(McpServerConfig config, StdioMcpTransport transport) {
        this(config, transport, false, new JacksonJsonCodec());
    }

    /** Validates and composes the shared decoder and protocol operations around one transport. */
    private StdioMcpClient(
            McpServerConfig config,
            StdioMcpTransport transport,
            boolean ownsTransport,
            JacksonJsonCodec codec) {
        this.config = Objects.requireNonNull(config, "config");
        this.transport = Objects.requireNonNull(transport, "transport");
        this.codec = Objects.requireNonNull(codec, "codec");
        this.decoder = new McpResponseDecoder(codec);
        this.protocol = new McpProtocolOperations(decoder);
        this.ownsTransport = ownsTransport;
        this.notificationExecutor = Executors.newVirtualThreadPerTaskExecutor();
        this.transportListChangedRegistration =
                this.transport.onToolsListChanged(this::notifyToolsListChangedAsync);
    }

    /** Builds an owned transport only after validating values needed before constructor delegation. */
    private static StdioMcpTransport ownedTransport(
            McpServerConfig config,
            List<String> command,
            Map<String, String> environment,
            Path workingDirectory,
            String environmentRevision,
            JacksonJsonCodec codec) {
        Objects.requireNonNull(config, "config");
        Objects.requireNonNull(codec, "codec");
        return new StdioMcpTransport(
                config.id(),
                command,
                environment,
                workingDirectory,
                config.timeout(),
                codec,
                environmentRevision);
    }

    /** Returns the immutable server policy associated with this fixed process identity. */
    public McpServerConfig config() {
        return config;
    }

    /** Returns the transport's non-secret launch fingerprint for approval-drift detection. */
    @Override
    public String environmentFingerprint() {
        return transport.environmentFingerprint();
    }

    /** Returns whether the currently active subprocess generation is valid and alive. */
    public boolean isAlive() {
        return transport.isAlive();
    }

    /** Performs or joins the single handshake for one acquired subprocess generation. */
    @Override
    public void initialize(CancellationToken cancellation) {
        Objects.requireNonNull(cancellation, "cancellation");
        ensureOpen();
        cancellation.throwIfCancelled();
        StdioMcpTransport.StdioSession session = transport.acquireSession(cancellation);
        ensureInitialized(session, cancellation);
    }

    /**
     * Joins the pinned generation's single-flight handshake using shared protocol version checks.
     *
     * <p>The session never acquires a replacement generation, so a failed handshake cannot leak a
     * request into a fresh but uninitialized subprocess.
     */
    void ensureInitialized(
            StdioMcpTransport.StdioSession session, CancellationToken cancellation) {
        Objects.requireNonNull(session, "session");
        Objects.requireNonNull(cancellation, "cancellation");
        session.ensureInitialized(
                (pinned, initCancellation) -> protocol.initialize(
                        exchangeFor(pinned), initCancellation),
                cancellation);
    }

    /**
     * Discovers tools on one pinned session and publishes only newer-or-equal catalog snapshots.
     *
     * <p>Pagination state remains local to this invocation; a crash cannot continue a stale cursor
     * in another process generation or implicitly spawn a replacement during the operation.
     */
    @Override
    public List<McpToolDescriptor> listTools(CancellationToken cancellation) {
        Objects.requireNonNull(cancellation, "cancellation");
        ensureOpen();
        cancellation.throwIfCancelled();
        StdioMcpTransport.StdioSession session = transport.acquireSession(cancellation);
        ensureInitialized(session, cancellation);
        List<McpToolDescriptor> descriptors = protocol.listTools(exchangeFor(session), cancellation);
        recordCatalogSnapshot(session.generationId(), descriptors);
        return descriptors;
    }

    /** Invokes a tool under this client's single fixed execution identity. */
    @Override
    public McpCallResult callTool(
            String toolName, JsonObject arguments, CancellationToken cancellation) {
        try {
            Objects.requireNonNull(toolName, "toolName");
            Objects.requireNonNull(arguments, "arguments");
            Objects.requireNonNull(cancellation, "cancellation");
            if (toolName.isBlank()) {
                throw JaException.invalidArgument("MCP tool name cannot be blank");
            }
            ensureOpen();
            cancellation.throwIfCancelled();
        } catch (JaException error) {
            throw McpTransportException.notSent(error);
        }

        final StdioMcpTransport.StdioSession session;
        try {
            session = transport.acquireSession(cancellation);
            ensureInitialized(session, cancellation);
            verifyNoSchemaDriftBeforeCall(session, toolName, cancellation);
        } catch (JaException error) {
            // No tools/call bytes have been written on any of these paths, regardless of handshake I/O.
            throw McpTransportException.notSent(error);
        } catch (RuntimeException error) {
            throw McpTransportException.notSent(JaException.providerError(
                    "MCP stdio pre-call initialization or drift check failed",
                    false,
                    null,
                    error));
        }
        return protocol.callTool(
                exchangeFor(session), config.id(), toolName, arguments, cancellation);
    }

    /**
     * Delegates the context overload to the fixed process scope rather than inventing tenant sessions.
     *
     * <p>The context remains useful to callers and tracing adapters, but cannot alter this client's
     * command, environment, or subprocess identity.
     */
    @Override
    public McpCallResult callTool(
            String toolName,
            JsonObject arguments,
            McpRequestContext context,
            CancellationToken cancellation) {
        return callTool(toolName, arguments, cancellation);
    }

    /**
     * Re-discoveres on a newer generation before calling a previously observed tool.
     *
     * <p>A changed or missing target is definitively unsent and emits asynchronous invalidation.
     * Identical target schemas may proceed, while changes to any other catalog entry still notify
     * listeners so cached registries cannot remain stale.
     */
    private void verifyNoSchemaDriftBeforeCall(
            StdioMcpTransport.StdioSession session,
            String toolName,
            CancellationToken cancellation) {
        CatalogSnapshot previous = catalogRef.get();
        String previousDigest = previous.descriptorDigests().get(toolName);
        if (previousDigest == null || previous.generationId() == session.generationId()) {
            return;
        }

        List<McpToolDescriptor> discovered = protocol.listTools(exchangeFor(session), cancellation);
        CatalogSnapshot fresh = catalogSnapshot(session.generationId(), discovered);
        catalogRef.updateAndGet(current -> session.generationId() >= current.generationId()
                ? fresh
                : current);

        String freshDigest = fresh.descriptorDigests().get(toolName);
        boolean targetDrifted = freshDigest == null || !previousDigest.equals(freshDigest);
        boolean catalogChanged = !previous.descriptorDigests().equals(fresh.descriptorDigests());
        if (targetDrifted || catalogChanged) {
            notifyToolsListChangedAsync();
        }
        if (targetDrifted) {
            throw McpTransportException.notSent(JaException.protocolError(
                    "MCP tool '" + toolName
                            + "' drifted or vanished after subprocess restart; "
                            + "refresh tools and re-approve"));
        }
    }

    /** Lists resources after initializing exactly one pinned subprocess session. */
    @Override
    public List<McpResourceDescriptor> listResources(CancellationToken cancellation) {
        Objects.requireNonNull(cancellation, "cancellation");
        ensureOpen();
        cancellation.throwIfCancelled();
        StdioMcpTransport.StdioSession session = transport.acquireSession(cancellation);
        ensureInitialized(session, cancellation);
        return protocol.listResources(exchangeFor(session), cancellation);
    }

    /** Reads one resource after validating input and initializing exactly one pinned session. */
    @Override
    public McpResourceContent readResource(String uri, CancellationToken cancellation) {
        Objects.requireNonNull(uri, "uri");
        if (uri.isBlank()) {
            throw JaException.invalidArgument("MCP resource uri cannot be blank");
        }
        Objects.requireNonNull(cancellation, "cancellation");
        ensureOpen();
        cancellation.throwIfCancelled();
        StdioMcpTransport.StdioSession session = transport.acquireSession(cancellation);
        ensureInitialized(session, cancellation);
        return protocol.readResource(exchangeFor(session), uri, cancellation);
    }

    /** Lists prompts after initializing exactly one pinned subprocess session. */
    @Override
    public List<McpPromptDescriptor> listPrompts(CancellationToken cancellation) {
        Objects.requireNonNull(cancellation, "cancellation");
        ensureOpen();
        cancellation.throwIfCancelled();
        StdioMcpTransport.StdioSession session = transport.acquireSession(cancellation);
        ensureInitialized(session, cancellation);
        return protocol.listPrompts(exchangeFor(session), cancellation);
    }

    /** Resolves one prompt after validating arguments and initializing one pinned session. */
    @Override
    public McpPromptResult getPrompt(
            String name, Map<String, String> arguments, CancellationToken cancellation) {
        Objects.requireNonNull(name, "name");
        if (name.isBlank()) {
            throw JaException.invalidArgument("MCP prompt name cannot be blank");
        }
        Objects.requireNonNull(cancellation, "cancellation");
        Map<String, String> safeArguments = arguments == null ? Map.of() : arguments;
        safeArguments.forEach((key, value) -> {
            Objects.requireNonNull(key, "prompt argument name");
            Objects.requireNonNull(value, "prompt argument value");
        });
        ensureOpen();
        cancellation.throwIfCancelled();
        StdioMcpTransport.StdioSession session = transport.acquireSession(cancellation);
        ensureInitialized(session, cancellation);
        return protocol.getPrompt(exchangeFor(session), name, safeArguments, cancellation);
    }

    /** Probes initialization and discovery with shared cancellation and sanitized diagnostics. */
    @Override
    public McpServerStatus probe(CancellationToken cancellation) {
        return protocol.probe(config, this::initialize, this::listTools, cancellation);
    }

    /** Registers an asynchronous catalog invalidation callback and returns its removal handle. */
    @Override
    public AutoCloseable onToolsListChanged(Runnable listener) {
        Objects.requireNonNull(listener, "listener");
        listChangedListeners.add(listener);
        return () -> listChangedListeners.remove(listener);
    }

    /**
     * Schedules listeners away from the transport stdout pump to prevent re-entrant I/O deadlocks.
     *
     * <p>No synchronous fallback runs after executor rejection; in particular, close never causes a
     * listener to execute on the stdout reader thread.
     */
    private void notifyToolsListChangedAsync() {
        if (closed.get()) {
            return;
        }
        try {
            notificationExecutor.execute(this::dispatchToolsListChanged);
        } catch (RejectedExecutionException error) {
            if (!closed.get()) {
                LOGGER.warn("MCP stdio list_changed executor rejected a notification for server {}",
                        config.id());
            }
        }
    }

    /** Invokes each listener independently and contains callback failures to that listener. */
    private void dispatchToolsListChanged() {
        for (Runnable listener : listChangedListeners) {
            try {
                listener.run();
            } catch (RuntimeException error) {
                LOGGER.warn("MCP stdio list_changed listener failed for server {}: {}",
                        config.id(), safeMessage(error));
            }
        }
    }

    /** Records a descriptor digest snapshot only when its generation is not older than the current one. */
    private void recordCatalogSnapshot(
            long generationId, List<McpToolDescriptor> descriptors) {
        CatalogSnapshot fresh = catalogSnapshot(generationId, descriptors);
        catalogRef.updateAndGet(current -> generationId >= current.generationId() ? fresh : current);
    }

    /** Builds an immutable generation-stamped map of canonical tool descriptor digests. */
    private CatalogSnapshot catalogSnapshot(
            long generationId, List<McpToolDescriptor> descriptors) {
        Map<String, String> digests = new LinkedHashMap<>();
        for (McpToolDescriptor descriptor : descriptors) {
            digests.put(descriptor.name(), descriptorDigest(descriptor));
        }
        return new CatalogSnapshot(generationId, digests);
    }

    /** Hashes name, description, and recursively key-sorted schema without retaining schema secrets. */
    private String descriptorDigest(McpToolDescriptor descriptor) {
        StringBuilder canonical = new StringBuilder();
        appendLengthPrefixed(canonical, descriptor.name());
        appendLengthPrefixed(canonical, descriptor.description());
        appendLengthPrefixed(canonical, canonicalJson(descriptor.inputSchema()));
        return sha256(canonical.toString());
    }

    /** Renders JSON with recursively sorted object keys while preserving array order and scalar values. */
    private String canonicalJson(JsonValue value) {
        if (value instanceof JsonObject object) {
            StringBuilder canonical = new StringBuilder("{");
            boolean first = true;
            for (Map.Entry<String, JsonValue> entry
                    : new TreeMap<>(object.fields()).entrySet()) {
                if (!first) {
                    canonical.append(',');
                }
                first = false;
                canonical.append(codec.toJson(JsonValue.of(entry.getKey())))
                        .append(':')
                        .append(canonicalJson(entry.getValue()));
            }
            return canonical.append('}').toString();
        }
        if (value instanceof JsonArray array) {
            StringBuilder canonical = new StringBuilder("[");
            for (int index = 0; index < array.values().size(); index++) {
                if (index > 0) {
                    canonical.append(',');
                }
                canonical.append(canonicalJson(array.values().get(index)));
            }
            return canonical.append(']').toString();
        }
        return codec.toJson(value);
    }

    /** Appends one UTF-8 byte-length-prefixed component to avoid digest boundary collisions. */
    private static void appendLengthPrefixed(StringBuilder target, String value) {
        target.append(value.getBytes(StandardCharsets.UTF_8).length)
                .append(':')
                .append(value)
                .append('\n');
    }

    /** Returns a SHA-256 digest or fails locally if the JDK algorithm is unavailable. */
    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) {
            throw JaException.internalError(
                    "SHA-256 is unavailable for MCP stdio descriptor drift detection", error);
        }
    }

    /** Adapts one pinned session to shared protocol operations without allowing generation hopping. */
    private static McpExchange exchangeFor(StdioMcpTransport.StdioSession session) {
        return new McpExchange() {
            @Override
            public JsonObject request(
                    String method, JsonObject params, CancellationToken cancellation) {
                return session.sendRequest(method, params, cancellation);
            }

            @Override
            public void notify(
                    String method, JsonObject params, CancellationToken cancellation) {
                session.sendNotification(method, params, cancellation);
            }
        };
    }

    /** Rejects new operations after close with a definitive pre-dispatch failure. */
    private void ensureOpen() {
        if (closed.get()) {
            throw McpTransportException.notSent(
                    JaException.invalidArgument("MCP stdio client is closed"));
        }
    }

    /**
     * Detaches callbacks and stops notification work before closing only an owned transport.
     *
     * <p>The atomic guard makes repeated close calls harmless and preserves borrowed-process life.
     */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        closeRegistration(transportListChangedRegistration);
        listChangedListeners.clear();
        notificationExecutor.shutdownNow();
        if (ownsTransport) {
            try {
                transport.close();
            } catch (RuntimeException error) {
                LOGGER.warn("Failed to close MCP stdio transport for server {}: {}",
                        config.id(), safeMessage(error));
            }
        }
    }

    /** Closes a registration without masking the client's primary lifecycle outcome. */
    private static void closeRegistration(AutoCloseable registration) {
        if (registration == null) {
            return;
        }
        try {
            registration.close();
        } catch (Exception error) {
            LOGGER.warn("Failed to close MCP stdio listener registration: {}", safeMessage(error));
        }
    }

    /** Returns a bounded sanitized callback diagnostic. */
    private static String safeMessage(Throwable error) {
        String message = error.getMessage();
        if (message == null || message.isBlank()) {
            message = error.getClass().getSimpleName();
        }
        return SensitiveDataSanitizer.sanitizeDiagnostic(message, MAX_ERROR_CHARS);
    }

    /** Immutable catalog identity used to compare descriptors across subprocess generations. */
    private record CatalogSnapshot(long generationId, Map<String, String> descriptorDigests) {
        private static final CatalogSnapshot EMPTY = new CatalogSnapshot(-1L, Map.of());

        /** Takes a defensive snapshot so caller-owned descriptor maps cannot mutate approvals. */
        private CatalogSnapshot {
            descriptorDigests = Map.copyOf(Objects.requireNonNull(
                    descriptorDigests, "descriptorDigests"));
        }
    }
}
