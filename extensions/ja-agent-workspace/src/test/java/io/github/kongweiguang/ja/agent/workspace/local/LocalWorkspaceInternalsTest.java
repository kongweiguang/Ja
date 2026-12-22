/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.workspace.local;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.agent.workspace.WorkspaceException;
import io.github.kongweiguang.ja.agent.workspace.WorkspacePolicy;
import io.github.kongweiguang.ja.agent.workspace.file.FileContent;
import io.github.kongweiguang.ja.agent.workspace.file.FileInfo;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Package-private unit tests covering {@link LocalWorkspaceProvider} partition symlink guards and
 * {@link LocalWorkspaceFiles} exclusive writes, post-move stat resilience, and bounded listing.
 *
 * @author kongweiguang
 */
class LocalWorkspaceInternalsTest {
    @TempDir
    Path tempDir;

    @Test
    void rejectsMismatchedCanonicalSessionPartition() throws IOException {
        Path root = Files.createDirectories(tempDir.resolve("root"));
        Path otherPartition = Files.createDirectories(root.resolve("other-partition"));

        assertThrows(
                WorkspaceException.class,
                () -> LocalWorkspaceProvider.verifySessionPartitionCanonical(
                        root, otherPartition, "expected-partition"));
    }

    @Test
    void rejectsSymlinkedSessionPartitionInSandboxedMode() throws IOException {
        Path root = Files.createDirectories(tempDir.resolve("sandbox-root"));
        SessionKey sessionA = new SessionKey("tenant-a", "user-1", "sess-a");
        SessionKey sessionB = new SessionKey("tenant-b", "user-1", "sess-b");
        String partitionA = LocalWorkspaceProvider.partitionKey(sessionA);
        String partitionB = LocalWorkspaceProvider.partitionKey(sessionB);
        Path dirB = Files.createDirectories(root.resolve(partitionB));
        Path linkA = root.resolve(partitionA);
        try {
            Files.createSymbolicLink(linkA, dirB);
        } catch (UnsupportedOperationException | IOException error) {
            Assumptions.assumeTrue(
                    false, "Filesystem/OS does not permit creating symlinks: " + error.getMessage());
            return;
        }

        LocalWorkspaceProvider provider = LocalWorkspaceProvider.sandboxed(root);
        ToolCallContext ctxA = context(sessionA);
        assertThrows(WorkspaceException.class, () -> provider.acquire(ctxA, CancellationToken.none()));
    }

    @Test
    void writesExclusivelyHandlesEmptyOverwriteLimitAndLeavesNoTempFiles() throws IOException {
        Path root = Files.createDirectories(tempDir.resolve("write-root"));
        WorkspacePolicy policy = WorkspacePolicy.builder().maxWriteBytes(16L).build();
        LocalWorkspaceFiles files = new LocalWorkspaceFiles(LocalPathPolicy.sandboxed(root), policy);

        FileInfo created = files.write("data.txt", FileContent.ofUtf8("hello"), CancellationToken.none());
        assertEquals("data.txt", created.path());
        assertEquals(5L, created.sizeBytes());

        FileInfo overwritten = files.write("data.txt", FileContent.ofUtf8("world!"), CancellationToken.none());
        assertEquals(6L, overwritten.sizeBytes());
        assertEquals("world!", files.read("data.txt", CancellationToken.none()).asUtf8String());

        FileInfo empty = files.write("empty.txt", FileContent.ofUtf8(""), CancellationToken.none());
        assertEquals(0L, empty.sizeBytes());
        assertEquals("", files.read("empty.txt", CancellationToken.none()).asUtf8String());

        assertThrows(
                WorkspaceException.class,
                () -> files.write("too-big.txt", FileContent.ofUtf8("0123456789abcdefX"), CancellationToken.none()));

        try (Stream<Path> entries = Files.list(root)) {
            assertTrue(entries.noneMatch(path -> path.getFileName().toString().startsWith(".ja-tmp-")));
        }
    }

    @Test
    void returnsDeterministicMetadataWhenPostMoveStatFails() throws IOException {
        Path root = Files.createDirectories(tempDir.resolve("stat-fail-root"));
        LocalWorkspaceFiles files = new LocalWorkspaceFiles(
                LocalPathPolicy.sandboxed(root),
                WorkspacePolicy.defaults(),
                target -> {
                    throw new IOException("simulated post-move stat hiccup");
                });

        FileInfo info = files.write("sub/note.txt", FileContent.ofUtf8("committed"), CancellationToken.none());
        assertEquals("sub/note.txt", info.path());
        assertEquals(9L, info.sizeBytes());
        assertEquals("committed", Files.readString(root.resolve("sub/note.txt")));
    }

    @Test
    void boundsDirectoryListingAndReturnsLexicographicallyFirstEntries() throws IOException {
        Path root = Files.createDirectories(tempDir.resolve("list-root"));
        Path dir = Files.createDirectories(root.resolve("many"));
        for (int i = 49; i >= 0; i--) {
            String name = String.format("file-%02d.txt", i);
            Files.writeString(dir.resolve(name), "x");
        }
        WorkspacePolicy policy = WorkspacePolicy.builder().maxListEntries(5).build();
        LocalWorkspaceFiles files = new LocalWorkspaceFiles(LocalPathPolicy.sandboxed(root), policy);

        List<FileInfo> listed = files.list("many", CancellationToken.none());
        assertEquals(5, listed.size());
        assertEquals(
                List.of(
                        "many/file-00.txt",
                        "many/file-01.txt",
                        "many/file-02.txt",
                        "many/file-03.txt",
                        "many/file-04.txt"),
                listed.stream().map(FileInfo::path).toList());
    }

    private static ToolCallContext context(SessionKey sessionKey) {
        return new ToolCallContext(
                sessionKey,
                RunKey.of(sessionKey, "run-internal"),
                "call-internal",
                "exec-internal",
                0,
                CancellationToken.none(),
                ToolUpdateSink.noop());
    }
}
