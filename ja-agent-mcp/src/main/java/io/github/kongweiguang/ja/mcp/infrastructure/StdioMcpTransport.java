/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.mcp.infrastructure;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.error.SensitiveDataSanitizer;
import io.github.kongweiguang.ja.ai.domain.json.JsonCodec;
import io.github.kongweiguang.ja.ai.domain.json.JsonNull;
import io.github.kongweiguang.ja.ai.domain.json.JsonNumber;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.infrastructure.json.JacksonJsonCodec;
import io.github.kongweiguang.ja.mcp.domain.McpRequestContext;
import io.github.kongweiguang.ja.mcp.domain.McpServerConfig;
import io.github.kongweiguang.ja.mcp.domain.McpTransport;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Local subprocess {@link McpTransport} speaking line-delimited JSON-RPC 2.0 over stdin/stdout.
 *
 * <p>Commands are executed directly via {@link ProcessBuilder} without invoking a shell. Stderr
 * output is continuously drained into a bounded, sanitized ring buffer so verbose or sensitive
 * child diagnostics can neither deadlock the pipe nor leak secrets into error messages.
 *
 * @author kongweiguang
 */
public final class StdioMcpTransport implements McpTransport {
    private static final Logger LOGGER = LoggerFactory.getLogger(StdioMcpTransport.class);
    private static final int DEFAULT_MAX_STDERR_LINES = 64;
    private static final int DEFAULT_MAX_STDERR_BYTES = 16 * 1024;
    private static final int MAX_DIAGNOSTIC_LINE_CHARS = 512;
    private static final int MAX_ERROR_CHARS = 256;
    private static final long DESTROY_GRACE_MILLIS = 500L;

    private final String serverId;
    private final List<String> command;
    private final Map<String, String> environment;
    private final Path workingDirectory;
    private final Duration timeout;
    private final JsonCodec codec;
    private final int maxStderrLines;
    private final int maxStderrBytes;

    private final Object lifecycleLock = new Object();
    private final Object writeLock = new Object();
    private final Object stderrLock = new Object();
    private final Deque<String> stderrBuffer = new ArrayDeque<>();
    private final ConcurrentHashMap<Long, CompletableFuture<JsonObject>> pendingRequests =
            new ConcurrentHashMap<>();
    private final List<Runnable> listChangedListeners = new CopyOnWriteArrayList<>();
    private final AtomicBoolean closed = new AtomicBoolean();

    private int stderrBytes;
    private volatile Process process;
    private volatile BufferedWriter stdin;
    private volatile Thread stdoutThread;
    private volatile Thread stderrThread;

    /**
     * Creates a stdio transport with default timeout, codec, and bounded stderr ring buffer.
     *
     * @param serverId logical MCP server identifier for diagnostics
     * @param command explicit executable and arguments passed directly to {@link ProcessBuilder}
     */
    public StdioMcpTransport(String serverId, List<String> command) {
        this(
                serverId,
                command,
                Map.of(),
                null,
                McpServerConfig.DEFAULT_TIMEOUT,
                new JacksonJsonCodec());
    }

    /**
     * Creates a stdio transport with explicit command, environment, working directory, and timeout.
     *
     * @param serverId logical MCP server identifier for diagnostics
     * @param command explicit executable and arguments passed directly to {@link ProcessBuilder}
     * @param environment additional environment variables merged into the subprocess environment
     * @param workingDirectory optional working directory for the subprocess
     * @param timeout maximum duration to wait for one JSON-RPC response
     */
    public StdioMcpTransport(
            String serverId,
            List<String> command,
            Map<String, String> environment,
            Path workingDirectory,
            Duration timeout) {
        this(serverId, command, environment, workingDirectory, timeout, new JacksonJsonCodec());
    }

    /**
     * Creates a stdio transport with explicit ports and bounded stderr retention.
     *
     * @param serverId logical MCP server identifier for diagnostics
     * @param command explicit executable and arguments passed directly to {@link ProcessBuilder}
     * @param environment additional environment variables merged into the subprocess environment
     * @param workingDirectory optional working directory for the subprocess
     * @param timeout maximum duration to wait for one JSON-RPC response
     * @param codec shared JSON codec used to serialize and parse line-delimited messages
     */
    public StdioMcpTransport(
            String serverId,
            List<String> command,
            Map<String, String> environment,
            Path workingDirectory,
            Duration timeout,
            JsonCodec codec) {
        this(
                serverId,
                command,
                environment,
                workingDirectory,
                timeout,
                codec,
                DEFAULT_MAX_STDERR_LINES,
                DEFAULT_MAX_STDERR_BYTES);
    }

