/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.mcp.transport;

import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.error.SensitiveDataSanitizer;
import io.github.kongweiguang.ja.ai.json.JsonCodec;
import io.github.kongweiguang.ja.ai.json.JsonNull;
import io.github.kongweiguang.ja.ai.json.JsonNumber;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.json.JsonString;
import io.github.kongweiguang.ja.ai.json.JsonValue;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.stream.CancellationTokenSource;
import io.github.kongweiguang.ja.ai.json.JacksonJsonCodec;
import io.github.kongweiguang.ja.agent.mcp.McpRequestContext;
import io.github.kongweiguang.ja.agent.mcp.McpServerConfig;
import io.github.kongweiguang.ja.agent.mcp.McpTransport;
import java.io.BufferedInputStream;
import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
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
    /** Default hard cap on a single line-delimited stdout JSON-RPC frame (8 MiB). */
    public static final int DEFAULT_MAX_STDOUT_FRAME_BYTES = 8 * 1024 * 1024;
    /** Default hard cap on retained bytes per stderr line before truncation (64 KiB). */
    public static final int DEFAULT_MAX_STDERR_FRAME_BYTES = 64 * 1024;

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
    private final String fingerprintWorkingDirectory;
    private final Duration timeout;
    private final String environmentRevision;
    private final JsonCodec codec;
    private final McpResponseDecoder decoder;
    private final int maxStderrLines;
    private final int maxStderrBytes;
    private final int maxStdoutFrameBytes;
    private final int maxStderrFrameBytes;

    private final Object lifecycleLock = new Object();
    final ReentrantLock writeLock = new ReentrantLock(true);
    private final Object stderrLock = new Object();
    private final Deque<String> stderrBuffer = new ArrayDeque<>();
    private final List<Runnable> listChangedListeners = new CopyOnWriteArrayList<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicLong nextGenerationId = new AtomicLong(1L);
    private final AtomicLong requestIds = new AtomicLong(1L);

    private int stderrBytes;
    private volatile ProcessGeneration activeGeneration;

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
     * Creates a stdio transport with an optional environment revision for fingerprint drift detection.
     *
     * <p>The revision is preserved exactly, including an empty string; {@code null} is a distinct
     * absent marker. It is hashed into the fingerprint but never included in diagnostics.
     */
    public StdioMcpTransport(
            String serverId,
            List<String> command,
            Map<String, String> environment,
            Path workingDirectory,
            Duration timeout,
            String environmentRevision) {
        this(
                serverId,
                command,
                environment,
                workingDirectory,
                timeout,
                new JacksonJsonCodec(),
                environmentRevision);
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

    /** Creates a transport with an explicit codec and environment revision. */
    public StdioMcpTransport(
            String serverId,
            List<String> command,
            Map<String, String> environment,
            Path workingDirectory,
            Duration timeout,
            JsonCodec codec,
            String environmentRevision) {
        this(
                serverId,
                command,
                environment,
                workingDirectory,
                timeout,
                codec,
                DEFAULT_MAX_STDERR_LINES,
                DEFAULT_MAX_STDERR_BYTES,
                DEFAULT_MAX_STDOUT_FRAME_BYTES,
                DEFAULT_MAX_STDERR_FRAME_BYTES,
                environmentRevision);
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
        this(
                serverId,
                command,
                environment,
                workingDirectory,
                timeout,
                codec,
                maxStderrLines,
                maxStderrBytes,
                DEFAULT_MAX_STDOUT_FRAME_BYTES,
                DEFAULT_MAX_STDERR_FRAME_BYTES);
    }

    /**
     * Full constructor permitting bounded frame limits for stdout and stderr reading.
     *
     * @param serverId logical MCP server identifier
     * @param command explicit executable and arguments
     * @param environment additional environment variables
     * @param workingDirectory optional working directory
     * @param timeout positive per-request timeout
     * @param codec JSON codec
     * @param maxStderrLines maximum retained stderr lines
     * @param maxStderrBytes maximum retained UTF-8 stderr bytes
     * @param maxStdoutFrameBytes maximum allowed bytes per stdout JSON-RPC frame
     * @param maxStderrFrameBytes maximum buffered bytes per stderr diagnostic line
     */
    public StdioMcpTransport(
            String serverId,
            List<String> command,
            Map<String, String> environment,
            Path workingDirectory,
            Duration timeout,
            JsonCodec codec,
            int maxStderrLines,
            int maxStderrBytes,
            int maxStdoutFrameBytes,
            int maxStderrFrameBytes) {
        this(
                serverId,
                command,
                environment,
                workingDirectory,
                timeout,
                codec,
                maxStderrLines,
                maxStderrBytes,
                maxStdoutFrameBytes,
                maxStderrFrameBytes,
                null);
    }

    /**
     * Full constructor with bounded frames and an optional exact environment revision.
     *
     * <p>Existing constructors delegate here with a {@code null} revision. A non-null revision is
     * intentionally not trimmed so fingerprint behavior is deterministic and callers can distinguish
     * an explicitly empty revision from an absent one.
     */
    public StdioMcpTransport(
            String serverId,
            List<String> command,
            Map<String, String> environment,
            Path workingDirectory,
            Duration timeout,
            JsonCodec codec,
            int maxStderrLines,
            int maxStderrBytes,
            int maxStdoutFrameBytes,
            int maxStderrFrameBytes,
            String environmentRevision) {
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
        if (maxStdoutFrameBytes <= 0 || maxStderrFrameBytes <= 0) {
            throw JaException.invalidArgument("MCP stdio frame bounds must be positive");
        }
        this.serverId = serverId;
        this.command = commandCopy;
        this.environment = Collections.unmodifiableMap(envCopy);
        this.workingDirectory = workingDirectory;
        this.fingerprintWorkingDirectory = workingDirectory == null
                ? null
                : workingDirectory.toAbsolutePath().normalize().toString();
        this.timeout = timeout;
        this.environmentRevision = environmentRevision;
        this.codec = Objects.requireNonNull(codec, "codec");
        this.decoder = new McpResponseDecoder(this.codec);
        this.maxStderrLines = maxStderrLines;
        this.maxStderrBytes = maxStderrBytes;
        this.maxStdoutFrameBytes = maxStdoutFrameBytes;
        this.maxStderrFrameBytes = maxStderrFrameBytes;
    }

    /**
     * Returns a deterministic SHA-256 fingerprint of the non-secret stdio launch identity.
     *
     * <p>Argument and key lengths are UTF-8 byte lengths, preventing delimiter and argv-boundary
     * collisions. Environment values contribute only their own SHA-256 digests. PID, generation,
     * start time, and timeout are deliberately excluded so restarts and timeout tuning do not cause
     * false environment drift.
     */
    public String environmentFingerprint() {
        StringBuilder canonical = new StringBuilder();
        canonical.append("transport:");
        appendLengthPrefixed(canonical, "stdio");
        canonical.append("command-count:").append(command.size()).append('\n');
        for (String argument : command) {
            appendLengthPrefixed(canonical, argument);
        }
        if (fingerprintWorkingDirectory == null) {
            canonical.append("workdir:null\n");
        } else {
            canonical.append("workdir:");
            appendLengthPrefixed(canonical, fingerprintWorkingDirectory);
        }
        canonical.append("environment-count:").append(environment.size()).append('\n');
        for (Map.Entry<String, String> entry : new TreeMap<>(environment).entrySet()) {
            canonical.append("env-key:");
            appendLengthPrefixed(canonical, entry.getKey());
            canonical.append("env-value-sha256:")
                    .append(sha256Hex(entry.getValue()))
                    .append('\n');
        }
        if (environmentRevision == null) {
            canonical.append("revision:null\n");
        } else {
            canonical.append("revision:");
            appendLengthPrefixed(canonical, environmentRevision);
        }
        return sha256Hex(canonical.toString());
    }

    /** Appends one unambiguous UTF-8 length-prefixed fingerprint component. */
    private static void appendLengthPrefixed(StringBuilder target, String value) {
        int length = value.getBytes(StandardCharsets.UTF_8).length;
        target.append(length).append(':').append(value).append('\n');
    }

    /** Hashes one fingerprint component without exposing its plaintext in the resulting identity. */
    private static String sha256Hex(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) {
            throw JaException.internalError(
                    "SHA-256 is unavailable for MCP stdio environment fingerprint", error);
        }
    }

    /** Advances the generated-id sequence past a caller-supplied id when doing so is safe. */
    private void reserveRequestId(long requestId) {
        if (requestId < 0L) {
            return;
        }
        long minimum = requestId == Long.MAX_VALUE ? Long.MAX_VALUE : requestId + 1L;
        requestIds.accumulateAndGet(minimum, (current, candidate) -> Math.max(current, candidate));
    }

    /** Returns {@code true} when the active subprocess generation is valid and still alive. */
    public boolean isAlive() {
        ProcessGeneration current = activeGeneration;
        return current != null && !current.invalidated.get() && current.process.isAlive();
    }

    /** Returns an immutable snapshot of sanitized stderr lines retained in the ring buffer. */
    public List<String> stderrDiagnostics() {
        synchronized (stderrLock) {
            return List.copyOf(stderrBuffer);
        }
    }

    /** Sends one caller-supplied JSON-RPC request while retaining its original id and envelope. */
    @Override
    public JsonObject sendRequest(
            JsonObject request,
            Map<String, String> headers,
            McpRequestContext context,
            CancellationToken cancellation) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(cancellation, "cancellation");
        final long requestId;
        try {
            ensureOpen();
            cancellation.throwIfCancelled();
            requestId = extractRequestId(request);
        } catch (JaException error) {
            throw McpTransportException.notSent(error);
        }
        reserveRequestId(requestId);
        StdioSession session = acquireSession(cancellation);
        return session.sendRequest(request, requestId, cancellation);
    }

    /**
     * Executes one request on exactly the supplied generation and validates its correlated response.
     *
     * <p>This helper never starts a process. Transport errors already carrying a dispatch state are
     * propagated unchanged, which is essential for JSON-RPC response-received classification.
     */
    private JsonObject sendRequestOnGeneration(
            ProcessGeneration generation,
            JsonObject request,
            long requestId,
            CancellationToken cancellation) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(cancellation, "cancellation");
        try {
            ensureOpen();
            cancellation.throwIfCancelled();
            ensureGenerationActive(generation);
        } catch (JaException error) {
            throw McpTransportException.notSent(error);
        }

        long deadlineNanos = System.nanoTime() + timeoutNanos(timeout);
        AtomicReference<WriteState> writeState = new AtomicReference<>(WriteState.PENDING);
        CompletableFuture<JsonObject> future = new CompletableFuture<>();
        if (generation.pendingRequests.putIfAbsent(requestId, future) != null) {
            throw McpTransportException.notSent(
                    JaException.invalidArgument("Duplicate in-flight MCP stdio request id: " + requestId));
        }
        AutoCloseable registration = cancellation.onCancel(() -> future.completeExceptionally(
                JaException.cancelled(
                        cancellation.reason() == null
                                ? "MCP stdio request was cancelled"
                                : cancellation.reason())));
        try {
            cancellation.throwIfCancelled();
            writeLineBounded(generation, codec.toJson(request), deadlineNanos, cancellation, writeState);
            JsonObject rawResponse = future.get(remainingNanos(deadlineNanos), TimeUnit.NANOSECONDS);
            return decoder.decodeEnvelope(rawResponse, requestId);
        } catch (TimeoutException error) {
            throw wrapByDispatch(
                    JaException.networkTimeout(
                            withStderr("MCP stdio request timed out after " + timeout), error),
                    isDispatching(writeState));
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw wrapByDispatch(
                    JaException.cancelled("MCP stdio request was interrupted", error),
                    isDispatching(writeState));
        } catch (CancellationException error) {
            String reason = cancellation.reason();
            throw wrapByDispatch(
                    JaException.cancelled(
                            reason == null ? "MCP stdio request was cancelled" : reason, error),
                    isDispatching(writeState));
        } catch (ExecutionException error) {
            Throwable cause = error.getCause();
            if (cause instanceof McpTransportException transportError) {
                throw transportError;
            }
            if (cause instanceof JaException jaException) {
                throw wrapByDispatch(jaException, isDispatching(writeState));
            }
            throw wrapByDispatch(
                    JaException.providerError(
                            withStderr("MCP stdio transport failed: " + safeMessage(cause)),
                            true,
                            null,
                            cause),
                    isDispatching(writeState));
        } catch (McpTransportException error) {
            throw error;
        } catch (JaException error) {
            throw wrapByDispatch(error, isDispatching(writeState));
        } finally {
            generation.pendingRequests.remove(requestId, future);
            closeQuietly(registration);
        }
    }

    /** Sends one caller-supplied notification on the currently acquired generation only. */
    @Override
    public void sendNotification(
            JsonObject notification,
            Map<String, String> headers,
            McpRequestContext context,
            CancellationToken cancellation) {
        Objects.requireNonNull(notification, "notification");
        Objects.requireNonNull(cancellation, "cancellation");
        StdioSession session = acquireSession(cancellation);
        session.sendNotification(notification, cancellation);
    }

    /** Writes a notification to a pinned generation without any subprocess restart fallback. */
    private void sendNotificationOnGeneration(
            ProcessGeneration generation,
            JsonObject notification,
            CancellationToken cancellation) {
        Objects.requireNonNull(notification, "notification");
        Objects.requireNonNull(cancellation, "cancellation");
        try {
            ensureOpen();
            cancellation.throwIfCancelled();
            ensureGenerationActive(generation);
        } catch (JaException error) {
            throw McpTransportException.notSent(error);
        }
        long deadlineNanos = System.nanoTime() + timeoutNanos(timeout);
        writeLineBounded(
                generation,
                codec.toJson(notification),
                deadlineNanos,
                cancellation,
                new AtomicReference<>(WriteState.PENDING));
    }

    /** Returns the next transport-wide generated JSON-RPC request id. */
    long nextRequestId() {
        return requestIds.getAndIncrement();
    }

    /**
     * Acquires a session pinned to one live generation; this is the sole subprocess-start entry point.
     *
     * <p>Returning a new lightweight session for each caller avoids sharing caller cancellation or
     * handshake wait state while retaining the same underlying process and pending-request map.
     */
    StdioSession acquireSession(CancellationToken cancellation) {
        Objects.requireNonNull(cancellation, "cancellation");
        try {
            ensureOpen();
            cancellation.throwIfCancelled();
            return new StdioSession(ensureStarted());
        } catch (JaException error) {
            throw McpTransportException.notSent(error);
        }
    }

    /** Registers a listener invoked when stdout emits {@code notifications/tools/list_changed}. */
    @Override
    public AutoCloseable onToolsListChanged(Runnable listener) {
        Objects.requireNonNull(listener, "listener");
        listChangedListeners.add(listener);
        return () -> listChangedListeners.remove(listener);
    }

    /**
     * Fails pending requests, destroys the subprocess tree, closes streams, and joins reader
     * threads with a short finite grace period.
     */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        ProcessGeneration current;
        synchronized (lifecycleLock) {
            current = activeGeneration;
            activeGeneration = null;
        }
        if (current != null) {
            invalidateGeneration(
                    current,
                    McpTransportException.maybeSent(
                            JaException.cancelled("MCP stdio transport closed")));
        }
        listChangedListeners.clear();
    }

    /**
     * Launches or reuses a subprocess generation for {@link #acquireSession(CancellationToken)} only.
     *
     * <p>Session methods deliberately cannot call this method, preventing an invalidated pinned
     * generation from silently turning into a fresh, uninitialized process during a call.
     */
    private ProcessGeneration ensureStarted() {
        ProcessGeneration current = activeGeneration;
        if (current != null && !current.invalidated.get() && current.process.isAlive()) {
            return current;
        }
        synchronized (lifecycleLock) {
            ensureOpen();
            current = activeGeneration;
            if (current != null && !current.invalidated.get() && current.process.isAlive()) {
                return current;
            }
            if (current != null) {
                activeGeneration = null;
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
            BufferedWriter writer = new BufferedWriter(
                    new OutputStreamWriter(launched.getOutputStream(), StandardCharsets.UTF_8));
            ProcessGeneration generation = new ProcessGeneration(
                    nextGenerationId.getAndIncrement(), launched, writer);
            activeGeneration = generation;
            generation.stderrThread = Thread.ofVirtual()
                    .name("ja-mcp-stdio-err-" + serverId)
                    .start(() -> readStderr(generation));
            generation.stdoutThread = Thread.ofVirtual()
                    .name("ja-mcp-stdio-out-" + serverId)
                    .start(() -> readStdout(generation));
            return generation;
        }
    }

    /**
     * Writes one compact JSON line on a virtual thread bounded by {@code deadlineNanos} and
     * cancellation so neither a stalled stdin pipe nor a contended write lock can leak a late
     * post-timeout write.
     */
    private void writeLineBounded(
            ProcessGeneration generation,
            String json,
            long deadlineNanos,
            CancellationToken cancellation,
            AtomicReference<WriteState> writeState) {
        CompletableFuture<Void> writeFuture = new CompletableFuture<>();
        Thread writerThread = Thread.ofVirtual()
                .name("ja-mcp-stdio-write-" + serverId)
                .unstarted(() -> {
                    try {
                        writeLine(generation, json, deadlineNanos, cancellation, writeState);
                        writeFuture.complete(null);
                    } catch (Throwable error) {
                        writeFuture.completeExceptionally(error);
                    }
                });
        AutoCloseable registration = cancellation.onCancel(() -> {
            writeState.compareAndSet(WriteState.PENDING, WriteState.TIMED_OUT);
            writeFuture.cancel(true);
            writerThread.interrupt();
        });
        try {
            cancellation.throwIfCancelled();
            writerThread.start();
            writeFuture.get(remainingNanos(deadlineNanos), TimeUnit.NANOSECONDS);
        } catch (TimeoutException error) {
            boolean maybeSent = abortOrCheckDispatch(writeState);
            writeFuture.cancel(true);
            writerThread.interrupt();
            JaException timeoutError = JaException.networkTimeout(
                    withStderr("MCP stdio write timed out after " + timeout), error);
            if (maybeSent) {
                invalidateGeneration(generation, timeoutError);
            }
            throw wrapByDispatch(timeoutError, maybeSent);
        } catch (InterruptedException error) {
            boolean maybeSent = abortOrCheckDispatch(writeState);
            writeFuture.cancel(true);
            writerThread.interrupt();
            Thread.currentThread().interrupt();
            JaException interruptedError =
                    JaException.cancelled("MCP stdio write was interrupted", error);
            if (maybeSent) {
                invalidateGeneration(generation, interruptedError);
            }
            throw wrapByDispatch(interruptedError, maybeSent);
        } catch (CancellationException error) {
            boolean maybeSent = abortOrCheckDispatch(writeState);
            writerThread.interrupt();
            String reason = cancellation.reason();
            JaException cancelledError = JaException.cancelled(
                    reason == null ? "MCP stdio write was cancelled" : reason, error);
            if (maybeSent) {
                invalidateGeneration(generation, cancelledError);
            }
            throw wrapByDispatch(cancelledError, maybeSent);
        } catch (ExecutionException error) {
            Throwable cause = error.getCause();
            if (cause instanceof McpTransportException transportError) {
                if (isDispatching(writeState)) {
                    invalidateGeneration(generation, transportError);
                }
                throw transportError;
            }
            if (cause instanceof JaException jaException) {
                boolean maybeSent = isDispatching(writeState);
                if (maybeSent) {
                    invalidateGeneration(generation, jaException);
                }
                throw wrapByDispatch(jaException, maybeSent);
            }
            JaException providerError = JaException.providerError(
                    withStderr("Failed writing to MCP stdio server '" + serverId + "': "
                            + safeMessage(cause)),
                    true,
                    null,
                    cause);
            boolean maybeSent = isDispatching(writeState);
            if (maybeSent) {
                invalidateGeneration(generation, providerError);
            }
            throw wrapByDispatch(providerError, maybeSent);
        } catch (JaException error) {
            boolean maybeSent = abortOrCheckDispatch(writeState);
            if (maybeSent) {
                invalidateGeneration(generation, error);
            }
            throw wrapByDispatch(error, maybeSent);
        } finally {
            closeQuietly(registration);
        }
    }

    /**
     * Acquires the interruptible fair write lock within {@code deadlineNanos} and verifies
     * generation validity plus atomic {@code PENDING -> DISPATCHING} transition before emitting
     * any bytes so a timed-out queued writer never writes after timeout.
     */
    private void writeLine(
            ProcessGeneration generation,
            String json,
            long deadlineNanos,
            CancellationToken cancellation,
            AtomicReference<WriteState> writeState) {
        long remaining = deadlineNanos - System.nanoTime();
        if (remaining <= 0L) {
            writeState.compareAndSet(WriteState.PENDING, WriteState.TIMED_OUT);
            throw McpTransportException.notSent(
                    JaException.networkTimeout(withStderr("MCP stdio write timed out after " + timeout), null));
        }
        boolean acquired;
        try {
            acquired = writeLock.tryLock(remaining, TimeUnit.NANOSECONDS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            writeState.compareAndSet(WriteState.PENDING, WriteState.TIMED_OUT);
            throw McpTransportException.notSent(
                    JaException.cancelled("MCP stdio write was interrupted while waiting for lock", error));
        }
        if (!acquired) {
            writeState.compareAndSet(WriteState.PENDING, WriteState.TIMED_OUT);
            throw McpTransportException.notSent(
                    JaException.networkTimeout(withStderr("MCP stdio write timed out after " + timeout), null));
        }
        try {
            if (closed.get()) {
                writeState.compareAndSet(WriteState.PENDING, WriteState.TIMED_OUT);
                throw McpTransportException.notSent(
                        JaException.invalidArgument("MCP stdio transport is closed"));
            }
            if (activeGeneration != generation
                    || generation.invalidated.get()
                    || !generation.process.isAlive()) {
                writeState.compareAndSet(WriteState.PENDING, WriteState.TIMED_OUT);
                throw McpTransportException.notSent(
                        JaException.providerError(
                                withStderr("MCP stdio subprocess generation was invalidated"),
                                true,
                                null,
                                null));
            }
            cancellation.throwIfCancelled();
            if (deadlineNanos - System.nanoTime() <= 0L) {
                writeState.compareAndSet(WriteState.PENDING, WriteState.TIMED_OUT);
                throw McpTransportException.notSent(
                        JaException.networkTimeout(withStderr("MCP stdio write timed out after " + timeout), null));
            }
            if (!writeState.compareAndSet(WriteState.PENDING, WriteState.DISPATCHING)) {
                throw McpTransportException.notSent(
                        JaException.networkTimeout(withStderr("MCP stdio write timed out before dispatch"), null));
            }
            try {
                generation.stdin.write(json);
                generation.stdin.write('\n');
                generation.stdin.flush();
            } catch (IOException error) {
                // Detach under lifecycleLock before releasing writeLock so queued writers abort fast.
                detachGeneration(generation);
                throw McpTransportException.maybeSent(JaException.providerError(
                        withStderr("Failed writing to MCP stdio server '" + serverId + "': "
                                + safeMessage(error)),
                        true,
                        null,
                        error));
            }
        } catch (JaException error) {
            if (!isDispatching(writeState)) {
                writeState.compareAndSet(WriteState.PENDING, WriteState.TIMED_OUT);
                throw McpTransportException.notSent(error);
            }
            throw error;
        } finally {
            writeLock.unlock();
        }
    }

    /** Reads bounded line-delimited JSON-RPC frames until EOF, overflow, corruption, or exit. */
    private void readStdout(ProcessGeneration target) {
        try (BoundedLineReader reader =
                new BoundedLineReader(target.process.getInputStream(), maxStdoutFrameBytes)) {
            while (!closed.get() && !target.invalidated.get()) {
                FrameRead frame = reader.readFrame(false);
                if (frame.eof()) {
                    break;
                }
                if (frame.overflowed()) {
                    invalidateGeneration(
                            target,
                            McpTransportException.maybeSent(JaException.protocolError(
                                    "MCP stdio stdout frame exceeds maximum allowed size of "
                                            + maxStdoutFrameBytes + " bytes")));
                    break;
                }
                if (frame.line().isBlank()) {
                    continue;
                }
                handleStdoutLine(target, frame.line());
            }
        } catch (IOException error) {
            if (!closed.get() && !target.invalidated.get()) {
                LOGGER.warn("MCP stdio stdout failed for server {}: {}", serverId, safeMessage(error));
            }
        } finally {
            if (!closed.get()) {
                invalidateGeneration(
                        target,
                        McpTransportException.maybeSent(JaException.providerError(
                                withStderr("MCP stdio server '" + serverId + "' exited unexpectedly"),
                                true,
                                null,
                                null)));
            }
        }
    }

    /** Dispatches one stdout JSON-RPC message to its generation's waiting request or listener. */
    private void handleStdoutLine(ProcessGeneration target, String line) {
        final JsonValue parsed;
        try {
            parsed = codec.parse(line);
        } catch (RuntimeException error) {
            LOGGER.warn("Malformed MCP stdio JSON line from server {}; invalidating generation: {}",
                    serverId, safeMessage(error));
            invalidateGeneration(
                    target,
                    McpTransportException.maybeSent(JaException.protocolError(
                            "MCP stdio stdout frame is corrupted JSON: " + safeMessage(error),
                            error)));
            return;
        }
        if (!(parsed instanceof JsonObject object)) {
            return;
        }
        boolean hasResult = object.containsKey("result");
        boolean hasError = object.containsKey("error");
        Long id = optionalId(object.get("id"));
        if (id != null) {
            CompletableFuture<JsonObject> waiter = target.pendingRequests.remove(id);
            if (waiter != null) {
                // Route every correlated envelope so the shared decoder can reject malformed ones.
                waiter.complete(object);
                return;
            }
        }
        if (hasResult || hasError) {
            return;
        }
        if (McpResponseDecoder.containsToolsListChanged(object)) {
            dispatchListChanged();
        }
    }

    /** Drains stderr continuously into the bounded ring buffer without unbounded line allocation. */
    private void readStderr(ProcessGeneration target) {
        try (BoundedLineReader reader =
                new BoundedLineReader(target.process.getErrorStream(), maxStderrFrameBytes)) {
            while (true) {
                FrameRead frame = reader.readFrame(true);
                if (frame.eof()) {
                    break;
                }
                recordStderrLine(frame.line());
            }
        } catch (IOException error) {
            if (!closed.get() && !target.invalidated.get()) {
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

    /** Detaches {@code target} as the active generation without waiting on process teardown. */
    private void detachGeneration(ProcessGeneration target) {
        synchronized (lifecycleLock) {
            if (activeGeneration == target) {
                activeGeneration = null;
            }
        }
    }

    /**
     * Invalidates one generation, wakes handshake and request waiters, and terminates its process.
     *
     * <p>The init lock linearizes handshake completion against invalidation. Process destruction and
     * stream closes happen after releasing that lock and never require {@code lifecycleLock} or
     * {@code writeLock}, so a failed handshake cannot block unrelated generations behind I/O.
     */
    private void invalidateGeneration(ProcessGeneration target, JaException failure) {
        if (target == null) {
            return;
        }
        final Throwable initFailure;
        synchronized (target.initLock) {
            if (!target.invalidated.compareAndSet(false, true)) {
                return;
            }
            // Some bounded-write paths still hold a raw JaException; waiters need the same
            // transport classification as the initiating caller without rewriting existing states.
            initFailure = failure instanceof McpTransportException
                    ? failure
                    : McpTransportException.maybeSent(failure);
        }
        // Cancellation listeners and waiter callbacks must not run under the generation monitor.
        target.initCancellation.cancel(failure.getMessage());
        target.initFuture.completeExceptionally(initFailure);
        detachGeneration(target);
        terminateGeneration(target, failure);
    }

    /** Fails pending calls, destroys the process tree, closes streams, and joins pump threads. */
    private void terminateGeneration(ProcessGeneration target, JaException failure) {
        failAllPending(target, failure);
        destroyProcess(target.process);
        closeQuietly(target.stdin);
        closeQuietly(target.process.getOutputStream());
        closeQuietly(target.process.getInputStream());
        closeQuietly(target.process.getErrorStream());
        if (Thread.currentThread() != target.stdoutThread) {
            joinQuietly(target.stdoutThread);
        }
        if (Thread.currentThread() != target.stderrThread) {
            joinQuietly(target.stderrThread);
        }
    }

    /** Fails every pending future scoped to {@code target}. */
    private void failAllPending(ProcessGeneration target, JaException failure) {
        for (Map.Entry<Long, CompletableFuture<JsonObject>> entry : target.pendingRequests.entrySet()) {
            if (target.pendingRequests.remove(entry.getKey(), entry.getValue())) {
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

    /**
     * Parses only canonical integer ids, rejecting fractional, overflowing, padded, and signed strings.
     *
     * <p>This routing check mirrors {@link McpResponseDecoder#idMatches(JsonValue, long)}: numeric
     * {@code 1.0} is an exact integer, while string {@code "01"}, {@code "+1"}, and {@code "-0"}
     * are not canonical decimal representations and can never complete request {@code 1}.
     */
    private static Long optionalId(JsonValue value) {
        if (value == null || value instanceof JsonNull) {
            return null;
        }
        try {
            if (value instanceof JsonNumber number) {
                return number.value().longValueExact();
            }
            if (value instanceof JsonString string) {
                long parsed = Long.parseLong(string.value());
                return string.value().equals(Long.toString(parsed)) ? parsed : null;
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

    /** Returns remaining nanoseconds before {@code deadlineNanos}, clamped to at least 1 ns. */
    private static long remainingNanos(long deadlineNanos) {
        return Math.max(1L, deadlineNanos - System.nanoTime());
    }

    /** Attempts to abort a pending write before dispatch and reports whether dispatch started. */
    private static boolean abortOrCheckDispatch(AtomicReference<WriteState> writeState) {
        writeState.compareAndSet(WriteState.PENDING, WriteState.TIMED_OUT);
        return isDispatching(writeState);
    }

    /** Returns {@code true} once a request's writer has atomically entered {@code DISPATCHING}. */
    private static boolean isDispatching(AtomicReference<WriteState> writeState) {
        return writeState.get() == WriteState.DISPATCHING;
    }

    /** Wraps an error according to whether writing request bytes to stdin had already started. */
    private static McpTransportException wrapByDispatch(
            JaException error, boolean dispatchStarted) {
        return dispatchStarted
                ? McpTransportException.maybeSent(error)
                : McpTransportException.notSent(error);
    }

    /** A handshake action running against one pinned session and its transport-owned token. */
    @FunctionalInterface
    interface CheckedInitAction {
        /** Runs initialization without holding either transport I/O lock. */
        void run(StdioSession session, CancellationToken cancellation);
    }

    /**
     * A lightweight client bound by object identity to exactly one {@link ProcessGeneration}.
     *
     * <p>No method on this class starts a replacement subprocess. This makes stale sessions fail
     * definitively after invalidation instead of accidentally sending an uninitialized request to a
     * new process. Handshake single-flight state lives on the generation, not on individual callers.
     *
     * @author kongweiguang
     */
    final class StdioSession {
        private final ProcessGeneration generation;

        /** Creates a pinned view; only {@link #acquireSession(CancellationToken)} may instantiate it. */
        private StdioSession(ProcessGeneration generation) {
            this.generation = Objects.requireNonNull(generation, "generation");
        }

        /** Returns the monotonic identity of the pinned subprocess generation. */
        long generationId() {
            return generation.id;
        }

        /** Returns whether this exact generation is still active, valid, and alive. */
        boolean isAlive() {
            return activeGeneration == generation
                    && !generation.invalidated.get()
                    && generation.process.isAlive();
        }

        /** Builds and sends a generated-id request on the pinned generation. */
        JsonObject sendRequest(
                String method, JsonObject params, CancellationToken cancellation) {
            Objects.requireNonNull(method, "method");
            Objects.requireNonNull(cancellation, "cancellation");
            if (method.isBlank()) {
                throw McpTransportException.notSent(
                        JaException.invalidArgument("MCP stdio method cannot be blank"));
            }
            long requestId = nextRequestId();
            JsonObject.Builder request = JsonObject.builder()
                    .put("jsonrpc", "2.0")
                    .put("id", requestId)
                    .put("method", method);
            if (params != null) {
                request.put("params", params);
            }
            return sendRequestOnGeneration(generation, request.build(), requestId, cancellation);
        }

        /** Sends a caller-supplied envelope without replacing its id. */
        JsonObject sendRequest(JsonObject request, CancellationToken cancellation) {
            Objects.requireNonNull(request, "request");
            Objects.requireNonNull(cancellation, "cancellation");
            final long requestId;
            try {
                requestId = extractRequestId(request);
            } catch (JaException error) {
                throw McpTransportException.notSent(error);
            }
            reserveRequestId(requestId);
            return sendRequest(request, requestId, cancellation);
        }

        /** Sends an already validated caller envelope with its retained id. */
        private JsonObject sendRequest(
                JsonObject request, long requestId, CancellationToken cancellation) {
            return sendRequestOnGeneration(generation, request, requestId, cancellation);
        }

        /** Builds and sends a notification, omitting {@code params} when it is {@code null}. */
        void sendNotification(
                String method, JsonObject params, CancellationToken cancellation) {
            Objects.requireNonNull(method, "method");
            Objects.requireNonNull(cancellation, "cancellation");
            if (method.isBlank()) {
                throw McpTransportException.notSent(
                        JaException.invalidArgument("MCP stdio method cannot be blank"));
            }
            JsonObject.Builder notification = JsonObject.builder()
                    .put("jsonrpc", "2.0")
                    .put("method", method);
            if (params != null) {
                notification.put("params", params);
            }
            sendNotificationOnGeneration(generation, notification.build(), cancellation);
        }

        /** Sends a caller-supplied notification without adding or replacing any fields. */
        void sendNotification(JsonObject notification, CancellationToken cancellation) {
            sendNotificationOnGeneration(generation, notification, cancellation);
        }

        /**
         * Runs one handshake per generation while allowing each caller independent cancellation.
         *
         * <p>The initiator is a dedicated virtual thread using the generation's transport-owned
         * token. Every caller, including the caller that won the initiation race, waits through a
         * per-caller future; cancelling or timing out one waiter never cancels the shared future.
         */
        void ensureInitialized(
                CheckedInitAction initAction, CancellationToken cancellation) {
            Objects.requireNonNull(initAction, "initAction");
            Objects.requireNonNull(cancellation, "cancellation");
            try {
                ensureOpen();
                cancellation.throwIfCancelled();
                ensureGenerationActive(generation);
            } catch (JaException error) {
                throw McpTransportException.notSent(error);
            }
            if (generation.initialized) {
                return;
            }
            long deadlineNanos = System.nanoTime() + timeoutNanos(timeout);
            boolean initiate;
            synchronized (generation.initLock) {
                try {
                    cancellation.throwIfCancelled();
                    ensureOpen();
                    ensureGenerationActive(generation);
                } catch (JaException error) {
                    throw McpTransportException.notSent(error);
                }
                if (generation.initialized) {
                    return;
                }
                initiate = !generation.initStarted;
                if (initiate) {
                    generation.initStarted = true;
                }
            }
            if (initiate) {
                try {
                    Thread.ofVirtual()
                            .name("ja-mcp-stdio-init-" + serverId + "-" + generation.id)
                            .start(() -> runInitialization(initAction));
                } catch (Throwable error) {
                    invalidateGeneration(generation, initializationFailure(error));
                }
            }
            awaitInitialization(cancellation, deadlineNanos);
        }

        /** Executes the shared action and publishes success only if this generation is still current. */
        private void runInitialization(CheckedInitAction initAction) {
            try {
                generation.initCancellation.throwIfCancelled();
                initAction.run(this, generation.initCancellation);
                synchronized (generation.initLock) {
                    if (!closed.get()
                            && activeGeneration == generation
                            && !generation.invalidated.get()
                            && generation.process.isAlive()) {
                        generation.initialized = true;
                        generation.initFuture.complete(null);
                        return;
                    }
                }
                throw McpTransportException.notSent(JaException.providerError(
                        withStderr("MCP stdio subprocess generation was invalidated during initialization"),
                        true,
                        null,
                        null));
            } catch (Throwable error) {
                invalidateGeneration(generation, initializationFailure(error));
            }
        }

        /** Waits with caller-local cancellation and deadline while leaving the shared handshake intact. */
        private void awaitInitialization(
                CancellationToken cancellation, long deadlineNanos) {
            CompletableFuture<Void> callerWait = new CompletableFuture<>();
            AutoCloseable registration = cancellation.onCancel(() ->
                    callerWait.completeExceptionally(JaException.cancelled(
                            cancellation.reason() == null
                                    ? "MCP stdio initialization was cancelled"
                                    : cancellation.reason())));
            generation.initFuture.whenComplete((ignored, failure) -> {
                if (failure == null) {
                    callerWait.complete(null);
                } else {
                    callerWait.completeExceptionally(unwrapFailure(failure));
                }
            });
            try {
                cancellation.throwIfCancelled();
                callerWait.get(remainingNanos(deadlineNanos), TimeUnit.NANOSECONDS);
            } catch (TimeoutException error) {
                throw McpTransportException.notSent(JaException.networkTimeout(
                        withStderr("MCP stdio initialization wait timed out after " + timeout), error));
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw cancelledWait(cancellation, error);
            } catch (CancellationException error) {
                throw cancelledWait(cancellation, error);
            } catch (ExecutionException error) {
                Throwable cause = unwrapFailure(error);
                if (cancellation.isCancelled()) {
                    throw cancelledWait(cancellation, cause);
                }
                if (cause instanceof McpTransportException transportError) {
                    throw transportError;
                }
                if (cause instanceof JaException jaException) {
                    throw jaException;
                }
                throw McpTransportException.maybeSent(JaException.providerError(
                        withStderr("MCP stdio initialization failed: " + safeMessage(cause)),
                        true,
                        null,
                        cause));
            } catch (JaException error) {
                if (cancellation.isCancelled()) {
                    throw cancelledWait(cancellation, error);
                }
                throw error;
            } finally {
                closeQuietly(registration);
            }
        }

        /** Converts an initiator failure without clobbering an existing transport classification. */
        private McpTransportException initializationFailure(Throwable error) {
            Throwable cause = unwrapFailure(error);
            if (cause instanceof McpTransportException transportError) {
                return transportError;
            }
            if (cause instanceof JaException jaException) {
                return McpTransportException.maybeSent(jaException);
            }
            if (cause instanceof CancellationException) {
                return McpTransportException.maybeSent(
                        JaException.cancelled("MCP stdio initialization was cancelled", cause));
            }
            return McpTransportException.maybeSent(JaException.providerError(
                    withStderr("MCP stdio initialization failed: " + safeMessage(cause)),
                    true,
                    null,
                    cause));
        }

        /** Builds the required not-sent cancellation failure for one waiter only. */
        private static McpTransportException cancelledWait(
                CancellationToken cancellation, Throwable cause) {
            String reason = cancellation.reason();
            return McpTransportException.notSent(JaException.cancelled(
                    reason == null ? "MCP stdio initialization was cancelled" : reason, cause));
        }
    }

    /** Monotonic per-request write state preventing timed-out queued writers from dispatching. */
    private enum WriteState {
        PENDING,
        DISPATCHING,
        TIMED_OUT
    }

    /** Isolated state owned by one subprocess generation so stale streams cannot affect restarts. */
    private static final class ProcessGeneration {
        private final long id;
        private final Process process;
        private final BufferedWriter stdin;
        private final AtomicBoolean invalidated = new AtomicBoolean();
        private final ConcurrentHashMap<Long, CompletableFuture<JsonObject>> pendingRequests =
                new ConcurrentHashMap<>();
        private final Object initLock = new Object();
        private final CompletableFuture<Void> initFuture = new CompletableFuture<>();
        private final CancellationTokenSource initCancellation = new CancellationTokenSource();
        private boolean initStarted;
        private volatile boolean initialized;
        private volatile Thread stdoutThread;
        private volatile Thread stderrThread;

        /** Creates generation state wrapping a freshly started subprocess and its stdin writer. */
        private ProcessGeneration(long id, Process process, BufferedWriter stdin) {
            this.id = id;
            this.process = process;
            this.stdin = stdin;
        }
    }

    /** Rejects operations after close or when the pinned generation is no longer usable. */
    private void ensureGenerationActive(ProcessGeneration generation) {
        ensureOpen();
        if (activeGeneration != generation
                || generation.invalidated.get()
                || !generation.process.isAlive()) {
            throw McpTransportException.notSent(JaException.providerError(
                    withStderr("MCP stdio subprocess generation was invalidated"),
                    true,
                    null,
                    null));
        }
    }

    /** Rejects operations after {@link #close()}. */
    private void ensureOpen() {
        if (closed.get()) {
            throw McpTransportException.notSent(
                    JaException.invalidArgument("MCP stdio transport is closed"));
        }
    }

    /** Unwraps asynchronous completion wrappers without hiding the original transport failure. */
    private static Throwable unwrapFailure(Throwable error) {
        Throwable current = error;
        while ((current instanceof ExecutionException || current instanceof CompletionException)
                && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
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

    /** Outcome of reading a single bounded line-delimited frame from a subprocess stream. */
    private record FrameRead(String line, boolean overflowed, boolean eof) {
        private static final FrameRead EOF = new FrameRead("", false, true);
        private static final FrameRead OVERFLOW = new FrameRead("", true, false);

        /** Returns the shared EOF sentinel. */
        private static FrameRead endOfFile() {
            return EOF;
        }

        /** Returns the shared overflow sentinel for fail-fast stdout frame rejection. */
        private static FrameRead overflow() {
            return OVERFLOW;
        }

        /** Returns a decoded frame line along with whether trailing bytes were truncated. */
        private static FrameRead line(String line, boolean overflowed) {
            return new FrameRead(line, overflowed, false);
        }
    }

    /** Byte-bounded line reader preventing OOM from newline-less stdout or stderr floods. */
    private static final class BoundedLineReader implements AutoCloseable {
        private final BufferedInputStream input;
        private final int maxBytes;
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream(256);

        /** Wraps a subprocess stream with a hard per-frame byte cap. */
        private BoundedLineReader(InputStream input, int maxBytes) {
            this.input = new BufferedInputStream(input, 8192);
            this.maxBytes = maxBytes;
        }

        /**
         * Reads one LF/CRLF-delimited frame without allocating past {@code maxBytes}.
         *
         * @param discardOverflowToNewline when {@code true}, discards excess bytes until newline so
         *     stderr stays drained; when {@code false}, returns overflow immediately for fail-fast
         *     stdout protection even on infinite newline-less floods
         */
        private FrameRead readFrame(boolean discardOverflowToNewline) throws IOException {
            buffer.reset();
            boolean overflowed = false;
            int value;
            while ((value = input.read()) != -1) {
                if (value == '\n') {
                    return FrameRead.line(decodeBuffer(), overflowed);
                }
                if (buffer.size() < maxBytes) {
                    buffer.write(value);
                } else {
                    overflowed = true;
                    if (!discardOverflowToNewline) {
                        return FrameRead.overflow();
                    }
                }
            }
            if (buffer.size() == 0 && !overflowed) {
                return FrameRead.endOfFile();
            }
            return FrameRead.line(decodeBuffer(), overflowed);
        }

        /** Decodes accumulated bytes as UTF-8 while stripping a single trailing CR byte. */
        private String decodeBuffer() {
            byte[] bytes = buffer.toByteArray();
            int length = bytes.length;
            if (length > 0 && bytes[length - 1] == '\r') {
                length--;
            }
            return new String(bytes, 0, length, StandardCharsets.UTF_8);
        }

        /** Closes the underlying buffered subprocess stream. */
        @Override
        public void close() throws IOException {
            input.close();
        }
    }
}
