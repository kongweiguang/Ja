/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.sandbox.docker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.tool.ToolOutcomeUnknownException;
import io.github.kongweiguang.ja.agent.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.agent.workspace.WorkspaceException;
import io.github.kongweiguang.ja.agent.workspace.WorkspaceProvider;
import io.github.kongweiguang.ja.agent.workspace.command.CommandRequest;
import io.github.kongweiguang.ja.agent.workspace.command.CommandResult;
import io.github.kongweiguang.ja.agent.workspace.tool.ExecuteCommandTool;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JsonArray;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.json.JsonValue;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link DockerCommandExecutor} direct argv dispatch, cancellation, and
 * {@link ToolOutcomeUnknownException} propagation.
 *
 * @author kongweiguang
 */
class DockerCommandExecutorTest {
    @Test
    void passesArgvDirectlyWithWorkingDirAndExecutionKey() {
        List<List<String>> calls = new ArrayList<>();
        DockerCommandExecutor executor = createExecutor((argv, stdin, timeout, maxBytes, cancel) -> {
            calls.add(List.copyOf(argv));
            if (argv.contains(DockerCommandExecutor.VERIFY_WORKDIR_SCRIPT)) {
                return new DockerCliRunner.DockerCliResult(
                        0, new byte[0], new byte[0], false, false, Duration.ofMillis(1L));
            }
            return new DockerCliRunner.DockerCliResult(
                    0,
                    "ok\n".getBytes(StandardCharsets.UTF_8),
                    new byte[0],
                    false,
                    false,
                    Duration.ofMillis(5L));
        });

        CommandRequest request = new CommandRequest(
                List.of("echo", "$(id); rm -rf /"),
                "sub/dir",
                Duration.ofSeconds(10L),
                "exec-key-42");
        CommandResult result = executor.execute(request, CancellationToken.none())
                .toCompletableFuture()
                .join();

        assertEquals(0, result.exitCode());
        assertEquals("ok\n", result.stdout());
        assertFalse(result.timedOut());
        assertEquals(2, calls.size());
        assertEquals(
                List.of(
                        "docker",
                        "exec",
                        "cid-1",
                        "sh",
                        "-c",
                        DockerCommandExecutor.VERIFY_WORKDIR_SCRIPT,
                        "--",
                        "/workspace/sub/dir",
                        "/workspace"),
                calls.get(0));
        assertEquals(
                List.of(
                        "docker",
                        "exec",
                        "-w",
                        "/workspace/sub/dir",
                        "--env",
                        "JA_EXECUTION_KEY=exec-key-42",
                        "cid-1",
                        "echo",
                        "$(id); rm -rf /"),
                calls.get(1));
    }

    @Test
    void rejectsSymlinkEscapingWorkingDirectoryBeforeDispatchingCommand() {
        List<List<String>> calls = new ArrayList<>();
        DockerCommandExecutor executor = createExecutor((argv, stdin, timeout, maxBytes, cancel) -> {
            calls.add(List.copyOf(argv));
            return new DockerCliRunner.DockerCliResult(
                    45, new byte[0], new byte[0], false, false, Duration.ofMillis(1L));
        });

        CommandRequest request = new CommandRequest(List.of("ls"), "escape-link", null, "exec-link");
        CompletionException error = assertThrows(
                CompletionException.class,
                () -> executor.execute(request, CancellationToken.none()).toCompletableFuture().join());
        WorkspaceException cause = assertInstanceOf(WorkspaceException.class, error.getCause());
        assertEquals(JaErrorCode.EXECUTION_REJECTED, cause.errorCode());
        assertEquals(1, calls.size());
        assertTrue(calls.getFirst().contains(DockerCommandExecutor.VERIFY_WORKDIR_SCRIPT));
    }