    /**
     * Full constructor permitting bounded stderr buffer tuning for diagnostics and tests.
     *
     * @param serverId logical MCP server identifier
     * @param command explicit executable and arguments
     * @param environment additional environment variables
     * @param workingDirectory optional working directory
     * @param timeout positive per-request timeout
     * @param codec JSON codec
     * @param maxStderrLines maximum retained stderr lines
     * @param maxStderrBytes maximum retained UTF-8 stderr bytes
     */
    public StdioMcpTransport(
            String serverId,
            List<String> command,
            Map<String, String> environment,
            Path workingDirectory,
            Duration timeout,
            JsonCodec codec,
            int maxStderrLines,
            int maxStderrBytes) {
        Objects.requireNonNull(serverId, "serverId");
        if (serverId.isBlank()) {
            throw JaException.invalidArgument("MCP stdio serverId cannot be blank");
        }
        Objects.requireNonNull(command, "command");
        if (command.isEmpty()) {
            throw JaException.invalidArgument("MCP stdio command cannot be empty");
        }
        List<String> commandCopy = List.copyOf(command);
        if (commandCopy.getFirst().isBlank()) {
            throw JaException.invalidArgument("MCP stdio executable cannot be blank");
        }
        Objects.requireNonNull(environment, "environment");
        LinkedHashMap<String, String> envCopy = new LinkedHashMap<>(environment.size());
        environment.forEach((key, value) -> envCopy.put(
                Objects.requireNonNull(key, "environment key"),
                Objects.requireNonNull(value, "environment value")));
        Objects.requireNonNull(timeout, "timeout");
        if (timeout.isNegative() || timeout.isZero()) {
            throw JaException.invalidArgument("MCP stdio timeout must be positive");
        }
        if (maxStderrLines <= 0 || maxStderrBytes <= 0) {
            throw JaException.invalidArgument("MCP stdio stderr bounds must be positive");
        }
        this.serverId = serverId;
        this.command = commandCopy;
        this.environment = Collections.unmodifiableMap(envCopy);
        this.workingDirectory = workingDirectory;
        this.timeout = timeout;
        this.codec = Objects.requireNonNull(codec, "codec");
        this.maxStderrLines = maxStderrLines;
        this.maxStderrBytes = maxStderrBytes;
    }

    /** Returns {@code true} when the subprocess has been launched and is still alive. */
    public boolean isAlive() {
        Process current = process;
        return current != null && current.isAlive();
    }

    /** Returns an immutable snapshot of sanitized stderr lines retained in the ring buffer. */
    public List<String> stderrDiagnostics() {
        synchronized (stderrLock) {
            return List.copyOf(stderrBuffer);
        }
    }

    /** Sends one JSON-RPC request over stdin and waits up to {@code timeout} for its stdout response. */
    @Override
    public JsonObject sendRequest(
            JsonObject request,
            Map<String, String> headers,
            McpRequestContext context,
            CancellationToken cancellation) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(cancellation, "cancellation");
        ensureOpen();
        cancellation.throwIfCancelled();
        long requestId = extractRequestId(request);
        ensureStarted();

