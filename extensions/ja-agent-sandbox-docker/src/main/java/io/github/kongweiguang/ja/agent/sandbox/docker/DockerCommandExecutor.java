/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.sandbox.docker;

import io.github.kongweiguang.ja.agent.tool.ToolOutcomeUnknownException;
import io.github.kongweiguang.ja.agent.workspace.WorkspaceException;
import io.github.kongweiguang.ja.agent.workspace.WorkspacePolicy;
import io.github.kongweiguang.ja.agent.workspace.command.CommandExecutor;
import io.github.kongweiguang.ja.agent.workspace.command.CommandRequest;
import io.github.kongweiguang.ja.agent.workspace.command.CommandResult;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Container-backed {@link CommandExecutor} invoking {@code docker exec} with direct {@code argv}
 * passing and explicit {@code OUTCOME_UNKNOWN} failure classification.
 *
 * <p>Requests never pass through a host or container shell unless the caller explicitly sets
 * {@code argv[0]} to a shell executable. When a dispatched command times out, loses connection to
 * the Docker daemon, or encounters an ambiguous CLI I/O failure, this executor fails the returned
 * stage with {@link ToolOutcomeUnknownException} so {@code ja-agent-core} records
 * {@code ToolIntentState.OUTCOME_UNKNOWN} instead of falsely treating partial container side effects
 * as a safely failed tool call.
 *
 * <p><strong>Isolation boundary:</strong> Only commands submitted through this executor run inside
 * the container; host JVM {@code @JaTool} Java methods are never migrated into containers.
 *
 * @author kongweiguang
 */
public final class DockerCommandExecutor implements CommandExecutor {
    public static final String EXECUTION_KEY_ENV = "JA_EXECUTION_KEY";

    private static final Logger LOG = LoggerFactory.getLogger(DockerCommandExecutor.class);
    private static final int DOCKER_CLI_ERROR_EXIT_CODE = 125;
    private static final int CONTROL_MAX_OUTPUT_BYTES = 4096;
    private static final Duration KILL_TIMEOUT = Duration.ofSeconds(5L);

    /** Fixed POSIX script checking that a subdirectory resolves strictly under the workspace root. */
    static final String VERIFY_WORKDIR_SCRIPT =
            "set -eu\n"
                    + "target=\"$1\"\n"
                    + "root=\"$2\"\n"
                    + "real=$(readlink -f -- \"$target\" 2>/dev/null) || exit 45\n"
                    + "case \"$real\" in \"$root\"|\"$root\"/*) ;; *) exit 45 ;; esac\n";

    /** Fixed POSIX script checking active container processes for an exact {@code JA_EXECUTION_KEY}. */
    static final String LOOKUP_EXECUTION_SCRIPT =
            "set -eu\n"
                    + "needle=\"JA_EXECUTION_KEY=$1\"\n"
                    + "for envfile in /proc/[0-9]*/environ; do\n"
                    + "  if [ ! -r \"$envfile\" ]; then continue; fi\n"
                    + "  if tr '\\0' '\\n' < \"$envfile\" | grep -Fqx -- \"$needle\"; then\n"
                    + "    echo RUNNING\n"
                    + "    exit 0\n"
                    + "  fi\n"
                    + "done\n"
                    + "echo UNKNOWN\n";

