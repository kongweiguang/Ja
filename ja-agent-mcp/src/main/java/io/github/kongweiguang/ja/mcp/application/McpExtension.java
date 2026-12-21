/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.mcp.application;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.error.SensitiveDataSanitizer;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationTokenSource;
import io.github.kongweiguang.ja.agent.domain.extension.AgentExtension;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.mcp.domain.McpClient;
import io.github.kongweiguang.ja.mcp.domain.McpServerConfig;
import io.github.kongweiguang.ja.mcp.domain.McpServerStatus;
import io.github.kongweiguang.ja.mcp.domain.McpToolDescriptor;
import io.github.kongweiguang.ja.mcp.infrastructure.StreamableHttpMcpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * OCP extension which discovers and contributes tools from any number of optional MCP servers.
 *
 * <p>Discovery is lazy on first use and can be explicitly refreshed. Each server is isolated by a
 * separate client and a separate diagnostic snapshot; a failed server never prevents healthy servers
 * from contributing their tools.
 *
 * @author kongweiguang
 */
public final class McpExtension implements AgentExtension, AutoCloseable {
    /** Stable extension identity used by the core composition builder. */
    public static final String ID = "mcp";

    private static final Logger LOGGER = LoggerFactory.getLogger(McpExtension.class);
    private static final int MAX_ERROR_CHARS = 256;

    private final List<ServerBinding> bindings;
    private final Object refreshLock = new Object();

    private volatile List<AgentTool> tools = List.of();
    private volatile List<McpServerStatus> statuses = List.of();
    private volatile boolean started;
    private volatile boolean closed;

    /** Creates an extension using one owned Streamable HTTP client per configuration. */
    public McpExtension(McpServerConfig... configs) {
        this(List.of(configs));
    }

    /** Creates an extension using the default Streamable HTTP client factory. */
    public McpExtension(List<McpServerConfig> configs) {
        this(configs, StreamableHttpMcpClient::new);
    }

    /** Creates an extension with one explicitly supplied client for one configuration. */
    public McpExtension(McpServerConfig config, McpClient client) {
        this(List.of(config), ignored -> client);
    }

    /**
     * Creates an extension with an open client factory for transport substitution and testing.
     *
     * @param configs ordered server configurations
     * @param clientFactory factory invoked independently for each server
     */
    public McpExtension(
            List<McpServerConfig> configs,
            Function<McpServerConfig, ? extends McpClient> clientFactory) {
        Objects.requireNonNull(configs, "configs");
        Objects.requireNonNull(clientFactory, "clientFactory");
        List<McpServerConfig> snapshot = List.copyOf(configs);
        Set<String> ids = new HashSet<>();
        for (McpServerConfig config : snapshot) {
            if (!ids.add(config.id())) {
                throw JaException.invalidArgument("Duplicate MCP server id: " + config.id());
            }
        }
        List<ServerBinding> created = new ArrayList<>(snapshot.size());
        for (McpServerConfig config : snapshot) {
            McpClient client = null;
            String factoryError = null;
            try {
                client = clientFactory.apply(config);
                if (client == null) {
                    factoryError = "MCP client factory returned null";
                }
            } catch (RuntimeException error) {
                factoryError = safeMessage(error);
                LOGGER.warn("Could not create MCP client for server {}", config.id(), error);
            }
            created.add(new ServerBinding(config, client, factoryError));
        }
        bindings = List.copyOf(created);
    }

    /** Returns the stable extension identity. */
    @Override
    public String id() {
        return ID;
    }

    /** Returns healthy discovered tools, lazily starting discovery when the runtime first composes them. */
    @Override
    public List<AgentTool> tools() {
        ensureStarted();
        return List.copyOf(tools);
    }

    /** Returns per-server health snapshots, lazily starting discovery on first monitoring access. */
    public List<McpServerStatus> statuses() {
        ensureStarted();
        return List.copyOf(statuses);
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

    /** Refreshes every server independently and publishes one immutable tool/status snapshot. */
    public List<McpServerStatus> refresh() {
        return refresh(CancellationToken.none());
    }

    /** Refreshes every server with explicit cooperative cancellation and failure isolation. */
    public List<McpServerStatus> refresh(CancellationToken cancellation) {
        Objects.requireNonNull(cancellation, "cancellation");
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
                Set<String> toolNames = new HashSet<>();
                for (DiscoveryTask task : tasks) {
                    Discovery discovery = awaitDiscovery(task, cancellation);
                    ServerBinding binding = task.binding();
                    discoveredStatuses.add(discovery.status());
                    if (!discovery.status().available()) {
                        continue;
                    }
                    for (AgentTool tool : discovery.tools()) {
                        String name = tool.definition().name();
                        if (!toolNames.add(name)) {
                            LOGGER.warn(
                                    "Skipping duplicate MCP tool name '{}' from server {}",
                                    name,
                                    binding.config().id());
                            continue;
                        }
                        discoveredTools.add(tool);
                    }
                }
                tools = List.copyOf(discoveredTools);
                statuses = List.copyOf(discoveredStatuses);
                started = true;
                return List.copyOf(statuses);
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
    }

    /** Starts one independent discovery and links its child token to the caller without sharing timeout state. */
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
            return task.future().get(discoveryTimeoutNanos(task.binding().config().timeout()), TimeUnit.NANOSECONDS);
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
        return nanos > Long.MAX_VALUE / 2 ? Long.MAX_VALUE : Math.max(1L, nanos * 2);
    }

    /** Closes every created client without allowing one close failure to prevent the remaining cleanup. */
    @Override
    public void close() {
        synchronized (refreshLock) {
            if (closed) {
                return;
            }
            closed = true;
            tools = List.of();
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
                adapters.add(new McpToolAdapter(binding.config(), descriptor, binding.client()));
            }
            McpServerStatus status = new McpServerStatus(
                    binding.config().id(),
                    binding.config().endpoint(),
                    true,
                    descriptors.size(),
                    null,
                    Instant.now());
            return new Discovery(adapters, status);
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

    /** Removes a parent cancellation registration without masking the discovery result. */
    private static void closeRegistration(AutoCloseable registration) {
        try {
            registration.close();
        } catch (Exception error) {
            LOGGER.warn("Failed to close MCP discovery cancellation registration", error);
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
    private record Discovery(List<AgentTool> tools, McpServerStatus status) {
        /** Takes defensive snapshots of the discovered adapter list. */
        private Discovery {
            tools = List.copyOf(tools);
            Objects.requireNonNull(status, "status");
        }
    }
}