        CompletableFuture<JsonObject> future = new CompletableFuture<>();
        if (pendingRequests.putIfAbsent(requestId, future) != null) {
            throw JaException.invalidArgument("Duplicate in-flight MCP stdio request id: " + requestId);
        }
        AutoCloseable registration = cancellation.onCancel(() ->
                future.completeExceptionally(JaException.cancelled(cancellation.reason())));
        try {
            cancellation.throwIfCancelled();
            writeLine(codec.toJson(request));
            return future.get(timeoutNanos(timeout), TimeUnit.NANOSECONDS);
        } catch (TimeoutException error) {
            throw JaException.networkTimeout(
                    withStderr("MCP stdio request timed out after " + timeout), error);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw JaException.cancelled("MCP stdio request was interrupted", error);
        } catch (CancellationException error) {
            String reason = cancellation.reason();
            throw JaException.cancelled(
                    reason == null ? "MCP stdio request was cancelled" : reason, error);
        } catch (ExecutionException error) {
            Throwable cause = error.getCause();
            if (cause instanceof JaException jaException) {
                throw jaException;
            }
            throw JaException.providerError(
                    withStderr("MCP stdio transport failed: " + safeMessage(cause)),
                    true,
                    null,
                    cause);
        } finally {
            pendingRequests.remove(requestId, future);
            closeQuietly(registration);
        }
    }

    /** Sends one JSON-RPC notification line over stdin without waiting for a response. */
    @Override
    public void sendNotification(
            JsonObject notification,
            Map<String, String> headers,
            McpRequestContext context,
            CancellationToken cancellation) {
        Objects.requireNonNull(notification, "notification");
        Objects.requireNonNull(cancellation, "cancellation");
        ensureOpen();
        cancellation.throwIfCancelled();
        ensureStarted();
        writeLine(codec.toJson(notification));
    }

    /** Registers a listener invoked when stdout emits {@code notifications/tools/list_changed}. */
    @Override
    public AutoCloseable onToolsListChanged(Runnable listener) {
        Objects.requireNonNull(listener, "listener");
        listChangedListeners.add(listener);
        return () -> listChangedListeners.remove(listener);
    }

    /** Cancels pending requests, closes pipes, and cleanly destroys the subprocess tree. */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        failAllPending(JaException.cancelled("MCP stdio transport closed"));
        Process current;
        BufferedWriter writer;
        Thread outThread;
        Thread errThread;
        synchronized (lifecycleLock) {
            current = process;
            writer = stdin;
            outThread = stdoutThread;
            errThread = stderrThread;
            process = null;
            stdin = null;
            stdoutThread = null;
            stderrThread = null;
        }
        closeQuietly(writer);
        if (current != null) {
            destroyProcess(current);
        }
        joinQuietly(outThread);
        joinQuietly(errThread);
        listChangedListeners.clear();
    }

    /** Launches the subprocess and starts virtual-thread stdout/stderr pumps on first use. */
    private void ensureStarted() {
        Process current = process;
        if (current != null && current.isAlive()) {
            return;
        }
        synchronized (lifecycleLock) {
            ensureOpen();
            if (process != null && process.isAlive()) {
                return;
            }
            ProcessBuilder builder = new ProcessBuilder(command);
            if (!environment.isEmpty()) {
                builder.environment().putAll(environment);
            }
            if (workingDirectory != null) {
                builder.directory(workingDirectory.toFile());
            }
            final Process launched;
            try {
                launched = builder.start();
            } catch (IOException error) {
                throw JaException.providerError(
                        "Failed to start MCP stdio server '" + serverId + "': "
                                + safeMessage(error),
                        false,
                        null,
                        error);
            }
            process = launched;
            stdin = new BufferedWriter(
                    new OutputStreamWriter(launched.getOutputStream(), StandardCharsets.UTF_8));
            stderrThread = Thread.ofVirtual()
                    .name("ja-mcp-stdio-err-" + serverId)
                    .start(() -> readStderr(launched));
            stdoutThread = Thread.ofVirtual()
                    .name("ja-mcp-stdio-out-" + serverId)
                    .start(() -> readStdout(launched));
        }
    }

    /** Writes a single compact JSON line under lock so concurrent callers never interleave frames. */
    private void writeLine(String json) {
        synchronized (writeLock) {
            BufferedWriter writer = stdin;
            if (writer == null) {
                throw JaException.providerError(
                        withStderr("MCP stdio process stdin is closed"), true, null, null);
            }
            try {
                writer.write(json);
                writer.write('\n');
                writer.flush();
            } catch (IOException error) {
                throw JaException.providerError(
                        withStderr("Failed writing to MCP stdio server '" + serverId + "': "
                                + safeMessage(error)),
                        true,
                        null,
                        error);
            }
        }
    }

    /** Reads line-delimited JSON-RPC responses and notifications until EOF or process exit. */
    private void readStdout(Process target) {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(target.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                handleStdoutLine(line);
            }
        } catch (IOException error) {
            if (!closed.get()) {
                LOGGER.warn("MCP stdio stdout failed for server {}: {}", serverId, safeMessage(error));
            }
        } finally {
            if (!closed.get()) {
                failAllPending(JaException.providerError(
                        withStderr("MCP stdio server '" + serverId + "' exited unexpectedly"),
                        true,
                        null,
                        null));
            }
        }
    }

    /** Dispatches one stdout JSON-RPC message to its waiting request or notification listener. */
    private void handleStdoutLine(String line) {
        final JsonValue parsed;
        try {
            parsed = codec.parse(line);
        } catch (RuntimeException error) {
            LOGGER.warn("Ignoring malformed MCP stdio JSON line from server {}: {}",
                    serverId, safeMessage(error));
            return;
        }
        if (!(parsed instanceof JsonObject object)) {
            return;
        }
        boolean hasResult = object.containsKey("result");
        boolean hasError = object.containsKey("error");
        if (hasResult || hasError) {
            Long id = optionalId(object.get("id"));
            if (id != null) {
                CompletableFuture<JsonObject> waiter = pendingRequests.remove(id);
                if (waiter != null) {
                    waiter.complete(object);
                }
            }
            return;
        }
        if (McpResponseDecoder.containsToolsListChanged(object)) {
            dispatchListChanged();
        }
    }

    /** Drains stderr continuously into the bounded, sanitized ring buffer. */
    private void readStderr(Process target) {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(target.getErrorStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                recordStderrLine(line);
            }
        } catch (IOException error) {
            if (!closed.get()) {
                LOGGER.warn("MCP stdio stderr read stopped for server {}: {}",
                        serverId, safeMessage(error));
            }
        }
    }

    /** Sanitizes and appends one stderr line while enforcing both line-count and byte limits. */
    private void recordStderrLine(String rawLine) {
        String sanitized = SensitiveDataSanitizer.sanitizeDiagnostic(rawLine, MAX_DIAGNOSTIC_LINE_CHARS);
        int lineBytes = sanitized.getBytes(StandardCharsets.UTF_8).length;
        synchronized (stderrLock) {
            while (!stderrBuffer.isEmpty()
                    && (stderrBuffer.size() >= maxStderrLines
                            || stderrBytes + lineBytes > maxStderrBytes)) {
                String removed = stderrBuffer.removeFirst();
                stderrBytes -= removed.getBytes(StandardCharsets.UTF_8).length;
            }
            if (lineBytes <= maxStderrBytes) {
                stderrBuffer.addLast(sanitized);
                stderrBytes += lineBytes;
            }
        }
    }

    /** Invokes registered {@code list_changed} callbacks without letting one error stop others. */
    private void dispatchListChanged() {
        for (Runnable listener : listChangedListeners) {
            try {
                listener.run();
            } catch (RuntimeException error) {
                LOGGER.warn("MCP stdio list_changed listener failed for server {}: {}",
                        serverId, safeMessage(error));
            }
        }
    }

    /** Fails every pending future when the subprocess exits or the transport closes. */
    private void failAllPending(JaException failure) {
        for (Map.Entry<Long, CompletableFuture<JsonObject>> entry : pendingRequests.entrySet()) {
            if (pendingRequests.remove(entry.getKey(), entry.getValue())) {
                entry.getValue().completeExceptionally(failure);
            }
        }
    }

    /** Terminates the subprocess and descendants gracefully, escalating to force kill if needed. */
    private void destroyProcess(Process target) {
        try {
            target.descendants().forEach(ProcessHandle::destroy);
            target.destroy();
            if (!target.waitFor(DESTROY_GRACE_MILLIS, TimeUnit.MILLISECONDS)) {
                target.descendants().forEach(ProcessHandle::destroyForcibly);
                target.destroyForcibly();
                target.waitFor(DESTROY_GRACE_MILLIS, TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            target.descendants().forEach(ProcessHandle::destroyForcibly);
            target.destroyForcibly();
        }
    }

    /** Appends a bounded sanitized stderr excerpt to transport diagnostics when available. */
    private String withStderr(String baseMessage) {
        List<String> lines = stderrDiagnostics();
        if (lines.isEmpty()) {
            return baseMessage;
        }
        String joined = String.join(" | ", lines);
        return baseMessage + "; stderr="
                + SensitiveDataSanitizer.sanitizeDiagnostic(joined, MAX_ERROR_CHARS);
    }

    /** Extracts a required numeric request identifier from a JSON-RPC request envelope. */
    private static long extractRequestId(JsonObject request) {
        Long id = optionalId(request.get("id"));
        if (id == null) {
            throw JaException.invalidArgument("MCP stdio request envelope requires a numeric id");
        }
        return id;
    }

    /** Parses a numeric or string-encoded integer JSON-RPC id, or returns {@code null}. */
    private static Long optionalId(JsonValue value) {
        if (value == null || value instanceof JsonNull) {
            return null;
        }
        try {
            if (value instanceof JsonNumber number) {
                return number.value().longValueExact();
            }
            if (value instanceof JsonString string) {
                return Long.valueOf(string.value());
            }
        } catch (ArithmeticException | NumberFormatException error) {
            return null;
        }
        return null;
    }

    /** Converts a duration to bounded positive nanoseconds. */
    private static long timeoutNanos(Duration duration) {
        try {
            return Math.max(1L, duration.toNanos());
        } catch (ArithmeticException error) {
            return Long.MAX_VALUE;
        }
    }

    /** Rejects operations after {@link #close()}. */
    private void ensureOpen() {
        if (closed.get()) {
            throw JaException.invalidArgument("MCP stdio transport is closed");
        }
    }

    /** Produces a bounded sanitized diagnostic message from any throwable. */
    private static String safeMessage(Throwable error) {
        if (error == null) {
            return "unknown error";
        }
        String message = error.getMessage();
        if (message == null || message.isBlank()) {
            return error.getClass().getSimpleName();
        }
        return SensitiveDataSanitizer.sanitizeDiagnostic(message, MAX_ERROR_CHARS);
    }

    /** Waits briefly for a pump thread to exit during shutdown. */
    private static void joinQuietly(Thread thread) {
        if (thread == null) {
            return;
        }
        try {
            thread.join(DESTROY_GRACE_MILLIS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
    }

    /** Releases a closeable resource without masking the caller's primary outcome. */
    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (Exception error) {
            LOGGER.debug("Ignoring close error in MCP stdio transport", error);
        }
    }
}