    /**
     * Fixed POSIX script terminating active container processes carrying the exact
     * {@code JA_EXECUTION_KEY}, sending SIGTERM first, escalating to SIGKILL, and verifying via
     * {@code kill -0} that no targeted PID remains alive before returning {@code 0}.
     */
    static final String KILL_EXECUTION_SCRIPT =
            "set -eu\n"
                    + "if [ ! -d /proc ] || [ ! -r /proc/self/environ ]; then exit 1; fi\n"
                    + "needle=\"JA_EXECUTION_KEY=$1\"\n"
                    + "pids=\"\"\n"
                    + "for envfile in /proc/[0-9]*/environ; do\n"
                    + "  if [ ! -r \"$envfile\" ]; then continue; fi\n"
                    + "  pid=${envfile#/proc/}\n"
                    + "  pid=${pid%/environ}\n"
                    + "  if [ \"$pid\" = \"$$\" ]; then continue; fi\n"
                    + "  if tr '\\0' '\\n' < \"$envfile\" | grep -Fqx -- \"$needle\"; then\n"
                    + "    pids=\"$pids $pid\"\n"
                    + "  fi\n"
                    + "done\n"
                    + "if [ -n \"$pids\" ]; then\n"
                    + "  for pid in $pids; do\n"
                    + "    kill -TERM \"$pid\" 2>/dev/null || true\n"
                    + "  done\n"
                    + "  sleep 1\n"
                    + "  for envfile in /proc/[0-9]*/environ; do\n"
                    + "    if [ ! -r \"$envfile\" ]; then continue; fi\n"
                    + "    pid=${envfile#/proc/}\n"
                    + "    pid=${pid%/environ}\n"
                    + "    if [ \"$pid\" = \"$$\" ]; then continue; fi\n"
                    + "    if tr '\\0' '\\n' < \"$envfile\" | grep -Fqx -- \"$needle\"; then\n"
                    + "      case \" $pids \" in\n"
                    + "        *\" $pid \"*) ;;\n"
                    + "        *) pids=\"$pids $pid\" ;;\n"
                    + "      esac\n"
                    + "    fi\n"
                    + "  done\n"
                    + "  for pid in $pids; do\n"
                    + "    if kill -0 \"$pid\" 2>/dev/null; then\n"
                    + "      kill -KILL \"$pid\" 2>/dev/null || true\n"
                    + "    fi\n"
                    + "  done\n"
                    + "  sleep 1\n"
                    + "  for pid in $pids; do\n"
                    + "    if kill -0 \"$pid\" 2>/dev/null; then\n"
                    + "      exit 1\n"
                    + "    fi\n"
                    + "  done\n"
                    + "  for envfile in /proc/[0-9]*/environ; do\n"
                    + "    if [ ! -r \"$envfile\" ]; then continue; fi\n"
                    + "    pid=${envfile#/proc/}\n"
                    + "    pid=${pid%/environ}\n"
                    + "    if [ \"$pid\" = \"$$\" ]; then continue; fi\n"
                    + "    if tr '\\0' '\\n' < \"$envfile\" | grep -Fqx -- \"$needle\"; then\n"
                    + "      if kill -0 \"$pid\" 2>/dev/null; then\n"
                    + "        exit 1\n"
                    + "      fi\n"
                    + "    fi\n"
                    + "  done\n"
                    + "fi\n";

    private static final List<String> DAEMON_DISCONNECT_MARKERS = List.of(
            "cannot connect to the docker daemon",
            "error during connect",
            "connection refused",
            "connection reset",
            "broken pipe",
            "unexpected eof",
            "lost connection",
            "daemon is not running",
            "is the docker daemon running",
            "permission denied while trying to connect",
            "context deadline exceeded");

    /**
     * Minimal reconciliation result returned by {@link #lookupExecution(String)}.
     *
     * <p>Without an in-container sidecar journal, exited processes leave no durable exit record, so
     * absence is intentionally reported as {@link #UNKNOWN} rather than falsely implying success or
     * failure.
     *
     * @author kongweiguang
     */
    public enum ExecutionStatus {
        /** A live process carrying the exact {@code JA_EXECUTION_KEY} was observed in the container. */
        RUNNING,
        /** No matching live process was observed; final outcome cannot be confirmed without a journal. */
        UNKNOWN
    }

    private final String containerId;
    private final DockerSandboxOptions options;
    private final WorkspacePolicy policy;
    private final DockerCliRunner cliRunner;
    private final Runnable onTaint;

    DockerCommandExecutor(
            String containerId, DockerSandboxOptions options, DockerCliRunner cliRunner) {
        this(containerId, options, cliRunner, () -> {
            // Unmanaged executors have no reusable container cache to taint.
        });
    }

    DockerCommandExecutor(
            String containerId,
            DockerSandboxOptions options,
            DockerCliRunner cliRunner,
            Runnable onTaint) {
        this.containerId = DockerSandboxOptions.requireSafeCliToken(containerId, "containerId");
        this.options = Objects.requireNonNull(options, "options");
        this.policy = options.policy();
        this.cliRunner = Objects.requireNonNull(cliRunner, "cliRunner");
        this.onTaint = Objects.requireNonNull(onTaint, "onTaint");
    }

    /** Dispatches {@code request.argv()} directly via {@code docker exec} on a virtual thread. */
    @Override
    public CompletionStage<CommandResult> execute(
            CommandRequest request, CancellationToken cancellation) {
        Objects.requireNonNull(request, "request");
        CancellationToken token = cancellation == null ? CancellationToken.none() : cancellation;
        CompletableFuture<CommandResult> future = new CompletableFuture<>();
        Thread.ofVirtual()
                .name("ja-docker-cmd")
                .start(() -> runCommand(request, token, future));
        return future;
    }

