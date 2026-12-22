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

    private static final int DOCKER_CLI_ERROR_EXIT_CODE = 125;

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

    private static final List<String> DAEMON_DISCONNECT_MARKERS = List.of(
            "cannot connect to the docker daemon",
            "error during connect",
            "connection refused",
            "connection reset",
            "broken pipe",
            "unexpected eof",
            "lost connection",
            "daemon is not running",
            "context deadline exceeded",
            "docker.sock");

    /**
     * Minimal reconciliation result returned by {@link #lookupExecution(String, String)}.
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

    DockerCommandExecutor(
            String containerId, DockerSandboxOptions options, DockerCliRunner cliRunner) {
        this.containerId = DockerSandboxOptions.requireSafeCliToken(containerId, "containerId");
        this.options = Objects.requireNonNull(options, "options");
        this.policy = options.policy();
        this.cliRunner = Objects.requireNonNull(cliRunner, "cliRunner");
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
     * {@code JA_EXECUTION_KEY} inside {@code containerId}.
     *
     * <p>This avoids introducing a heavy in-container daemon while enabling operators to confirm
     * whether a timed-out command is still actively running before choosing recovery actions.
     */
    public ExecutionStatus lookupExecution(String targetContainerId, String executionKey) {
        String safeContainerId = DockerSandboxOptions.requireSafeCliToken(
                targetContainerId, "containerId");
        if (executionKey == null || executionKey.isBlank()) {
            throw new IllegalArgumentException("executionKey cannot be blank");
        }
        if (executionKey.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("executionKey cannot contain NUL byte");
        }
        List<String> argv = List.of(
                options.dockerBinary(),
                "exec",
                safeContainerId,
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
        try {
            token.throwIfCancelled();
            String workDir = DockerWorkspaceFiles.resolveContainerPath(
                    options.workspaceDir(), request.workingDirectory());
            String executionKey = request.executionKey();
            if (executionKey != null && executionKey.indexOf('\0') >= 0) {
                throw new IllegalArgumentException("executionKey cannot contain NUL byte");
            }
            Duration timeout = request.timeout() != null
                    ? request.timeout()
                    : policy.commandTimeout();
            List<String> argv = buildExecArgv(workDir, executionKey, request.argv());
            DockerCliRunner.DockerCliResult result = cliRunner.run(
                    argv,
                    new byte[0],
                    timeout,
                    policy.maxCommandOutputBytes(),
                    token);
            if (token.isCancelled()) {
                String reason = token.reason();
                future.completeExceptionally(
                        JaException.cancelled(reason == null ? "Command execution cancelled" : reason));
                return;
            }
            if (result.timedOut()) {
                future.completeExceptionally(new ToolOutcomeUnknownException(
                        "Docker command timed out after " + result.duration().toMillis()
                                + " ms; container side effects may be incomplete"
                                + keySuffix(executionKey)));
                return;
            }
            if (isDaemonDisconnect(result)) {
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
            future.completeExceptionally(error);
        } catch (JaException error) {
            if (error.errorCode() == JaErrorCode.CANCELLED) {
                future.completeExceptionally(error);
                return;
            }
            if (error instanceof WorkspaceException && error.errorCode() == JaErrorCode.INTERNAL_ERROR) {
                future.completeExceptionally(new ToolOutcomeUnknownException(
                        "Docker CLI transport failure during command execution; outcome is unknown"
                                + keySuffix(request.executionKey()),
                        error));
                return;
            }
            future.completeExceptionally(error);
        } catch (UncheckedIOException error) {
            future.completeExceptionally(new ToolOutcomeUnknownException(
                    "Docker CLI I/O failure during command execution; outcome is unknown"
                            + keySuffix(request.executionKey()),
                    error));
        } catch (RuntimeException error) {
            future.completeExceptionally(error);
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

    private static boolean isDaemonDisconnect(DockerCliRunner.DockerCliResult result) {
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
