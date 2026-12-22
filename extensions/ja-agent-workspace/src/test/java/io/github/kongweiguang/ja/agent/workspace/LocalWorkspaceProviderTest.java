/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.agent.workspace.file.FileContent;
import io.github.kongweiguang.ja.agent.workspace.file.FileInfo;
import io.github.kongweiguang.ja.agent.workspace.local.LocalWorkspaceProvider;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for {@link LocalWorkspaceProvider} multi-tenant isolation, bounds, and cancellation.
 *
 * @author kongweiguang
 */
class LocalWorkspaceProviderTest {
    @TempDir
    Path tempDir;

    @Test
    void isolatesTenantsUsersAndSessionsUsingSafeHashedPartitions() throws IOException {
        Path root = Files.createDirectories(tempDir.resolve("workspaces"));
        LocalWorkspaceProvider provider = LocalWorkspaceProvider.sandboxed(root);

        ToolCallContext tenantA = context("tenant-a", "user-1", "sess-1");
        ToolCallContext tenantB = context("tenant-b", "user-1", "sess-1");
        ToolCallContext user2 = context("tenant-a", "user-2", "sess-1");
        ToolCallContext hostile = context("../escape", "user/..", "sess\\..");

        try (Workspace wsA = provider.acquire(tenantA, CancellationToken.none());
                Workspace wsB = provider.acquire(tenantB, CancellationToken.none());
                Workspace wsUser2 = provider.acquire(user2, CancellationToken.none());
                Workspace wsHostile = provider.acquire(hostile, CancellationToken.none())) {
            wsA.files().write("shared.txt", FileContent.ofUtf8("from-A"), CancellationToken.none());
            wsB.files().write("shared.txt", FileContent.ofUtf8("from-B"), CancellationToken.none());
            wsUser2.files().write("shared.txt", FileContent.ofUtf8("from-user-2"), CancellationToken.none());
            wsHostile.files().write("shared.txt", FileContent.ofUtf8("from-hostile"), CancellationToken.none());

            assertEquals("from-A", wsA.files().read("shared.txt", CancellationToken.none()).asUtf8String());
            assertEquals("from-B", wsB.files().read("shared.txt", CancellationToken.none()).asUtf8String());
            assertEquals("from-user-2", wsUser2.files().read("shared.txt", CancellationToken.none()).asUtf8String());
            assertEquals("from-hostile", wsHostile.files().read("shared.txt", CancellationToken.none()).asUtf8String());

            assertNotEquals(wsA.id(), wsB.id());
            assertNotEquals(wsA.id(), wsUser2.id());
            assertFalse(wsHostile.id().contains(".."));
            assertFalse(wsHostile.id().contains("escape"));
            assertTrue(wsA.commands().isEmpty(), "Commands must be disabled by default");
        }

        // Verify hostile session key created no directory outside the configured root.
        assertFalse(Files.exists(tempDir.resolve("escape")));
        try (var entries = Files.list(root)) {
            assertTrue(entries.allMatch(path -> path.getFileName().toString().matches("[0-9a-f]{64}")));
        }
    }

    @Test
    void supportsFullCrudAndEnforcesReadWriteAndListLimits() {
        WorkspacePolicy policy = WorkspacePolicy.builder()
                .maxReadBytes(10L)
                .maxWriteBytes(12L)
                .maxListEntries(3)
                .build();
        LocalWorkspaceProvider provider = LocalWorkspaceProvider.sandboxed(tempDir.resolve("crud"), policy);
        ToolCallContext ctx = context("t1", "u1", "s1");

        try (Workspace ws = provider.acquire(ctx, CancellationToken.none())) {
            WorkspaceFiles files = ws.files();
            FileInfo written = files.write("sub/hello.txt", FileContent.ofUtf8("hello"), CancellationToken.none());
            assertEquals("sub/hello.txt", written.path());
            assertEquals(5L, written.sizeBytes());

            Optional<FileInfo> stat = files.stat("sub/hello.txt", CancellationToken.none());
            assertTrue(stat.isPresent());
            assertEquals("hello", files.read("sub/hello.txt", CancellationToken.none()).asUtf8String());

            // Over-write limit rejected.
            assertThrows(WorkspaceException.class, () ->
                    files.write("big.txt", FileContent.ofUtf8("0123456789abc"), CancellationToken.none()));

            // Over-read limit rejected (11 bytes written allowed by maxWriteBytes=12, rejected by maxReadBytes=10).
            files.write("read-big.txt", FileContent.ofUtf8("0123456789a"), CancellationToken.none());
            assertThrows(WorkspaceException.class, () ->
                    files.read("read-big.txt", CancellationToken.none()));

            // List cap enforced deterministically.
            files.write("dir/c.txt", FileContent.ofUtf8("c"), CancellationToken.none());
            files.write("dir/a.txt", FileContent.ofUtf8("a"), CancellationToken.none());
            files.write("dir/d.txt", FileContent.ofUtf8("d"), CancellationToken.none());
            files.write("dir/b.txt", FileContent.ofUtf8("b"), CancellationToken.none());
            List<FileInfo> listed = files.list("dir", CancellationToken.none());
            assertEquals(3, listed.size());
            assertEquals(List.of("dir/a.txt", "dir/b.txt", "dir/c.txt"),
                    listed.stream().map(FileInfo::path).toList());

            // Delete existing returns true; second delete is idempotent false.
            assertTrue(files.delete("sub/hello.txt", CancellationToken.none()));
            assertFalse(files.delete("sub/hello.txt", CancellationToken.none()));
            assertTrue(files.stat("sub/hello.txt", CancellationToken.none()).isEmpty());
        }
    }

    @Test
    void propagatesCancellationWithoutMasking() {
        LocalWorkspaceProvider provider = LocalWorkspaceProvider.sandboxed(tempDir.resolve("cancel"));
        CancellationToken cancelled = cancelledToken("user-aborted");
        ToolCallContext ctx = context("t1", "u1", "s1");

        JaException acquireError = assertThrows(JaException.class, () -> provider.acquire(ctx, cancelled));
        assertEquals(JaErrorCode.CANCELLED, acquireError.errorCode());

        try (Workspace ws = provider.acquire(ctx, CancellationToken.none())) {
            JaException readError = assertThrows(JaException.class,
                    () -> ws.files().read("missing.txt", cancelled));
            assertEquals(JaErrorCode.CANCELLED, readError.errorCode());
        }
    }

    private static ToolCallContext context(String tenant, String user, String session) {
        SessionKey sessionKey = new SessionKey(tenant, user, session);
        return new ToolCallContext(
                sessionKey,
                RunKey.of(sessionKey, "run-1"),
                "call-1",
                "exec-1",
                0,
                CancellationToken.none(),
                ToolUpdateSink.noop());
    }

    private static CancellationToken cancelledToken(String reason) {
        AtomicBoolean flag = new AtomicBoolean(true);
        return new CancellationToken() {
            @Override
            public boolean isCancelled() {
                return flag.get();
            }

            @Override
            public String reason() {
                return reason;
            }

            @Override
            public AutoCloseable onCancel(Runnable callback) {
                callback.run();
                return () -> {
                    // No-op test token.
                };
            }
        };
    }
}