    /**
     * Performs a lightweight, best-effort check for an active process tagged with
     * {@code JA_EXECUTION_KEY} strictly inside this executor's bound container.
     *
     * <p>Binding to {@code this.containerId} prevents callers from probing arbitrary containers
     * on the Docker host while enabling reconciliation of timed-out commands without a sidecar.
     */
    public ExecutionStatus lookupExecution(String executionKey) {
        if (executionKey == null || executionKey.isBlank()) {
            throw new IllegalArgumentException("executionKey cannot be blank");
        }
        if (executionKey.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("executionKey cannot contain NUL byte");
        }
        List<String> argv = List.of(
                options.dockerBinary(),
                "exec",
                containerId,
                "sh",
                "-c",
                LOOKUP_EXECUTION_SCRIPT,
                "--",
                executionKey);
        try {
            DockerCliRunner.DockerCliResult result = cliRunner.run(
                    argv,
                    new byte[0],
                    policy.commandTimeout(),
                    policy.maxCommandOutputBytes(),
                    CancellationToken.none());
            if (result.timedOut() || result.exitCode() != 0) {
                return ExecutionStatus.UNKNOWN;
            }
            return "RUNNING".equals(result.stdoutUtf8().trim())
                    ? ExecutionStatus.RUNNING
                    : ExecutionStatus.UNKNOWN;
        } catch (RuntimeException error) {
            return ExecutionStatus.UNKNOWN;
        }
    }

    private void runCommand(
            CommandRequest request,
            CancellationToken token,
            CompletableFuture<CommandResult> future) {
        boolean dispatched = false;
        String executionKey = request.executionKey();
        try {
            token.throwIfCancelled();
            String workDir = DockerWorkspaceFiles.resolveContainerPath(
                    options.workspaceDir(), request.workingDirectory());
            if (executionKey != null && executionKey.indexOf('\0') >= 0) {
                throw new IllegalArgumentException("executionKey cannot contain NUL byte");
            }
            if (!workDir.equals(options.workspaceDir())) {
                verifyWorkDirConfinement(workDir, token);
                token.throwIfCancelled();
            }
            Duration timeout = effectiveTimeout(request.timeout(), policy.commandTimeout());
            List<String> argv = buildExecArgv(workDir, executionKey, request.argv());
            dispatched = true;
            DockerCliRunner.DockerCliResult result = cliRunner.run(
                    argv,
                    new byte[0],
                    timeout,
                    policy.maxCommandOutputBytes(),
                    token);
            if (token.isCancelled()) {
                // Never trust a best-effort /proc scan as proof that all descendants exited.
                markTainted();
                killExecutionQuietly(executionKey);
                String reason = token.reason();
                future.completeExceptionally(
                        JaException.cancelled(reason == null ? "Command execution cancelled" : reason));
                return;
            }
            if (result.timedOut()) {
                // Never trust a best-effort /proc scan as proof that all descendants exited.
                markTainted();
                killExecutionQuietly(executionKey);
                future.completeExceptionally(new ToolOutcomeUnknownException(
                        "Docker command timed out after " + result.duration().toMillis()
                                + " ms; container side effects may be incomplete"
                                + keySuffix(executionKey)));
                return;
            }
            if (isDaemonDisconnect(result)) {
                // Daemon disconnect leaves in-container execution state unobservable; never reuse.
                markTainted();
                future.completeExceptionally(new ToolOutcomeUnknownException(
                        "Docker daemon connection lost during command execution (exitCode="
                                + result.exitCode() + "); outcome is unknown"
                                + keySuffix(executionKey)
                                + ": " + summarizeError(result.stderrUtf8())));
                return;
            }
            future.complete(new CommandResult(
                    result.exitCode(),
                    result.stdoutUtf8(),
                    result.stderrUtf8(),
                    false,
                    result.truncated(),
                    result.duration()));
        } catch (ToolOutcomeUnknownException error) {
            if (dispatched) {
                markTainted();
            }
            future.completeExceptionally(error);
        } catch (JaException error) {
            if (error.errorCode() == JaErrorCode.CANCELLED) {
                if (dispatched) {
                    // Post-dispatch cancel cannot prove orphaned descendants exited; quarantine container.
                    markTainted();
                    killExecutionQuietly(executionKey);
                }
                future.completeExceptionally(error);
                return;
            }
            if (error instanceof WorkspaceException
                    && (error.errorCode() == JaErrorCode.INTERNAL_ERROR
                            || error.errorCode() == JaErrorCode.TOOL_TIMEOUT)) {
                if (dispatched) {
                    markTainted();
                }
                future.completeExceptionally(new ToolOutcomeUnknownException(
                        "Docker CLI transport failure during command execution; outcome is unknown"
                                + keySuffix(executionKey),
                        error));
                return;
            }
            if (dispatched) {
                markTainted();
            }
            future.completeExceptionally(error);
        } catch (UncheckedIOException error) {
            if (dispatched) {
                markTainted();
            }
            future.completeExceptionally(new ToolOutcomeUnknownException(
                    "Docker CLI I/O failure during command execution; outcome is unknown"
                            + keySuffix(executionKey),
                    error));
        } catch (RuntimeException error) {
            if (dispatched) {
                markTainted();
            }
            future.completeExceptionally(error);
        }
    }