    @Test
    void blankWorkingDirectorySkipsSubdirConfinementCheck() {
        List<List<String>> calls = new ArrayList<>();
        DockerCommandExecutor executor = createExecutor((argv, stdin, timeout, maxBytes, cancel) -> {
            calls.add(List.copyOf(argv));
            return new DockerCliRunner.DockerCliResult(
                    0, "ok".getBytes(StandardCharsets.UTF_8), new byte[0], false, false, Duration.ZERO);
        });

        executor.execute(new CommandRequest(List.of("pwd"), "", null, "exec-root"), CancellationToken.none())
                .toCompletableFuture()
                .join();
        assertEquals(1, calls.size());
    }

    @Test
    void rejectsEscapingWorkingDirectoryBeforeInvokingDocker() {
        AtomicBoolean called = new AtomicBoolean(false);
        DockerCommandExecutor executor = createExecutor((argv, stdin, timeout, maxBytes, cancel) -> {
            called.set(true);
            return new DockerCliRunner.DockerCliResult(
                    0, new byte[0], new byte[0], false, false, Duration.ZERO);
        });

        CommandRequest request = new CommandRequest(List.of("ls"), "../outside", null, "exec-1");
        CompletionException error = assertThrows(
                CompletionException.class,
                () -> executor.execute(request, CancellationToken.none()).toCompletableFuture().join());
        assertInstanceOf(WorkspaceException.class, error.getCause());
        assertFalse(called.get());
    }

    @Test
    void propagatesCancellationWithoutConvertingToErrorResult() {
        TestCancellationToken token = new TestCancellationToken();
        token.cancel("user stopped");
        DockerCommandExecutor executor = createExecutor((argv, stdin, timeout, maxBytes, cancel) -> {
            throw new AssertionError("Should not dispatch cancelled command");
        });

        CommandRequest request = new CommandRequest(List.of("sleep", "5"), "", null, "exec-cancel");
        CompletionException error = assertThrows(
                CompletionException.class,
                () -> executor.execute(request, token).toCompletableFuture().join());
        JaException cause = assertInstanceOf(JaException.class, error.getCause());
        assertEquals(JaErrorCode.CANCELLED, cause.errorCode());
    }

    @Test
    void timeoutAndDaemonDisconnectThrowToolOutcomeUnknownException() {
        DockerCommandExecutor timedOut = createExecutor((argv, stdin, timeout, maxBytes, cancel) ->
                new DockerCliRunner.DockerCliResult(
                        -1, new byte[0], new byte[0], true, false, Duration.ofSeconds(3L)));
        CompletionException timeoutError = assertThrows(
                CompletionException.class,
                () -> timedOut.execute(new CommandRequest(List.of("make"), "", null, "ek-to"), CancellationToken.none())
                        .toCompletableFuture()
                        .join());
        assertInstanceOf(ToolOutcomeUnknownException.class, timeoutError.getCause());

        DockerCommandExecutor disconnected = createExecutor((argv, stdin, timeout, maxBytes, cancel) ->
                new DockerCliRunner.DockerCliResult(
                        125,
                        new byte[0],
                        "Cannot connect to the Docker daemon at unix:///var/run/docker.sock".getBytes(StandardCharsets.UTF_8),
                        false,
                        false,
                        Duration.ofMillis(20L)));
        CompletionException disconnectError = assertThrows(
                CompletionException.class,
                () -> disconnected.execute(
                                new CommandRequest(List.of("make"), "", null, "ek-disc"),
                                CancellationToken.none())
                        .toCompletableFuture()
                        .join());
        assertInstanceOf(ToolOutcomeUnknownException.class, disconnectError.getCause());

        DockerCommandExecutor ioFail = createExecutor((argv, stdin, timeout, maxBytes, cancel) -> {
            throw WorkspaceException.ioFailure("broken pipe", new IOException("pipe closed"));
        });
        CompletionException ioError = assertThrows(
                CompletionException.class,
                () -> ioFail.execute(
                                new CommandRequest(List.of("make"), "", null, "ek-io"),
                                CancellationToken.none())
                        .toCompletableFuture()
                        .join());
        assertInstanceOf(ToolOutcomeUnknownException.class, ioError.getCause());
    }

