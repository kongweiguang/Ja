/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.mcp;

import io.github.kongweiguang.ja.agent.extension.AgentExtension;
import io.github.kongweiguang.ja.agent.extension.ExtensionSnapshot;
import io.github.kongweiguang.ja.agent.extension.ResourceOwnership;
import io.github.kongweiguang.ja.agent.tool.AgentTool;
import io.github.kongweiguang.ja.agent.trace.ExecutionTraceBridge;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.error.SensitiveDataSanitizer;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.stream.CancellationTokenSource;
import io.github.kongweiguang.ja.agent.mcp.transport.StdioMcpClient;
import io.github.kongweiguang.ja.agent.mcp.transport.StreamableHttpMcpClient;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * OCP extension discovering and contributing tools from any number of optional MCP servers through
 * atomic versioned {@link ExtensionSnapshot} updates and explicit {@link ResourceOwnership}.
 *
 * <p>Discovery runs lazily on first use and may be refreshed explicitly or automatically in
 * response to coalesced {@code notifications/tools/list_changed} events. Each server is isolated
 * behind its own client, catalog snapshot, and diagnostic status so a failing server never blocks
 * healthy peers.
 *
 * @author kongweiguang
 */
public final class McpExtension implements AgentExtension {
    /** Stable extension identity used by the core {@code ExtensionRegistry}. */
    public static final String ID = "mcp";
    /** Default coalescing window applied to bursts of {@code tools/list_changed} notifications. */
    public static final Duration DEFAULT_REFRESH_COALESCE_DELAY = Duration.ofMillis(50L);

    private static final Logger LOGGER = LoggerFactory.getLogger(McpExtension.class);
    private static final int MAX_ERROR_CHARS = 256;

    private final List<ServerBinding> bindings;
    private final List<AutoCloseable> listChangedRegistrations;
    private final List<Runnable> snapshotChangedListeners = new CopyOnWriteArrayList<>();
    private final ResourceOwnership ownership;
    private final ExecutionTraceBridge traceBridge;
    private final Duration refreshCoalesceDelay;
    private final Object refreshLock = new Object();
    private final AtomicLong versionCounter = new AtomicLong(0L);
    private final AtomicReference<ExtensionSnapshot> snapshotRef =
            new AtomicReference<>(new ExtensionSnapshot(ID, 0L, List.of(), List.of()));
    private final AtomicReference<Map<String, McpCatalogSnapshot>> catalogSnapshotsRef =
            new AtomicReference<>(Map.of());
    private final AtomicBoolean refreshPending = new AtomicBoolean();
    private final AtomicBoolean refreshScheduled = new AtomicBoolean();

    private volatile List<McpServerStatus> statuses = List.of();
    private volatile boolean started;
    private volatile boolean closed;
    private volatile Thread refreshWorker;

    /** Creates an {@code OWNED} extension using one Streamable HTTP client per configuration. */
    public McpExtension(McpServerConfig... configs) {
        this(List.of(configs));
    }

    /** Creates an {@code OWNED} extension using default HTTP clients, no dynamic auth, and no-op tracing. */
    public McpExtension(List<McpServerConfig> configs) {
        this(
                configs,
                McpCredentialResolver.empty(),
                ExecutionTraceBridge.noop(),
                DEFAULT_REFRESH_COALESCE_DELAY);
    }

    /**
     * Creates an {@code OWNED} extension using Streamable HTTP clients wired with dynamic
     * credential resolution and W3C trace propagation.
     *
     * @param configs ordered server configurations
     * @param credentialResolver dynamic per-request header resolver
     * @param traceBridge framework-neutral W3C trace propagation bridge
     */
    public McpExtension(
            List<McpServerConfig> configs,
            McpCredentialResolver credentialResolver,
            ExecutionTraceBridge traceBridge) {
        this(configs, credentialResolver, traceBridge, DEFAULT_REFRESH_COALESCE_DELAY);
    }

    /**
     * Creates an {@code OWNED} extension with configurable notification coalescing delay.
     *
     * @param configs ordered server configurations
     * @param credentialResolver dynamic per-request header resolver
     * @param traceBridge framework-neutral W3C trace propagation bridge
     * @param refreshCoalesceDelay non-negative debounce window coalescing rapid notifications
     */
    public McpExtension(
            List<McpServerConfig> configs,
            McpCredentialResolver credentialResolver,
            ExecutionTraceBridge traceBridge,
            Duration refreshCoalesceDelay) {
        this(
                requireHttpConfigs(configs),
                config -> new StreamableHttpMcpClient(config, credentialResolver, traceBridge),
                ResourceOwnership.OWNED,
                traceBridge,
                refreshCoalesceDelay);
    }

