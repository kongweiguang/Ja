/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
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