    @Test
    void daemonDisconnectIsNotSwallowedIntoToolResultErrorByExecuteCommandTool() {
        DockerCliRunner fake = (argv, stdin, timeout, maxBytes, cancel) -> {
            if ("run".equals(argv.get(1))) {
                return new DockerCliRunner.DockerCliResult(
                        0, "cid-live\n".getBytes(StandardCharsets.UTF_8), new byte[0], false, false, Duration.ZERO);
            }
            if ("exec".equals(argv.get(1))) {
                return new DockerCliRunner.DockerCliResult(
                        125,
                        new byte[0],
                        "error during connect: connection reset by peer".getBytes(StandardCharsets.UTF_8),
                        false,
                        false,
                        Duration.ofMillis(10L));
            }
            return new DockerCliRunner.DockerCliResult(
                    0, new byte[0], new byte[0], false, false, Duration.ZERO);
        };

        DockerSandboxOptions options = DockerSandboxOptions.builder("alpine:3.20").build();
        try (WorkspaceProvider provider = new DockerWorkspaceProvider(options, fake)) {
            ExecuteCommandTool tool = new ExecuteCommandTool(provider);
            SessionKey sessionKey = new SessionKey("t1", "u1", "s1");
            ToolCallContext context = new ToolCallContext(
                    sessionKey,
                    RunKey.of(sessionKey, "run-1"),
                    "call-1",
                    "exec-1",
                    0,
                    CancellationToken.none(),
                    ToolUpdateSink.noop());
            JsonObject args = JsonObject.builder()
                    .put("argv", JsonArray.of(JsonValue.of("echo"), JsonValue.of("hi")))
                    .build();

            CompletionException error = assertThrows(
                    CompletionException.class,
                    () -> tool.execute(context, args, CancellationToken.none(), ToolUpdateSink.noop())
                            .toCompletableFuture()
                            .join());
            assertInstanceOf(ToolOutcomeUnknownException.class, error.getCause());
        }
    }

    @Test
    void lookupExecutionReportsRunningOrUnknownUsingPositionalParameter() {
        AtomicReference<List<String>> captured = new AtomicReference<>();
        DockerCommandExecutor running = createExecutor((argv, stdin, timeout, maxBytes, cancel) -> {
            captured.set(List.copyOf(argv));
            return new DockerCliRunner.DockerCliResult(
                    0,
                    "RUNNING\n".getBytes(StandardCharsets.UTF_8),
                    new byte[0],
                    false,
                    false,
                    Duration.ofMillis(2L));
        });
        assertEquals(
                DockerCommandExecutor.ExecutionStatus.RUNNING,
                running.lookupExecution("exec-key$(id)"));
        List<String> argv = captured.get();
        assertEquals("cid-1", argv.get(2));
        int scriptIdx = argv.indexOf("-c") + 1;
        assertEquals(DockerCommandExecutor.LOOKUP_EXECUTION_SCRIPT, argv.get(scriptIdx));
        assertFalse(argv.get(scriptIdx).contains("$(id)"));
        assertEquals("--", argv.get(scriptIdx + 1));
        assertEquals("exec-key$(id)", argv.get(scriptIdx + 2));

        DockerCommandExecutor absent = createExecutor((a, stdin, timeout, maxBytes, cancel) ->
                new DockerCliRunner.DockerCliResult(
                        0, "UNKNOWN\n".getBytes(StandardCharsets.UTF_8), new byte[0], false, false, Duration.ZERO));
        assertEquals(
                DockerCommandExecutor.ExecutionStatus.UNKNOWN,
                absent.lookupExecution("exec-missing"));

        DockerCommandExecutor errored = createExecutor((a, stdin, timeout, maxBytes, cancel) ->
                new DockerCliRunner.DockerCliResult(
                        125, new byte[0], "daemon down".getBytes(StandardCharsets.UTF_8), false, false, Duration.ZERO));
        assertEquals(
                DockerCommandExecutor.ExecutionStatus.UNKNOWN,
                errored.lookupExecution("exec-err"));
    }