    /**
     * Creates a {@code BORROWED} extension wrapping an externally managed client instance.
     *
     * <p>Closing this extension detaches notification listeners without closing {@code client}.
     *
     * @param config server policy matching {@code client}
     * @param client host-managed MCP client
     */
    public McpExtension(McpServerConfig config, McpClient client) {
        this(
                List.of(Objects.requireNonNull(config, "config")),
                ignored -> Objects.requireNonNull(client, "client"),
                ResourceOwnership.BORROWED,
                ExecutionTraceBridge.noop(),
                DEFAULT_REFRESH_COALESCE_DELAY);
    }

    /**
     * Creates an {@code OWNED} extension using an open client factory for transport substitution.
     *
     * @param configs ordered server configurations
     * @param clientFactory factory invoked independently for each server
     */
    public McpExtension(
            List<McpServerConfig> configs,
            Function<McpServerConfig, ? extends McpClient> clientFactory) {
        this(
                configs,
                clientFactory,
                ResourceOwnership.OWNED,
                ExecutionTraceBridge.noop(),
                DEFAULT_REFRESH_COALESCE_DELAY);
    }

    /**
     * Full constructor permitting explicit ownership, trace propagation, and coalescing tuning.
     *
     * @param configs ordered server configurations
     * @param clientFactory factory invoked independently for each server
     * @param ownership whether {@link #close()} closes created clients
     * @param traceBridge framework-neutral trace propagation bridge
     * @param refreshCoalesceDelay non-negative coalescing window for {@code list_changed} events
     */
    public McpExtension(
            List<McpServerConfig> configs,
            Function<McpServerConfig, ? extends McpClient> clientFactory,
            ResourceOwnership ownership,
            ExecutionTraceBridge traceBridge,
            Duration refreshCoalesceDelay) {
        Objects.requireNonNull(configs, "configs");
        Objects.requireNonNull(clientFactory, "clientFactory");
        this.ownership = Objects.requireNonNull(ownership, "ownership");
        this.traceBridge = traceBridge == null ? ExecutionTraceBridge.noop() : traceBridge;
        this.refreshCoalesceDelay = Objects.requireNonNull(refreshCoalesceDelay, "refreshCoalesceDelay");
        if (refreshCoalesceDelay.isNegative()) {
            throw JaException.invalidArgument("MCP refresh coalesce delay cannot be negative");
        }
        List<McpServerConfig> snapshot = List.copyOf(configs);
        Set<String> ids = new HashSet<>();
        for (McpServerConfig config : snapshot) {
            if (!ids.add(config.id())) {
                throw JaException.invalidArgument("Duplicate MCP server id: " + config.id());
            }
        }
        List<ServerBinding> created = new ArrayList<>(snapshot.size());
        List<AutoCloseable> registrations = new ArrayList<>(snapshot.size());
        for (McpServerConfig config : snapshot) {
            McpClient client = null;
            String factoryError = null;
            try {
                client = clientFactory.apply(config);
                if (client == null) {
                    factoryError = "MCP client factory returned null";
                } else {
                    registrations.add(client.onToolsListChanged(this::scheduleCoalescedRefresh));
                }
            } catch (RuntimeException error) {
                factoryError = safeMessage(error);
                LOGGER.warn("Could not create MCP client for server {}", config.id(), error);
            }
            created.add(new ServerBinding(config, client, factoryError));
        }
        this.bindings = List.copyOf(created);
        this.listChangedRegistrations = List.copyOf(registrations);
    }

    /** Creates an owned stdio extension with an empty environment and default launch identity. */
    public static McpExtension stdio(McpServerConfig config, List<String> command) {
        return stdio(config, command, Map.of(), null, null);
    }

