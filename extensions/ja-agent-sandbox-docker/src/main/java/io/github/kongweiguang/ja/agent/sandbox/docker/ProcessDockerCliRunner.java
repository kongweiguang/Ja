/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.sandbox.docker;

import io.github.kongweiguang.ja.agent.workspace.WorkspaceException;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Default {@link DockerCliRunner} backed directly by {@link ProcessBuilder}.
 *
 * <p>Arguments always travel as a structured {@code argv} list (never concatenated into a shell
 * command line). Stdin writing, stdout draining, and stderr draining run concurrently on virtual
 * threads so large file transfers or verbose container logs cannot deadlock on OS pipe buffers.
 * On timeout or cancellation, the entire descendant process tree is terminated via
 * {@link ProcessHandle#descendants()}.
 *
 * @author kongweiguang
 */
public final class ProcessDockerCliRunner implements DockerCliRunner {
    private static final int DRAIN_BUFFER_BYTES = 8192;
    private static final long DRAIN_JOIN_TIMEOUT_MILLIS = 2000L;
    private static final long DESTROY_WAIT_SECONDS = 5L;

    /** Creates a default runner invoking {@code ProcessBuilder} directly. */
    public ProcessDockerCliRunner() {
        // Stateless runner; configuration lives on DockerSandboxOptions.
    }

    /** Executes {@code argv} directly with bounded output streams, async stdin pump, and timeout. */
    @Override
    public DockerCliResult run(
            List<String> argv,
            byte[] stdin,
            Duration timeout,
            int maxOutputBytes,
            CancellationToken cancellation) {
        List<String> validatedArgv = validateArgv(argv);
        Objects.requireNonNull(timeout, "timeout");
        if (timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("timeout must be positive");
        }
        if (maxOutputBytes <= 0) {
            throw new IllegalArgumentException("maxOutputBytes must be positive");
        }
        CancellationToken token = cancellation == null ? CancellationToken.none() : cancellation;
        byte[] payload = stdin == null ? new byte[0] : stdin.clone();

        token.throwIfCancelled();
        long startNanos = System.nanoTime();
        Process process = null;
        AutoCloseable cancelRegistration = null;
        try {
            process = new ProcessBuilder(validatedArgv).start();
            Process started = process;
            cancelRegistration = token.onCancel(() -> destroyProcessTree(started));

            AtomicReference<String> stdinError = new AtomicReference<>();
            Thread stdinThread = startStdinWriter(started, payload, stdinError);
            BoundedStreamCollector stdoutCollector = new BoundedStreamCollector(maxOutputBytes);
            BoundedStreamCollector stderrCollector = new BoundedStreamCollector(maxOutputBytes);
            Thread stdoutThread = Thread.ofVirtual()
                    .name("ja-docker-stdout")
                    .start(() -> stdoutCollector.drain(started.getInputStream()));
            Thread stderrThread = Thread.ofVirtual()
                    .name("ja-docker-stderr")
                    .start(() -> stderrCollector.drain(started.getErrorStream()));

            long timeoutNanos = safeToNanos(timeout);
            boolean finished = started.waitFor(timeoutNanos, TimeUnit.NANOSECONDS);
            boolean cancelled = token.isCancelled();
            boolean timedOut = !finished && !cancelled;

            if (!finished) {
                destroyProcessTree(started);
                started.waitFor(DESTROY_WAIT_SECONDS, TimeUnit.SECONDS);
            }

            joinQuietly(stdinThread);
            joinQuietly(stdoutThread);
            joinQuietly(stderrThread);

            Duration elapsed = Duration.ofNanos(Math.max(0L, System.nanoTime() - startNanos));
            if (cancelled) {
                String reason = token.reason();
                throw JaException.cancelled(
                        reason == null ? "Docker CLI invocation cancelled" : reason);
            }
            int exitCode = started.isAlive() ? -1 : started.exitValue();
            boolean truncated = stdoutCollector.isTruncated() || stderrCollector.isTruncated();
            return new DockerCliResult(
                    exitCode,
                    stdoutCollector.toByteArray(),
                    stderrCollector.toByteArray(),
                    timedOut,
                    truncated,
                    elapsed,
                    stdinError.get());
        } catch (InterruptedException error) {
            if (process != null) {
                destroyProcessTree(process);
            }
            Thread.currentThread().interrupt();
            throw JaException.cancelled("Docker CLI invocation interrupted", error);
        } catch (IOException error) {
            throw WorkspaceException.ioFailure(
                    "Failed to execute docker binary '" + validatedArgv.getFirst() + "'", error);
        } catch (RuntimeException error) {
            if (process != null && process.isAlive()) {
                destroyProcessTree(process);
            }
            throw error;
        } finally {
            closeQuietly(cancelRegistration);
        }
    }

    /** Copies and validates {@code argv} so blank executables and NUL bytes never reach execve. */
    private static List<String> validateArgv(List<String> argv) {
        Objects.requireNonNull(argv, "argv");
        List<String> copy = List.copyOf(argv);
        if (copy.isEmpty()) {
            throw new IllegalArgumentException("argv cannot be empty");
        }
        if (copy.getFirst().isBlank()) {
            throw new IllegalArgumentException("argv[0] executable cannot be blank");
        }
        for (int i = 0; i < copy.size(); i++) {
            String arg = copy.get(i);
            if (arg.indexOf('\0') >= 0) {
                throw new IllegalArgumentException("argv[" + i + "] cannot contain NUL byte");
            }
        }
        return copy;
    }

    /**
     * Writes optional stdin bytes asynchronously and closes the stream immediately afterwards.
     *
     * <p>Records any write {@link IOException} on {@code stdinError} so mutating callers can detect
     * truncated or broken stdin pipes instead of silently assuming full payload delivery.
     */
    private static Thread startStdinWriter(
            Process process, byte[] payload, AtomicReference<String> stdinError) {
        return Thread.ofVirtual()
                .name("ja-docker-stdin")
                .start(() -> {
                    try (OutputStream out = process.getOutputStream()) {
                        if (payload.length > 0) {
                            out.write(payload);
                            out.flush();
                        }
                    } catch (IOException error) {
                        String detail = error.getMessage();
                        stdinError.set(detail == null || detail.isBlank()
                                ? error.getClass().getSimpleName()
                                : error.getClass().getSimpleName() + ": " + detail);
                    }
                });
    }

    /** Converts arbitrarily large durations to nanoseconds without arithmetic overflow. */
    private static long safeToNanos(Duration duration) {
        try {
            return duration.toNanos();
        } catch (ArithmeticException overflow) {
            return Long.MAX_VALUE;
        }
    }

    /** Destroys descendant processes before the root CLI process to prevent orphaned helpers. */
    private static void destroyProcessTree(Process process) {
        try {
            process.toHandle().descendants().forEach(ProcessHandle::destroyForcibly);
        } catch (RuntimeException ignored) {
            // Best-effort descendant cleanup; proceed to destroy the root process.
        }
        process.destroyForcibly();
    }

    /** Waits briefly for a stream worker so an inherited pipe cannot block teardown indefinitely. */
    private static void joinQuietly(Thread thread) throws InterruptedException {
        thread.join(DRAIN_JOIN_TIMEOUT_MILLIS);
    }

    /** Unregisters cancellation hooks without masking the primary execution outcome. */
    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (Exception ignored) {
            // Listener cleanup must not mask execution results or cancellation.
        }
    }

    /**
     * Drains an entire child stream to EOF while retaining only the first {@code maxBytes}.
     *
     * <p>Continuing to read past the retention cap keeps the child process from blocking on a full
     * OS pipe buffer while strictly bounding JVM heap consumption.
     */
    private static final class BoundedStreamCollector {
        private final int maxBytes;
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        private final AtomicBoolean truncated = new AtomicBoolean(false);

        private BoundedStreamCollector(int maxBytes) {
            this.maxBytes = maxBytes;
        }

        private void drain(InputStream input) {
            byte[] chunk = new byte[DRAIN_BUFFER_BYTES];
            try (InputStream stream = input) {
                int read;
                while ((read = stream.read(chunk)) != -1) {
                    synchronized (buffer) {
                        int remaining = maxBytes - buffer.size();
                        if (remaining > 0) {
                            int copyLength = Math.min(remaining, read);
                            buffer.write(chunk, 0, copyLength);
                            if (copyLength < read) {
                                truncated.set(true);
                            }
                        } else {
                            truncated.set(true);
                        }
                    }
                }
            } catch (IOException ignored) {
                // Forced termination closes the pipe while draining; treat as end-of-stream.
            }
        }

        private boolean isTruncated() {
            return truncated.get();
        }

        private byte[] toByteArray() {
            synchronized (buffer) {
                return buffer.toByteArray();
            }
        }
    }
}