    @Test
    void timeoutAndPostDispatchCancelTriggerBestEffortKillWithoutMaskingPrimaryError() {
        List<List<String>> calls = new ArrayList<>();
        DockerCommandExecutor timedOut = createExecutor((argv, stdin, timeout, maxBytes, cancel) -> {
            calls.add(List.copyOf(argv));
            if (argv.contains(DockerCommandExecutor.KILL_EXECUTION_SCRIPT)) {
                throw new RuntimeException("kill failed");
            }
            return new DockerCliRunner.DockerCliResult(
                    -1, new byte[0], new byte[0], true, false, Duration.ofSeconds(2L));
        });
        CompletionException timeoutErr = assertThrows(
                CompletionException.class,
                () -> timedOut.execute(new CommandRequest(List.of("sleep", "60"), "", null, "ek-kill-to"),
                                CancellationToken.none())
                        .toCompletableFuture()
                        .join());
        assertInstanceOf(ToolOutcomeUnknownException.class, timeoutErr.getCause());
        assertEquals(2, calls.size());
        List<String> killArgv = calls.get(1);
        assertEquals("cid-1", killArgv.get(2));
        assertEquals(DockerCommandExecutor.KILL_EXECUTION_SCRIPT, killArgv.get(5));
        assertEquals("--", killArgv.get(6));
        assertEquals("ek-kill-to", killArgv.get(7));

        calls.clear();
        TestCancellationToken token = new TestCancellationToken();
        DockerCommandExecutor cancelled = createExecutor((argv, stdin, timeout, maxBytes, cancel) -> {
            calls.add(List.copyOf(argv));
            if (argv.contains(DockerCommandExecutor.KILL_EXECUTION_SCRIPT)) {
                return new DockerCliRunner.DockerCliResult(
                        0, new byte[0], new byte[0], false, false, Duration.ZERO);
            }
            token.cancel("cancelled mid-run");
            throw JaException.cancelled("cancelled mid-run");
        });
        CompletionException cancelErr = assertThrows(
                CompletionException.class,
                () -> cancelled.execute(new CommandRequest(List.of("sleep", "60"), "", null, "ek-kill-c"), token)
                        .toCompletableFuture()
                        .join());
        JaException cancelCause = assertInstanceOf(JaException.class, cancelErr.getCause());
        assertEquals(JaErrorCode.CANCELLED, cancelCause.errorCode());
        assertEquals(2, calls.size());
        assertTrue(calls.get(1).contains(DockerCommandExecutor.KILL_EXECUTION_SCRIPT));
    }

    @Test
    void isDaemonDisconnectTightensExit125Matching() {
        assertTrue(DockerCommandExecutor.isDaemonDisconnect(
                new DockerCliRunner.DockerCliResult(-1, new byte[0], new byte[0], false, false, Duration.ZERO)));
        assertTrue(DockerCommandExecutor.isDaemonDisconnect(
                new DockerCliRunner.DockerCliResult(
                        125,
                        new byte[0],
                        "permission denied while trying to connect to socket".getBytes(StandardCharsets.UTF_8),
                        false,
                        false,
                        Duration.ZERO)));
        assertFalse(DockerCommandExecutor.isDaemonDisconnect(
                new DockerCliRunner.DockerCliResult(
                        125,
                        new byte[0],
                        "unknown flag: --bad docker.sock".getBytes(StandardCharsets.UTF_8),
                        false,
                        false,
                        Duration.ZERO)));
    }

    @Test
    void clampsRequestedTimeoutToPolicyCeiling() {
        List<Duration> observedTimeouts = new ArrayList<>();
        DockerSandboxOptions options = DockerSandboxOptions.builder("alpine:3.20")
                .policy(io.github.kongweiguang.ja.agent.workspace.WorkspacePolicy.builder()
                        .allowCommands(true)
                        .commandTimeout(Duration.ofSeconds(5L))
                        .build())
                .build();
        DockerCommandExecutor executor = new DockerCommandExecutor(
                "cid-1",
                options,
                (argv, stdin, timeout, maxBytes, cancel) -> {
                    observedTimeouts.add(timeout);
                    return new DockerCliRunner.DockerCliResult(
                            0, new byte[0], new byte[0], false, false, Duration.ofMillis(1L));
                });

        executor.execute(new CommandRequest(List.of("echo", "1"), "", Duration.ofSeconds(60L), "k1"),
                CancellationToken.none()).toCompletableFuture().join();
        executor.execute(new CommandRequest(List.of("echo", "2"), "", Duration.ofSeconds(2L), "k2"),
                CancellationToken.none()).toCompletableFuture().join();
        executor.execute(new CommandRequest(List.of("echo", "3"), "", null, "k3"),
                CancellationToken.none()).toCompletableFuture().join();

        assertEquals(
                List.of(Duration.ofSeconds(5L), Duration.ofSeconds(2L), Duration.ofSeconds(5L)),
                observedTimeouts);
    }

