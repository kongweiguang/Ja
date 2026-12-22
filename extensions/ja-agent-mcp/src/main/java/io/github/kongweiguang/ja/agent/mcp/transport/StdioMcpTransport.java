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
    private final Duration timeout;
    private final JsonCodec codec;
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
        this.timeout = timeout;
        this.codec = Objects.requireNonNull(codec, "codec");
        this.maxStderrLines = maxStderrLines;
        this.maxStderrBytes = maxStderrBytes;
        this.maxStdoutFrameBytes = maxStdoutFrameBytes;
        this.maxStderrFrameBytes = maxStderrFrameBytes;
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

    /** Sends one JSON-RPC request over stdin and waits up to {@code timeout} for its stdout response. */
    @Override
    public JsonObject sendRequest(
            JsonObject request,
            Map<String, String> headers,
            McpRequestContext context,
            CancellationToken cancellation) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(cancellation, "cancellation");
        final long requestId;
        final ProcessGeneration generation;
        try {
            ensureOpen();
            cancellation.throwIfCancelled();
            requestId = extractRequestId(request);
            generation = ensureStarted();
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
        AutoCloseable registration = cancellation.onCancel(() ->
                future.completeExceptionally(JaException.cancelled(cancellation.reason())));
        try {
            cancellation.throwIfCancelled();
            writeLineBounded(generation, codec.toJson(request), deadlineNanos, cancellation, writeState);
            return future.get(remainingNanos(deadlineNanos), TimeUnit.NANOSECONDS);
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
                throw isDispatching(writeState)
                        ? transportError
                        : McpTransportException.notSent(transportError);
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

    /** Sends one JSON-RPC notification line over stdin within the configured timeout/cancellation bound. */
    @Override
    public void sendNotification(
            JsonObject notification,
            Map<String, String> headers,
            McpRequestContext context,
            CancellationToken cancellation) {
        Objects.requireNonNull(notification, "notification");
        Objects.requireNonNull(cancellation, "cancellation");
        final ProcessGeneration generation;
        try {
            ensureOpen();
            cancellation.throwIfCancelled();
            generation = ensureStarted();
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
        if (current != null && current.invalidated.compareAndSet(false, true)) {
            terminateGeneration(
                    current,
                    McpTransportException.maybeSent(
                            JaException.cancelled("MCP stdio transport closed")));
        }
        listChangedListeners.clear();
    }

    /** Launches a subprocess generation and starts virtual-thread stdout/stderr pumps as needed. */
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
            ProcessGeneration generation = new ProcessGeneration(launched, writer);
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
            if (activeGeneration != generation || generation.invalidated.get()) {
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
        if (hasResult || hasError) {
            Long id = optionalId(object.get("id"));
            if (id != null) {
                CompletableFuture<JsonObject> waiter = target.pendingRequests.remove(id);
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
     * Marks a subprocess generation invalid, detaches it so the next {@link #ensureStarted()}
     * spawns a clean process, fails its pending futures, and terminates it without holding
     * {@code writeLock}.
     */
    private void invalidateGeneration(ProcessGeneration target, JaException failure) {
        if (target == null || !target.invalidated.compareAndSet(false, true)) {
            return;
        }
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

    /** Monotonic per-request write state preventing timed-out queued writers from dispatching. */
    private enum WriteState {
        PENDING,
        DISPATCHING,
        TIMED_OUT
    }

    /** Isolated state owned by one subprocess generation so stale streams cannot affect restarts. */
    private static final class ProcessGeneration {
        private final Process process;
        private final BufferedWriter stdin;
        private final AtomicBoolean invalidated = new AtomicBoolean();
        private final ConcurrentHashMap<Long, CompletableFuture<JsonObject>> pendingRequests =
                new ConcurrentHashMap<>();
        private volatile Thread stdoutThread;
        private volatile Thread stderrThread;

        /** Creates generation state wrapping a freshly started subprocess and its stdin writer. */
        private ProcessGeneration(Process process, BufferedWriter stdin) {
            this.process = process;
            this.stdin = stdin;
        }
    }

    /** Rejects operations after {@link #close()}. */
    private void ensureOpen() {
        if (closed.get()) {
            throw McpTransportException.notSent(
                    JaException.invalidArgument("MCP stdio transport is closed"));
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