    /**
     * Creates an owned stdio extension whose close operation always destroys its subprocess.
     *
     * <p>The full constructor is intentional: stdio factories bypass the HTTP-default constructor's
     * scheme rejection while retaining the same discovery, refresh, and ownership behavior.
     */
    public static McpExtension stdio(
            McpServerConfig config,
            List<String> command,
            Map<String, String> environment,
            Path workingDirectory,
            String environmentRevision) {
        Objects.requireNonNull(config, "config");
        Objects.requireNonNull(command, "command");
        return new McpExtension(
                List.of(config),
                cfg -> new StdioMcpClient(
                        cfg, command, environment, workingDirectory, environmentRevision),
                ResourceOwnership.OWNED,
                ExecutionTraceBridge.noop(),
                DEFAULT_REFRESH_COALESCE_DELAY);
    }

    /**
     * Returns an immutable HTTP-only configuration snapshot after rejecting stdio up front.
     *
     * <p>Snapshot creation and validation happen while constructor arguments are evaluated, before
     * the full constructor can isolate factory failures or observe a concurrently mutated list.
     */
    private static List<McpServerConfig> requireHttpConfigs(List<McpServerConfig> configs) {
        List<McpServerConfig> snapshot = List.copyOf(Objects.requireNonNull(configs, "configs"));
        for (McpServerConfig config : snapshot) {
            if ("stdio".equalsIgnoreCase(config.endpoint().getScheme())) {
                throw JaException.invalidArgument(
                        "MCP stdio endpoint cannot be used with new McpExtension(McpServerConfig...); "
                                + "use McpExtension.stdio(...) or StdioMcpClient instead");
            }
        }
        return snapshot;
    }

    /** Returns the stable extension name registered in {@code ExtensionRegistry}. */
    @Override
    public String name() {
        return ID;
    }

    /**
     * Returns {@link ResourceOwnership#OWNED} for config/factory-created extensions and
     * {@link ResourceOwnership#BORROWED} for externally injected clients.
     */
    @Override
    public ResourceOwnership ownership() {
        return ownership;
    }

    /**
     * Returns the current immutable versioned snapshot, lazily running initial discovery on first
     * access unless already closed.
     */
    @Override
    public ExtensionSnapshot snapshot() {
        ensureStarted();
        return snapshotRef.get();
    }

    /**
     * Registers a listener invoked after a refresh publishes an updated {@link ExtensionSnapshot}.
     *
     * <p>Callbacks run outside {@code refreshLock} so registries can read {@link #snapshot()}
     * without introducing lock-order deadlocks.
     */
    @Override
    public AutoCloseable onSnapshotChanged(Runnable listener) {
        Objects.requireNonNull(listener, "listener");
        snapshotChangedListeners.add(listener);
        return () -> snapshotChangedListeners.remove(listener);
    }

    /** Returns healthy discovered tools from the current atomic snapshot. */
    public List<AgentTool> tools() {
        return snapshot().tools();
    }

    /** Returns the current monotonically increasing snapshot version without forcing discovery. */
    public long version() {
        return snapshotRef.get().version();
    }

    /** Returns the latest per-server immutable catalog snapshots without blocking. */
    public Map<String, McpCatalogSnapshot> catalogSnapshots() {
        return catalogSnapshotsRef.get();
    }