    @Test
    void taintsContainerUnconditionallyOnTimeoutAndPostDispatchCancelEvenWhenKillExitsZero() {
        AtomicBoolean taintedOnTimeout = new AtomicBoolean(false);
        AtomicBoolean killAttemptedOnTimeout = new AtomicBoolean(false);
        DockerSandboxOptions options = DockerSandboxOptions.builder("alpine:3.20").build();
        DockerCommandExecutor timedOut = new DockerCommandExecutor(
                "cid-1",
                options,
                (argv, stdin, timeout, maxBytes, cancel) -> {
                    if (argv.contains(DockerCommandExecutor.KILL_EXECUTION_SCRIPT)) {
                        killAttemptedOnTimeout.set(true);
                        // Empty PID scan exiting 0 must NOT prevent tainting/quarantine.
                        return new DockerCliRunner.DockerCliResult(
                                0, new byte[0], new byte[0], false, false, Duration.ZERO);
                    }
                    return new DockerCliRunner.DockerCliResult(
                            -1, new byte[0], new byte[0], true, false, Duration.ofSeconds(2L));
                },
                () -> taintedOnTimeout.set(true));
        CompletionException timeoutErr = assertThrows(
                CompletionException.class,
                () -> timedOut.execute(new CommandRequest(List.of("sleep", "60"), "", null, "ek-ok"),
                                CancellationToken.none())
                        .toCompletableFuture()
                        .join());
        assertInstanceOf(ToolOutcomeUnknownException.class, timeoutErr.getCause());
        assertTrue(killAttemptedOnTimeout.get());
        assertTrue(taintedOnTimeout.get());

        // Post-dispatch cancel returning a result with cancelled token also taints unconditionally.
        AtomicBoolean taintedOnCancelReturn = new AtomicBoolean(false);
        AtomicBoolean killAttemptedOnCancelReturn = new AtomicBoolean(false);
        TestCancellationToken returnToken = new TestCancellationToken();
        DockerCommandExecutor cancelReturn = new DockerCommandExecutor(
                "cid-1",
                options,
                (argv, stdin, timeout, maxBytes, cancel) -> {
                    if (argv.contains(DockerCommandExecutor.KILL_EXECUTION_SCRIPT)) {
                        killAttemptedOnCancelReturn.set(true);
                        return new DockerCliRunner.DockerCliResult(
                                0, new byte[0], new byte[0], false, false, Duration.ZERO);
                    }
                    returnToken.cancel("stopped");
                    return new DockerCliRunner.DockerCliResult(
                            130, new byte[0], new byte[0], false, false, Duration.ofMillis(10L));
                },
                () -> taintedOnCancelReturn.set(true));
        CompletionException cancelReturnErr = assertThrows(
                CompletionException.class,
                () -> cancelReturn.execute(new CommandRequest(List.of("sleep", "60"), "", null, "ek-cret"),
                                returnToken)
                        .toCompletableFuture()
                        .join());
        assertEquals(JaErrorCode.CANCELLED, assertInstanceOf(JaException.class, cancelReturnErr.getCause()).errorCode());
        assertTrue(killAttemptedOnCancelReturn.get());
        assertTrue(taintedOnCancelReturn.get());

        // Post-dispatch cancel throwing CANCELLED also taints even when kill script exits 0.
        AtomicBoolean taintedOnCancelThrow = new AtomicBoolean(false);
        AtomicBoolean killAttemptedOnCancelThrow = new AtomicBoolean(false);
        TestCancellationToken throwToken = new TestCancellationToken();
        DockerCommandExecutor cancelThrow = new DockerCommandExecutor(
                "cid-1",
                options,
                (argv, stdin, timeout, maxBytes, cancel) -> {
                    if (argv.contains(DockerCommandExecutor.KILL_EXECUTION_SCRIPT)) {
                        killAttemptedOnCancelThrow.set(true);
                        return new DockerCliRunner.DockerCliResult(
                                0, new byte[0], new byte[0], false, false, Duration.ZERO);
                    }
                    throwToken.cancel("aborted");
                    throw JaException.cancelled("aborted");
                },
                () -> taintedOnCancelThrow.set(true));
        CompletionException cancelThrowErr = assertThrows(
                CompletionException.class,
                () -> cancelThrow.execute(new CommandRequest(List.of("sleep", "60"), "", null, "ek-cthrow"),
                                throwToken)
                        .toCompletableFuture()
                        .join());
        assertEquals(JaErrorCode.CANCELLED, assertInstanceOf(JaException.class, cancelThrowErr.getCause()).errorCode());
        assertTrue(killAttemptedOnCancelThrow.get());
        assertTrue(taintedOnCancelThrow.get());

        AtomicBoolean taintedOnFailedKill = new AtomicBoolean(false);
        DockerCommandExecutor failed = new DockerCommandExecutor(
                "cid-1",
                options,
                (argv, stdin, timeout, maxBytes, cancel) -> {
                    if (argv.contains(DockerCommandExecutor.KILL_EXECUTION_SCRIPT)) {
                        return new DockerCliRunner.DockerCliResult(
                                1, new byte[0], new byte[0], false, false, Duration.ZERO);
                    }
                    return new DockerCliRunner.DockerCliResult(
                            -1, new byte[0], new byte[0], true, false, Duration.ofSeconds(2L));
                },
                () -> taintedOnFailedKill.set(true));
        assertThrows(
                CompletionException.class,
                () -> failed.execute(new CommandRequest(List.of("sleep", "60"), "", null, "ek-fail"),
                                CancellationToken.none())
                        .toCompletableFuture()
                        .join());
        assertTrue(taintedOnFailedKill.get());
    }

