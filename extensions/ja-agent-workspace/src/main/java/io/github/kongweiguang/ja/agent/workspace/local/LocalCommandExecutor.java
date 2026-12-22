/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.workspace.local;

import io.github.kongweiguang.ja.agent.workspace.WorkspaceException;
import io.github.kongweiguang.ja.agent.workspace.WorkspacePolicy;
import io.github.kongweiguang.ja.agent.workspace.command.CommandExecutor;
import io.github.kongweiguang.ja.agent.workspace.command.CommandRequest;
import io.github.kongweiguang.ja.agent.workspace.command.CommandResult;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Shell-free local {@link CommandExecutor} backed by {@link ProcessBuilder}.
 *
 * <p><strong>Security warning:</strong> This executor runs processes directly on the host OS with
 * <em>no</em> OS-level sandbox isolation (no container, chroot, seccomp, or namespace boundary).
 * It is only wired when {@link WorkspacePolicy#allowCommands()} is explicitly set to {@code true}.
 * For untrusted commands or multi-tenant code execution, use {@code ja-agent-sandbox-docker}.
 *
 * <p>Arguments are passed directly as {@code argv} (never wrapped in {@code sh -c} or
 * {@code cmd /c}), stdout and stderr are drained concurrently on virtual threads into bounded
 * buffers to prevent pipe deadlocks, and timeouts or cancellations destroy the entire descendant
 * process tree via {@link ProcessHandle#descendants()}.
 *
 * @author kongweiguang
 */
final class LocalCommandExecutor implements CommandExecutor {
    private static final int DRAIN_BUFFER_BYTES = 4096;
    private static final long DRAIN_JOIN_TIMEOUT_MILLIS = 2000L;
    private static final long POST_CLOSE_JOIN_TIMEOUT_MILLIS = 500L;
    private static final long DESTROY_WAIT_SECONDS = 5L;
    private static final int MAX_DESTROY_PASSES = 3;
    private static final long DESTROY_RETRY_PAUSE_MILLIS = 25L;

    private final LocalPathPolicy pathPolicy;
    private final WorkspacePolicy policy;

    LocalCommandExecutor(LocalPathPolicy pathPolicy, WorkspacePolicy policy) {
        this.pathPolicy = Objects.requireNonNull(pathPolicy, "pathPolicy");
        this.policy = Objects.requireNonNull(policy, "policy");
    }

    /** Executes {@code request.argv()} on a virtual thread with bounded streams and timeout control. */
    @Override
    public CompletionStage<CommandResult> execute(
            CommandRequest request, CancellationToken cancellation) {
        Objects.requireNonNull(request, "request");
        CancellationToken token = cancellation == null ? CancellationToken.none() : cancellation;
        CompletableFuture<CommandResult> future = new CompletableFuture<>();
        Thread.ofVirtual()
                .name("ja-workspace-cmd")
                .start(() -> runCommand(request, token, future));
        return future;
    }

    /** Runs the child process, captures bounded streams, and ensures tree teardown on timeout or cancel. */
    private void runCommand(
            CommandRequest request,
            CancellationToken token,
            CompletableFuture<CommandResult> future) {
        long startNanos = System.nanoTime();
        Process process = null;
        AutoCloseable cancelRegistration = null;
        try {
            token.throwIfCancelled();
            Path workDir = pathPolicy.resolve(request.workingDirectory());
            if (!Files.exists(workDir, LinkOption.NOFOLLOW_LINKS) || !Files.isDirectory(workDir)) {
                throw WorkspaceException.invalidPath(
                        "Working directory does not exist: " + request.workingDirectory());
            }

            Duration timeout = effectiveTimeout(request.timeout(), policy.commandTimeout());
            ProcessBuilder builder = new ProcessBuilder(request.argv());
            builder.directory(workDir.toFile());
            process = builder.start();
            closeStdin(process);

            Process started = process;
            cancelRegistration = token.onCancel(() -> destroyProcessTree(started));
            // Close the start-vs-cancel race window in case token cancelled before onCancel registered.
            if (token.isCancelled()) {
                destroyProcessTree(started);
                closeProcessStreams(started);
                started.waitFor(DESTROY_WAIT_SECONDS, TimeUnit.SECONDS);
                String reason = token.reason();
                future.completeExceptionally(
                        JaException.cancelled(reason == null ? "Command execution cancelled" : reason));
                return;
            }

            BoundedStreamCollector stdoutCollector = new BoundedStreamCollector(policy.maxCommandOutputBytes());
            BoundedStreamCollector stderrCollector = new BoundedStreamCollector(policy.maxCommandOutputBytes());
            Thread stdoutThread = Thread.ofVirtual()
                    .name("ja-workspace-stdout")
                    .start(() -> stdoutCollector.drain(started.getInputStream()));
            Thread stderrThread = Thread.ofVirtual()
                    .name("ja-workspace-stderr")
                    .start(() -> stderrCollector.drain(started.getErrorStream()));

            boolean finished = started.waitFor(TimeUnit.NANOSECONDS.convert(timeout), TimeUnit.NANOSECONDS);
            boolean cancelled = token.isCancelled();
            boolean timedOut = !finished && !cancelled;

            if (!finished || cancelled) {
                destroyProcessTree(started);
                started.waitFor(DESTROY_WAIT_SECONDS, TimeUnit.SECONDS);
            }

            boolean stdoutDone = joinQuietly(stdoutThread, DRAIN_JOIN_TIMEOUT_MILLIS);
            boolean stderrDone = joinQuietly(stderrThread, DRAIN_JOIN_TIMEOUT_MILLIS);
            if (!stdoutDone || !stderrDone) {
                closeProcessStreams(started);
                if (!stdoutDone) {
                    joinQuietly(stdoutThread, POST_CLOSE_JOIN_TIMEOUT_MILLIS);
                }
                if (!stderrDone) {
                    joinQuietly(stderrThread, POST_CLOSE_JOIN_TIMEOUT_MILLIS);
                }
            }

            Duration elapsed = Duration.ofNanos(Math.max(0L, System.nanoTime() - startNanos));
            if (cancelled) {
                String reason = token.reason();
                future.completeExceptionally(
                        JaException.cancelled(reason == null ? "Command execution cancelled" : reason));
                return;
            }
            int exitCode = started.isAlive() ? -1 : started.exitValue();
            boolean truncated = stdoutCollector.isTruncated() || stderrCollector.isTruncated();
            future.complete(new CommandResult(
                    exitCode,
                    stdoutCollector.toUtf8String(),
                    stderrCollector.toUtf8String(),
                    timedOut,
                    truncated,
                    elapsed));
        } catch (InterruptedException error) {
            if (process != null) {
                destroyProcessTree(process);
            }
            Thread.currentThread().interrupt();
            future.completeExceptionally(
                    JaException.cancelled("Command execution interrupted", error));
        } catch (IOException error) {
            future.completeExceptionally(
                    WorkspaceException.ioFailure(
                            "Failed to start or execute command '" + request.argv().getFirst() + "'",
                            error));
        } catch (RuntimeException error) {
            if (process != null && process.isAlive()) {
                destroyProcessTree(process);
            }
            future.completeExceptionally(error);
        } finally {
            closeQuietly(cancelRegistration);
        }
    }

    /**
     * Clamps caller-supplied command timeouts to the configured policy ceiling so direct SPI
     * callers can shorten but never exceed {@link WorkspacePolicy#commandTimeout()}.
     */
    static Duration effectiveTimeout(Duration requested, Duration policyCeiling) {
        if (requested == null) {
            return policyCeiling;
        }
        return requested.compareTo(policyCeiling) <= 0 ? requested : policyCeiling;
    }

    /** Closes child stdin immediately so interactive commands fail fast instead of hanging. */
    private static void closeStdin(Process process) {
        try {
            process.getOutputStream().close();
        } catch (IOException ignored) {
            // Child may have exited before stdin was closed.
        }
    }

    /**
     * Iteratively reaps descendants and terminates the root process across bounded passes so
     * subprocesses spawned during teardown cannot survive cancellation or timeout.
     */
    static void destroyProcessTree(Process process) {
        for (int pass = 0; pass < MAX_DESTROY_PASSES; pass++) {
            boolean foundLive = false;
            try {
                List<ProcessHandle> descendants = process.toHandle().descendants().toList();
                for (ProcessHandle descendant : descendants) {
                    if (descendant.isAlive()) {
                        foundLive = true;
                        descendant.destroyForcibly();
                    }
                }
            } catch (RuntimeException ignored) {
                // Best-effort descendant cleanup; proceed to destroy the root process.
            }
            process.destroyForcibly();
            if (!foundLive && !process.isAlive()) {
                break;
            }
            if (pass + 1 < MAX_DESTROY_PASSES) {
                try {
                    Thread.sleep(DESTROY_RETRY_PAUSE_MILLIS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }

    /** Forces child pipe closure so orphaned inherited descriptors cannot keep drainers pinned. */
    private static void closeProcessStreams(Process process) {
        closeStreamQuietly(process.getOutputStream());
        closeStreamQuietly(process.getInputStream());
        closeStreamQuietly(process.getErrorStream());
    }

    /** Closes a process stream ignoring errors from already-closed or broken pipes. */
    private static void closeStreamQuietly(Closeable stream) {
        if (stream == null) {
            return;
        }
        try {
            stream.close();
        } catch (IOException ignored) {
            // Closing pipes during teardown is best-effort.
        }
    }

    /** Waits briefly for a stream drainer and reports whether it exited before the timeout. */
    private static boolean joinQuietly(Thread thread, long timeoutMillis) throws InterruptedException {
        thread.join(timeoutMillis);
        return !thread.isAlive();
    }

    /** Releases the cancellation hook without masking completion outcomes. */
    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (Exception ignored) {
            // Unregistering a cancellation listener must not mask the command result.
        }
    }

    /**
     * Drains an entire process stream to EOF while retaining only up to {@code maxBytes}.
     *
     * <p>Continuing to read past the cap prevents the child process from stalling on a full OS pipe
     * buffer while keeping heap usage strictly bounded.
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
                // Stream closure during forced termination is expected.
            }
        }

        private boolean isTruncated() {
            return truncated.get();
        }

        private String toUtf8String() {
            synchronized (buffer) {
                return buffer.toString(StandardCharsets.UTF_8);
            }
        }
    }
}