    /** Returns the latest immutable catalog snapshot for {@code serverId}, if present. */
    public Optional<McpCatalogSnapshot> catalogSnapshot(String serverId) {
        if (serverId == null || serverId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(catalogSnapshotsRef.get().get(serverId));
    }

    /** Returns per-server health snapshots, lazily starting discovery on first monitoring access. */
    public List<McpServerStatus> statuses() {
        ensureStarted();
        return List.copyOf(statuses);
    }

    /**
     * Returns the sum of live cached HTTP sessions across all active
     * {@link StreamableHttpMcpClient} bindings.
     */
    public int activeSessionCount() {
        if (closed) {
            return 0;
        }
        int total = 0;
        for (ServerBinding binding : bindings) {
            if (binding.client() instanceof StreamableHttpMcpClient httpClient) {
                total += httpClient.activeSessionCount();
            }
        }
        return total;
    }

    /** Starts discovery once; subsequent calls return the current snapshot without duplicate handshakes. */
    public List<McpServerStatus> start() {
        synchronized (refreshLock) {
            if (!started) {
                refresh(CancellationToken.none());
            }
            return List.copyOf(statuses);
        }
    }

    /** Refreshes every server independently and atomically bumps the published snapshot version. */
    public List<McpServerStatus> refresh() {
        return refresh(CancellationToken.none());
    }

    /** Refreshes every server with explicit cooperative cancellation and failure isolation. */
    public List<McpServerStatus> refresh(CancellationToken cancellation) {
        Objects.requireNonNull(cancellation, "cancellation");
        final List<McpServerStatus> publishedStatuses;
        synchronized (refreshLock) {
            ensureOpen();
            cancellation.throwIfCancelled();
            ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
            List<DiscoveryTask> tasks = new ArrayList<>(bindings.size());
            try {
                for (ServerBinding binding : bindings) {
                    tasks.add(submitDiscovery(executor, binding, cancellation));
                }
                List<AgentTool> discoveredTools = new ArrayList<>();
                List<McpServerStatus> discoveredStatuses = new ArrayList<>(bindings.size());
                Map<String, McpCatalogSnapshot> serverCatalogs = new LinkedHashMap<>(bindings.size());
                Set<String> toolNames = new HashSet<>();
                long nextVersion = versionCounter.incrementAndGet();
                Instant refreshedAt = Instant.now();
                for (DiscoveryTask task : tasks) {
                    Discovery discovery = awaitDiscovery(task, cancellation);
                    ServerBinding binding = task.binding();
                    String serverId = binding.config().id();
                    discoveredStatuses.add(discovery.status());
                    if (!discovery.status().available()) {
                        serverCatalogs.put(
                                serverId,
                                new McpCatalogSnapshot(serverId, nextVersion, List.of(), refreshedAt));
                        continue;
                    }
                    serverCatalogs.put(
                            serverId,
                            new McpCatalogSnapshot(
                                    serverId, nextVersion, discovery.descriptors(), refreshedAt));
                    for (AgentTool tool : discovery.tools()) {
                        String name = tool.definition().name();
                        if (!toolNames.add(name)) {
                            LOGGER.warn(
                                    "Skipping duplicate MCP tool name '{}' from server {}",
                                    name,
                                    serverId);
                            continue;
                        }
                        discoveredTools.add(tool);
                    }
                }
                publishedStatuses = List.copyOf(discoveredStatuses);
                statuses = publishedStatuses;
                catalogSnapshotsRef.set(Collections.unmodifiableMap(serverCatalogs));
                snapshotRef.set(new ExtensionSnapshot(ID, nextVersion, discoveredTools, List.of()));
                started = true;
            } finally {
                for (DiscoveryTask task : tasks) {
                    if (!task.future().isDone()) {
                        task.cancel();
                    }
                    task.close();
                }
                executor.shutdownNow();
            }
        }
        // Notify outside refreshLock so listeners can safely read snapshot() without deadlock.
        notifySnapshotChanged();
        return publishedStatuses;
    }

    /**
     * Detaches push listeners, stops any coalesced refresh worker, and closes clients only when
     * {@link #ownership()} is {@link ResourceOwnership#OWNED}.
     */
    @Override
    public void close() {
        Thread workerToInterrupt;
        synchronized (refreshLock) {
            if (closed) {
                return;
            }
            closed = true;
            refreshPending.set(false);
            workerToInterrupt = refreshWorker;
            long closedVersion = versionCounter.incrementAndGet();
            snapshotRef.set(new ExtensionSnapshot(ID, closedVersion, List.of(), List.of()));
            catalogSnapshotsRef.set(Map.of());
            for (AutoCloseable registration : listChangedRegistrations) {
                closeRegistration(registration);
            }
            snapshotChangedListeners.clear();
            if (ownership == ResourceOwnership.OWNED) {
                for (ServerBinding binding : bindings) {
                    if (binding.client() == null) {
                        continue;
                    }
                    try {
                        binding.client().close();
                    } catch (Exception error) {
                        LOGGER.warn("Failed to close MCP client for server {}", binding.config().id(), error);
                    }
                }
            }
        }
        if (workerToInterrupt != null) {
            workerToInterrupt.interrupt();
        }
    }

    /** Notifies snapshot-change subscribers without letting one failing listener block others. */
    private void notifySnapshotChanged() {
        if (closed) {
            return;
        }
        for (Runnable listener : snapshotChangedListeners) {
            try {
                listener.run();
            } catch (RuntimeException error) {
                LOGGER.warn("MCP snapshot change listener failed: {}", safeMessage(error));
            }
        }
    }

    /** Coalesces rapid {@code notifications/tools/list_changed} bursts into minimal refreshes. */
    private void scheduleCoalescedRefresh() {
        if (closed) {
            return;
        }
        refreshPending.set(true);
        if (!refreshScheduled.compareAndSet(false, true)) {
            return;
        }
        refreshWorker = Thread.ofVirtual()
                .name("ja-mcp-refresh")
                .start(this::drainPendingRefreshes);
    }

    /** Loops until no trailing notification arrived while the previous refresh was running. */
    private void drainPendingRefreshes() {
        try {
            while (!closed) {
                if (!refreshCoalesceDelay.isZero()) {
                    try {
                        Thread.sleep(refreshCoalesceDelay.toMillis());
                    } catch (InterruptedException error) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
                if (closed || !refreshPending.getAndSet(false)) {
                    break;
                }
                try {
                    refresh(CancellationToken.none());
                } catch (RuntimeException error) {
                    if (!closed) {
                        LOGGER.warn("Coalesced MCP refresh failed: {}", safeMessage(error));
                    }
                }
            }
        } finally {
            refreshWorker = null;
            refreshScheduled.set(false);
            if (!closed && refreshPending.get() && refreshScheduled.compareAndSet(false, true)) {
                refreshWorker = Thread.ofVirtual()
                        .name("ja-mcp-refresh")
                        .start(this::drainPendingRefreshes);
            }
        }
    }

    /** Starts one independent discovery and links its child token without sharing timeout state. */
    private DiscoveryTask submitDiscovery(
            ExecutorService executor, ServerBinding binding, CancellationToken cancellation) {
        CancellationTokenSource child = new CancellationTokenSource();
        AutoCloseable registration = cancellation.onCancel(() -> child.cancel(cancellation.reason()));
        try {
            Future<Discovery> future = executor.submit(() -> discover(binding, child));
            return new DiscoveryTask(binding, future, child, registration);
        } catch (RuntimeException error) {
            closeRegistration(registration);
            child.close();
            throw error;
        }
    }

    /** Waits for one discovery with a two-operation bound and converts only that server's timeout to a status. */
    private Discovery awaitDiscovery(DiscoveryTask task, CancellationToken cancellation) {
        try {
            return task.future().get(
                    discoveryTimeoutNanos(task.binding().config().timeout()), TimeUnit.NANOSECONDS);
        } catch (TimeoutException error) {
            task.cancel();
            return failed(
                    task.binding(),
                    "MCP discovery timed out after " + task.binding().config().timeout(),
                    error);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw JaException.cancelled("MCP discovery was interrupted", error);
        } catch (ExecutionException error) {
            if (cancellation.isCancelled()) {
                cancellation.throwIfCancelled();
            }
            Throwable cause = unwrap(error);
            if (cause instanceof JaException jaException
                    && jaException.errorCode() == JaErrorCode.CANCELLED) {
                throw jaException;
            }
            return failed(task.binding(), safeMessage(cause), cause);
        } catch (CancellationException error) {
            if (cancellation.isCancelled()) {
                cancellation.throwIfCancelled();
            }
            return failed(task.binding(), "MCP discovery was cancelled", error);
        }
    }

    /** Allows initialize plus listTools to each consume the configured operation timeout. */
    private static long discoveryTimeoutNanos(Duration timeout) {
        final long nanos;
        try {
            nanos = timeout.toNanos();
        } catch (ArithmeticException error) {
            return Long.MAX_VALUE;
        }
        return nanos > Long.MAX_VALUE / 2L ? Long.MAX_VALUE : Math.max(1L, nanos * 2L);
    }

    /** Discovers one server and converts its ordinary failure into a local diagnostic result. */
    private Discovery discover(ServerBinding binding, CancellationToken cancellation) {
        if (binding.factoryError() != null) {
            return failed(binding, binding.factoryError(), null);
        }
        try {
            cancellation.throwIfCancelled();
            binding.client().initialize(cancellation);
            List<McpToolDescriptor> descriptors = binding.client().listTools(cancellation);
            List<AgentTool> adapters = new ArrayList<>(descriptors.size());
            for (McpToolDescriptor descriptor : descriptors) {
                adapters.add(new McpToolAdapter(
                        binding.config(), descriptor, binding.client(), traceBridge));
            }
            McpServerStatus status = new McpServerStatus(
                    binding.config().id(),
                    binding.config().endpoint(),
                    true,
                    descriptors.size(),
                    null,
                    Instant.now());
            return new Discovery(descriptors, adapters, status);
        } catch (RuntimeException error) {
            if (cancellation.isCancelled()) {
                cancellation.throwIfCancelled();
            }
            if (error instanceof JaException jaException
                    && jaException.errorCode() == JaErrorCode.CANCELLED) {
                throw jaException;
            }
            return failed(binding, safeMessage(error), error);
        }
    }

    /** Creates a failed discovery result and emits only a bounded server-scoped diagnostic. */
    private Discovery failed(ServerBinding binding, String message, Throwable error) {
        String raw = message == null || message.isBlank() ? "MCP server unavailable" : message;
        String diagnostic = SensitiveDataSanitizer.sanitizeDiagnostic(raw, MAX_ERROR_CHARS);
        if (error == null) {
            LOGGER.warn("MCP server {} is unavailable: {}", binding.config().id(), diagnostic);
        } else {
            // Avoid logging the raw throwable message because injected clients may echo credentials.
            LOGGER.warn(
                    "MCP server {} is unavailable: {} ({})",
                    binding.config().id(),
                    diagnostic,
                    error.getClass().getSimpleName());
        }
        return new Discovery(
                List.of(),
                List.of(),
                new McpServerStatus(
                        binding.config().id(),
                        binding.config().endpoint(),
                        false,
                        0,
                        diagnostic,
                        Instant.now()));
    }

    /** Starts lazy discovery unless the extension has already been closed. */
    private void ensureStarted() {
        if (closed) {
            return;
        }
        if (!started) {
            start();
        }
    }

    /** Rejects explicit refreshes after closure while allowing harmless snapshot reads. */
    private void ensureOpen() {
        if (closed) {
            throw JaException.invalidArgument("MCP extension is closed");
        }
    }

    /** Unwraps worker wrappers while retaining the original discovery failure. */
    private static Throwable unwrap(Throwable error) {
        Throwable current = error;
        while ((current instanceof CompletionException || current instanceof ExecutionException)
                && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    /** Returns a bounded diagnostic while avoiding configuration headers and call arguments. */
    private static String safeMessage(Throwable error) {
        Throwable current = unwrap(error);
        String message = current.getMessage();
        if (message == null || message.isBlank()) {
            return current.getClass().getSimpleName();
        }
        return SensitiveDataSanitizer.sanitizeDiagnostic(message, MAX_ERROR_CHARS);
    }

    /** Removes a cancellation or notification registration without masking the primary outcome. */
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

    /** Mutable cancellation and wait state for one in-flight server discovery. */
    private record DiscoveryTask(
            ServerBinding binding,
            Future<Discovery> future,
            CancellationTokenSource cancellation,
            AutoCloseable registration)
            implements AutoCloseable {
        /** Rejects incomplete task state before it can be waited on or cancelled. */
        private DiscoveryTask {
            Objects.requireNonNull(binding, "binding");
            Objects.requireNonNull(future, "future");
            Objects.requireNonNull(cancellation, "cancellation");
            Objects.requireNonNull(registration, "registration");
        }

        /** Cancels only this server's worker and propagates cancellation into its client calls. */
        private void cancel() {
            cancellation.cancel("MCP discovery cancelled");
            future.cancel(true);
        }

        /** Removes the parent callback while leaving an already completed child result untouched. */
        @Override
        public void close() {
            closeRegistration(registration);
        }
    }

    /** Immutable client/configuration pair with a possible factory diagnostic. */
    private record ServerBinding(McpServerConfig config, McpClient client, String factoryError) {
        /** Rejects an incomplete binding before it can enter the extension lifecycle. */
        private ServerBinding {
            Objects.requireNonNull(config, "config");
        }
    }

    /** Successful or failed discovery outcome confined to one server. */
    private record Discovery(
            List<McpToolDescriptor> descriptors,
            List<AgentTool> tools,
            McpServerStatus status) {
        /** Takes defensive snapshots of the discovered descriptor and adapter lists. */
        private Discovery {
            descriptors = List.copyOf(descriptors);
            tools = List.copyOf(tools);
            Objects.requireNonNull(status, "status");
        }
    }
}