    @Test
    void stubbornSurvivingProcessTaintsContainerAndScriptVerifiesKillZero() {
        String script = DockerCommandExecutor.KILL_EXECUTION_SCRIPT;
        assertTrue(script.contains("kill -0 \"$pid\""));
        assertTrue(script.contains("exit 1"));
        assertTrue(script.contains("kill -TERM"));
        assertTrue(script.contains("kill -KILL"));
        assertTrue(script.contains("/proc/self/environ"));

        DockerSandboxOptions options = DockerSandboxOptions.builder("alpine:3.20").build();

        // Non-zero exit code from kill script (surviving PID still answers kill -0).
        AtomicBoolean taintedOnSurvivor = new AtomicBoolean(false);
        DockerCommandExecutor survivor = new DockerCommandExecutor(
                "cid-1",
                options,
                (argv, stdin, timeout, maxBytes, cancel) -> {
                    if (argv.contains(DockerCommandExecutor.KILL_EXECUTION_SCRIPT)) {
                        return new DockerCliRunner.DockerCliResult(
                                1, new byte[0], new byte[0], false, false, Duration.ofSeconds(2L));
                    }
                    return new DockerCliRunner.DockerCliResult(
                            -1, new byte[0], new byte[0], true, false, Duration.ofSeconds(2L));
                },
                () -> taintedOnSurvivor.set(true));
        CompletionException survivorErr = assertThrows(
                CompletionException.class,
                () -> survivor.execute(new CommandRequest(List.of("sleep", "60"), "", null, "ek-surv"),
                                CancellationToken.none())
                        .toCompletableFuture()
                        .join());
        assertInstanceOf(ToolOutcomeUnknownException.class, survivorErr.getCause());
        assertTrue(taintedOnSurvivor.get());

        // Timeout during kill verification taints container.
        AtomicBoolean taintedOnKillTimeout = new AtomicBoolean(false);
        DockerCommandExecutor killTimeout = new DockerCommandExecutor(
                "cid-1",
                options,
                (argv, stdin, timeout, maxBytes, cancel) -> {
                    if (argv.contains(DockerCommandExecutor.KILL_EXECUTION_SCRIPT)) {
                        return new DockerCliRunner.DockerCliResult(
                                -1, new byte[0], new byte[0], true, false, Duration.ofSeconds(5L));
                    }
                    return new DockerCliRunner.DockerCliResult(
                            -1, new byte[0], new byte[0], true, false, Duration.ofSeconds(2L));
                },
                () -> taintedOnKillTimeout.set(true));
        assertThrows(
                CompletionException.class,
                () -> killTimeout.execute(new CommandRequest(List.of("sleep", "60"), "", null, "ek-kto"),
                                CancellationToken.none())
                        .toCompletableFuture()
                        .join());
        assertTrue(taintedOnKillTimeout.get());

        // Truncated kill verification output taints container.
        AtomicBoolean taintedOnTruncatedKill = new AtomicBoolean(false);
        DockerCommandExecutor truncatedKill = new DockerCommandExecutor(
                "cid-1",
                options,
                (argv, stdin, timeout, maxBytes, cancel) -> {
                    if (argv.contains(DockerCommandExecutor.KILL_EXECUTION_SCRIPT)) {
                        return new DockerCliRunner.DockerCliResult(
                                0, new byte[0], new byte[0], false, true, Duration.ZERO);
                    }
                    return new DockerCliRunner.DockerCliResult(
                            -1, new byte[0], new byte[0], true, false, Duration.ofSeconds(2L));
                },
                () -> taintedOnTruncatedKill.set(true));
        assertThrows(
                CompletionException.class,
                () -> truncatedKill.execute(new CommandRequest(List.of("sleep", "60"), "", null, "ek-ktrunc"),
                                CancellationToken.none())
                        .toCompletableFuture()
                        .join());
        assertTrue(taintedOnTruncatedKill.get());

        // Post-dispatch cancel with failed termination verification taints container.
        AtomicBoolean taintedOnCancelSurvivor = new AtomicBoolean(false);
        TestCancellationToken token = new TestCancellationToken();
        DockerCommandExecutor cancelSurvivor = new DockerCommandExecutor(
                "cid-1",
                options,
                (argv, stdin, timeout, maxBytes, cancel) -> {
                    if (argv.contains(DockerCommandExecutor.KILL_EXECUTION_SCRIPT)) {
                        return new DockerCliRunner.DockerCliResult(
                                1, new byte[0], new byte[0], false, false, Duration.ZERO);
                    }
                    token.cancel("stop");
                    throw JaException.cancelled("stop");
                },
                () -> taintedOnCancelSurvivor.set(true));
        CompletionException cancelErr = assertThrows(
                CompletionException.class,
                () -> cancelSurvivor.execute(new CommandRequest(List.of("sleep", "60"), "", null, "ek-csurv"), token)
                        .toCompletableFuture()
                        .join());
        assertEquals(JaErrorCode.CANCELLED, assertInstanceOf(JaException.class, cancelErr.getCause()).errorCode());
        assertTrue(taintedOnCancelSurvivor.get());
    }

