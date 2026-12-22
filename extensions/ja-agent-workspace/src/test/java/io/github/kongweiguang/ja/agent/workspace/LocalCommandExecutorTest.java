/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.agent.workspace.command.CommandExecutor;
import io.github.kongweiguang.ja.agent.workspace.command.CommandRequest;
import io.github.kongweiguang.ja.agent.workspace.command.CommandResult;
import io.github.kongweiguang.ja.agent.workspace.file.FileContent;
import io.github.kongweiguang.ja.agent.workspace.local.LocalWorkspaceProvider;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for shell-free {@code LocalCommandExecutor} execution, working directory, truncation,
 * and timeout termination.
 *
 * @author kongweiguang
 */
class LocalCommandExecutorTest {
    @TempDir
    Path tempDir;

    @Test
    void executesShellFreeJavaVersionInIsolatedWorkingDirectory() throws Exception {
        WorkspacePolicy policy = WorkspacePolicy.builder()
                .allowCommands(true)
                .commandTimeout(Duration.ofSeconds(15L))
                .build();
        LocalWorkspaceProvider provider = LocalWorkspaceProvider.sandboxed(tempDir.resolve("cmd-basic"), policy);
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();

        try (Workspace ws = provider.acquire(context(), CancellationToken.none())) {
            ws.files().write("subdir/marker.txt", FileContent.ofUtf8("ok"), CancellationToken.none());
            CommandExecutor executor = ws.commands().orElseThrow();

            CommandResult result = executor.execute(
                    new CommandRequest(List.of(javaBin, "-version"), "subdir", Duration.ofSeconds(10L), "k1"),
                    CancellationToken.none())
                    .toCompletableFuture()
                    .get(15L, TimeUnit.SECONDS);

            assertEquals(0, result.exitCode());
            assertFalse(result.timedOut());
            assertFalse(result.truncated());
            String combined = result.stdout() + result.stderr();
            assertTrue(combined.contains("version"), () -> "Unexpected java -version output: " + combined);
        }
    }

    @Test
    void truncatesLargeOutputWithoutDeadlocking() throws Exception {
        WorkspacePolicy policy = WorkspacePolicy.builder()
                .allowCommands(true)
                .maxCommandOutputBytes(128)
                .commandTimeout(Duration.ofSeconds(15L))
                .build();
        LocalWorkspaceProvider provider = LocalWorkspaceProvider.sandboxed(tempDir.resolve("cmd-trunc"), policy);
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String script = "public class Emit { public static void main(String[] a) { "
                + "System.out.print(\"x\".repeat(8192)); } }";

        try (Workspace ws = provider.acquire(context(), CancellationToken.none())) {
            ws.files().write("Emit.java", FileContent.ofUtf8(script), CancellationToken.none());
            CommandExecutor executor = ws.commands().orElseThrow();

            CommandResult result = executor.execute(
                    new CommandRequest(List.of(javaBin, "Emit.java"), "", Duration.ofSeconds(15L), "k2"),
                    CancellationToken.none())
                    .toCompletableFuture()
                    .get(20L, TimeUnit.SECONDS);

            assertEquals(0, result.exitCode());
            assertTrue(result.truncated());
            assertEquals(128, result.stdout().length());
            assertFalse(result.timedOut());
        }
    }

    @Test
    void terminatesProcessWhenTimeoutElapses() throws Exception {
        WorkspacePolicy policy = WorkspacePolicy.builder()
                .allowCommands(true)
                .commandTimeout(Duration.ofSeconds(1L))
                .build();
        LocalWorkspaceProvider provider = LocalWorkspaceProvider.sandboxed(tempDir.resolve("cmd-timeout"), policy);
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String script = "public class Sleepy { public static void main(String[] a) throws Exception { "
                + "Thread.sleep(20000L); } }";

        try (Workspace ws = provider.acquire(context(), CancellationToken.none())) {
            ws.files().write("Sleepy.java", FileContent.ofUtf8(script), CancellationToken.none());
            CommandExecutor executor = ws.commands().orElseThrow();

            CommandResult result = executor.execute(
                    new CommandRequest(List.of(javaBin, "Sleepy.java"), "", Duration.ofMillis(400L), "k3"),
                    CancellationToken.none())
                    .toCompletableFuture()
                    .get(15L, TimeUnit.SECONDS);

            assertTrue(result.timedOut());
        }
    }

    @Test
    void clampsCallerSuppliedTimeoutToPolicyCeiling() throws Exception {
        WorkspacePolicy policy = WorkspacePolicy.builder()
                .allowCommands(true)
                .commandTimeout(Duration.ofMillis(400L))
                .build();
        LocalWorkspaceProvider provider = LocalWorkspaceProvider.sandboxed(tempDir.resolve("cmd-clamp"), policy);
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String script = "public class LongSleep { public static void main(String[] a) throws Exception { "
                + "Thread.sleep(20000L); } }";

        try (Workspace ws = provider.acquire(context(), CancellationToken.none())) {
            ws.files().write("LongSleep.java", FileContent.ofUtf8(script), CancellationToken.none());
            CommandExecutor executor = ws.commands().orElseThrow();

            long startNanos = System.nanoTime();
            CommandResult result = executor.execute(
                    new CommandRequest(List.of(javaBin, "LongSleep.java"), "", Duration.ofSeconds(30L), "k-clamp"),
                    CancellationToken.none())
                    .toCompletableFuture()
                    .get(10L, TimeUnit.SECONDS);
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

            assertTrue(result.timedOut());
            assertTrue(elapsedMillis < 8000L, "Expected timeout clamped to 400ms ceiling, took " + elapsedMillis + "ms");
        }
    }