    /**
     * Verifies inside the container that a requested subdirectory resolves strictly within
     * {@code workspaceDir} before {@code docker exec -w} runs, blocking symlink escapes.
     */
    private void verifyWorkDirConfinement(String workDir, CancellationToken token) {
        List<String> argv = List.of(
                options.dockerBinary(),
                "exec",
                containerId,
                "sh",
                "-c",
                VERIFY_WORKDIR_SCRIPT,
                "--",
                workDir,
                options.workspaceDir());
        DockerCliRunner.DockerCliResult result = cliRunner.run(
                argv,
                new byte[0],
                policy.commandTimeout(),
                CONTROL_MAX_OUTPUT_BYTES,
                token);
        if (result.timedOut() || result.exitCode() != 0) {
            throw WorkspaceException.accessDenied(
                    "Working directory escapes workspace root or failed confinement check: " + workDir);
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

    /**
     * Best-effort termination for orphaned in-container processes after CLI timeout or cancel.
     *
     * <p>An empty {@code /proc} scan or exit code {@code 0} is never treated as proof that the
     * container is clean for reuse because descendants can drop/scrub env markers or respawn;
     * callers always taint the container before invoking this cleanup.
     */
    private void killExecutionQuietly(String executionKey) {
        if (executionKey == null || executionKey.isBlank()) {
            return;
        }
        List<String> argv = List.of(
                options.dockerBinary(),
                "exec",
                containerId,
                "sh",
                "-c",
                KILL_EXECUTION_SCRIPT,
                "--",
                executionKey);
        Duration cleanupTimeout = policy.commandTimeout().compareTo(KILL_TIMEOUT) < 0
                ? policy.commandTimeout()
                : KILL_TIMEOUT;
        try {
            DockerCliRunner.DockerCliResult result = cliRunner.run(
                    argv,
                    new byte[0],
                    cleanupTimeout,
                    CONTROL_MAX_OUTPUT_BYTES,
                    CancellationToken.none());
            if (result.timedOut() || result.truncated() || result.exitCode() != 0) {
                LOG.warn(
                        "Termination unconfirmed for executionKey={} in container={} "
                                + "(exitCode={}, timedOut={}, truncated={})",
                        executionKey,
                        containerId,
                        result.exitCode(),
                        result.timedOut(),
                        result.truncated());
            }
        } catch (RuntimeException error) {
            LOG.warn(
                    "Best-effort termination failed for executionKey={} in container={}",
                    executionKey,
                    containerId,
                    error);
        }
    }

    /** Marks the backing container tainted so the provider evicts rather than reuses it. */
    private void markTainted() {
        try {
            onTaint.run();
        } catch (RuntimeException error) {
            LOG.warn("Failed to mark Docker sandbox container {} as tainted", containerId, error);
        }
    }

    private List<String> buildExecArgv(
            String workDir, String executionKey, List<String> commandArgv) {
        List<String> argv = new ArrayList<>(commandArgv.size() + 8);
        argv.add(options.dockerBinary());
        argv.add("exec");
        argv.add("-w");
        argv.add(workDir);
        if (executionKey != null) {
            argv.add("--env");
            argv.add(EXECUTION_KEY_ENV + "=" + executionKey);
        }
        argv.add(containerId);
        argv.addAll(commandArgv);
        return argv;
    }

    /** Shared daemon-disconnect rule reused by file mutations for P1-16 unknown-outcome mapping. */
    static boolean isDaemonDisconnect(DockerCliRunner.DockerCliResult result) {
        if (result.exitCode() == -1) {
            return true;
        }
        if (result.exitCode() != DOCKER_CLI_ERROR_EXIT_CODE) {
            return false;
        }
        String stderr = result.stderrUtf8().toLowerCase(Locale.ROOT);
        for (String marker : DAEMON_DISCONNECT_MARKERS) {
            if (stderr.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    private static String keySuffix(String executionKey) {
        return executionKey == null ? "" : " (executionKey=" + executionKey + ")";
    }

    private static String summarizeError(String stderr) {
        if (stderr == null) {
            return "";
        }
        String trimmed = stderr.trim();
        return trimmed.length() > 512 ? trimmed.substring(0, 512) + "..." : trimmed;
    }
}