    @Test
    void daemonDisconnectAndExecTransportFailuresTaintContainer() {
        DockerSandboxOptions options = DockerSandboxOptions.builder("alpine:3.20").build();

        // Exit 125 daemon disconnect.
        AtomicInteger taints = new AtomicInteger();
        DockerCommandExecutor disconnect125 = new DockerCommandExecutor(
                "cid-1",
                options,
                (argv, stdin, timeout, maxBytes, cancel) -> new DockerCliRunner.DockerCliResult(
                        125,
                        new byte[0],
                        "Cannot connect to the Docker daemon".getBytes(StandardCharsets.UTF_8),
                        false,
                        false,
                        Duration.ofMillis(10L)),
                taints::incrementAndGet);
        CompletionException discErr = assertThrows(
                CompletionException.class,
                () -> disconnect125.execute(new CommandRequest(List.of("make"), "", null, "ek-d125"),
                                CancellationToken.none())
                        .toCompletableFuture()
                        .join());
        assertInstanceOf(ToolOutcomeUnknownException.class, discErr.getCause());
        assertEquals(1, taints.get());

        // Exit -1 daemon disconnect.
        DockerCommandExecutor disconnectMinusOne = new DockerCommandExecutor(
                "cid-1",
                options,
                (argv, stdin, timeout, maxBytes, cancel) -> new DockerCliRunner.DockerCliResult(
                        -1, new byte[0], new byte[0], false, false, Duration.ofMillis(10L)),
                taints::incrementAndGet);
        CompletionException minusOneErr = assertThrows(
                CompletionException.class,
                () -> disconnectMinusOne.execute(new CommandRequest(List.of("make"), "", null, "ek-dm1"),
                                CancellationToken.none())
                        .toCompletableFuture()
                        .join());
        assertInstanceOf(ToolOutcomeUnknownException.class, minusOneErr.getCause());
        assertEquals(2, taints.get());

        // WorkspaceException I/O failure while command ran.
        DockerCommandExecutor ioFailure = new DockerCommandExecutor(
                "cid-1",
                options,
                (argv, stdin, timeout, maxBytes, cancel) -> {
                    throw WorkspaceException.ioFailure("broken pipe", new IOException("pipe closed"));
                },
                taints::incrementAndGet);
        CompletionException ioErr = assertThrows(
                CompletionException.class,
                () -> ioFailure.execute(new CommandRequest(List.of("make"), "", null, "ek-io"),
                                CancellationToken.none())
                        .toCompletableFuture()
                        .join());
        assertInstanceOf(ToolOutcomeUnknownException.class, ioErr.getCause());
        assertEquals(3, taints.get());

        // UncheckedIOException while command ran.
        DockerCommandExecutor uncheckedIo = new DockerCommandExecutor(
                "cid-1",
                options,
                (argv, stdin, timeout, maxBytes, cancel) -> {
                    throw new UncheckedIOException(new IOException("socket reset"));
                },
                taints::incrementAndGet);
        CompletionException uioErr = assertThrows(
                CompletionException.class,
                () -> uncheckedIo.execute(new CommandRequest(List.of("make"), "", null, "ek-uio"),
                                CancellationToken.none())
                        .toCompletableFuture()
                        .join());
        assertInstanceOf(ToolOutcomeUnknownException.class, uioErr.getCause());
        assertEquals(4, taints.get());

        // WorkspaceException timeout while command ran.
        DockerCommandExecutor wsTimeout = new DockerCommandExecutor(
                "cid-1",
                options,
                (argv, stdin, timeout, maxBytes, cancel) -> {
                    throw WorkspaceException.commandTimeout("exec timed out", null);
                },
                taints::incrementAndGet);
        CompletionException wsToErr = assertThrows(
                CompletionException.class,
                () -> wsTimeout.execute(new CommandRequest(List.of("make"), "", null, "ek-wsto"),
                                CancellationToken.none())
                        .toCompletableFuture()
                        .join());
        assertInstanceOf(ToolOutcomeUnknownException.class, wsToErr.getCause());
        assertEquals(5, taints.get());
    }

    private static DockerCommandExecutor createExecutor(DockerCliRunner runner) {
        DockerSandboxOptions options = DockerSandboxOptions.builder("alpine:3.20").build();
        return new DockerCommandExecutor("cid-1", options, runner);
    }

    private static final class TestCancellationToken implements CancellationToken {
        private volatile boolean cancelled;
        private volatile String reason;

        private void cancel(String why) {
            this.reason = why;
            this.cancelled = true;
        }

        @Override
        public boolean isCancelled() {
            return cancelled;
        }

        @Override
        public String reason() {
            return reason;
        }

        @Override
        public AutoCloseable onCancel(Runnable callback) {
            if (cancelled) {
                callback.run();
            }
            return () -> {
                // Test stub retains no registrations.
            };
        }
    }
}