    @Test
    void cancelsImmediatelyAfterStartAndReapsDescendantProcesses() throws Exception {
        WorkspacePolicy policy = WorkspacePolicy.builder()
                .allowCommands(true)
                .commandTimeout(Duration.ofSeconds(20L))
                .build();
        LocalWorkspaceProvider provider = LocalWorkspaceProvider.sandboxed(tempDir.resolve("cmd-cancel"), policy);
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String childScript = "public class Child { public static void main(String[] a) throws Exception { "
                + "Thread.sleep(30000L); } }";
        String parentScript = "import java.nio.file.*; "
                + "public class Spawner { public static void main(String[] a) throws Exception { "
                + "String javaBin = Path.of(System.getProperty(\"java.home\"), \"bin\", \"java\").toString(); "
                + "Process child = new ProcessBuilder(javaBin, \"Child.java\").start(); "
                + "Files.writeString(Path.of(\"child.pid\"), Long.toString(child.pid())); "
                + "Thread.sleep(30000L); } }";

        ManualCancellationToken token = new ManualCancellationToken();
        Long childPid = null;
        try (Workspace ws = provider.acquire(context(), CancellationToken.none())) {
            ws.files().write("Child.java", FileContent.ofUtf8(childScript), CancellationToken.none());
            ws.files().write("Spawner.java", FileContent.ofUtf8(parentScript), CancellationToken.none());
            CommandExecutor executor = ws.commands().orElseThrow();

            var future = executor.execute(
                    new CommandRequest(List.of(javaBin, "Spawner.java"), "", Duration.ofSeconds(20L), "k4"),
                    token)
                    .toCompletableFuture();

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15L);
            while (System.nanoTime() < deadline) {
                Optional<FileContent> pidContent = ws.files()
                        .stat("child.pid", CancellationToken.none())
                        .map(ignored -> ws.files().read("child.pid", CancellationToken.none()));
                if (pidContent.isPresent() && !pidContent.get().asUtf8String().isBlank()) {
                    childPid = Long.parseLong(pidContent.get().asUtf8String().trim());
                    break;
                }
                Thread.sleep(50L);
            }
            assertTrue(childPid != null, "Spawner did not record child.pid before timeout");

            token.cancel("stop-tree");
            ExecutionException error = assertThrows(
                    ExecutionException.class,
                    () -> future.get(15L, TimeUnit.SECONDS));
            JaException jaError = assertInstanceOf(JaException.class, error.getCause());
            assertEquals(JaErrorCode.CANCELLED, jaError.errorCode());

            long reapDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L);
            boolean childAlive = true;
            while (System.nanoTime() < reapDeadline) {
                childAlive = ProcessHandle.of(childPid).map(ProcessHandle::isAlive).orElse(false);
                if (!childAlive) {
                    break;
                }
                Thread.sleep(50L);
            }
            assertFalse(childAlive, "Descendant process " + childPid + " must not survive cancellation");
        } finally {
            if (childPid != null) {
                ProcessHandle.of(childPid).ifPresent(ProcessHandle::destroyForcibly);
            }
        }
    }

    @Test
    void handlesImmediateCancellationRightAfterStart() throws Exception {
        WorkspacePolicy policy = WorkspacePolicy.builder()
                .allowCommands(true)
                .commandTimeout(Duration.ofSeconds(15L))
                .build();
        LocalWorkspaceProvider provider = LocalWorkspaceProvider.sandboxed(tempDir.resolve("cmd-fast-cancel"), policy);
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        ManualCancellationToken token = new ManualCancellationToken();
        try (Workspace ws = provider.acquire(context(), CancellationToken.none())) {
            CommandExecutor executor = ws.commands().orElseThrow();
            var future = executor.execute(
                    new CommandRequest(List.of(javaBin, "-version"), "", Duration.ofSeconds(10L), "k5"),
                    token)
                    .toCompletableFuture();
            token.cancel("immediate");
            try {
                CommandResult result = future.get(15L, TimeUnit.SECONDS);
                // If the fast subprocess completed before cancel fired, it must still finish cleanly.
                assertEquals(0, result.exitCode());
            } catch (ExecutionException error) {
                JaException jaError = assertInstanceOf(JaException.class, error.getCause());
                assertEquals(JaErrorCode.CANCELLED, jaError.errorCode());
            }
        }
    }

    private static final class ManualCancellationToken implements CancellationToken {
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private final AtomicReference<String> reason = new AtomicReference<>();
        private final List<Runnable> callbacks = new CopyOnWriteArrayList<>();

        void cancel(String message) {
            reason.set(message);
            if (cancelled.compareAndSet(false, true)) {
                for (Runnable callback : callbacks) {
                    callback.run();
                }
            }
        }

        @Override
        public boolean isCancelled() {
            return cancelled.get();
        }

        @Override
        public String reason() {
            return reason.get();
        }

        @Override
        public AutoCloseable onCancel(Runnable callback) {
            if (cancelled.get()) {
                callback.run();
                return () -> {
                    // Already cancelled.
                };
            }
            callbacks.add(callback);
            return () -> callbacks.remove(callback);
        }
    }

    private static ToolCallContext context() {
        SessionKey sessionKey = new SessionKey("tenant", "user", "sess-cmd");
        return new ToolCallContext(
                sessionKey,
                RunKey.of(sessionKey, "run-cmd"),
                "call-cmd",
                "exec-cmd",
                0,
                CancellationToken.none(),
                ToolUpdateSink.noop());
    }
}
