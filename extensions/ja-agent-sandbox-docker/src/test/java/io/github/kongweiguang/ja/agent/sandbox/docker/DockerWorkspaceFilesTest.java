/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.sandbox.docker;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.workspace.WorkspaceException;
import io.github.kongweiguang.ja.agent.workspace.WorkspacePolicy;
import io.github.kongweiguang.ja.agent.workspace.file.FileContent;
import io.github.kongweiguang.ja.agent.workspace.file.FileInfo;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link DockerWorkspaceFiles} confinement, injection defense, and CRUD mapping.
 *
 * @author kongweiguang
 */
class DockerWorkspaceFilesTest {
    @Test
    void rejectsPathEscapesAndInvalidPathsBeforeInvokingDocker() {
        AtomicReference<List<String>> invoked = new AtomicReference<>();
        DockerWorkspaceFiles files = createFiles(
                WorkspacePolicy.builder().allowCommands(true).build(),
                (argv, stdin, timeout, maxBytes, cancel) -> {
                    invoked.set(argv);
                    return ok("");
                });

        assertThrows(WorkspaceException.class, () -> files.read("../secret", CancellationToken.none()));
        assertThrows(WorkspaceException.class, () -> files.read("a/../b", CancellationToken.none()));
        assertThrows(WorkspaceException.class, () -> files.read("/etc/passwd", CancellationToken.none()));
        assertThrows(WorkspaceException.class, () -> files.read("\\etc\\passwd", CancellationToken.none()));
        assertThrows(WorkspaceException.class, () -> files.read("C:\\Windows\\win.ini", CancellationToken.none()));
        assertThrows(WorkspaceException.class, () -> files.read("\\\\server\\share\\a", CancellationToken.none()));
        assertThrows(WorkspaceException.class, () -> files.read("foo:bar", CancellationToken.none()));
        assertThrows(WorkspaceException.class, () -> files.read("foo\0bar", CancellationToken.none()));
        assertThrows(WorkspaceException.class, () -> files.read("", CancellationToken.none()));
        assertThrows(WorkspaceException.class, () -> files.write(".", FileContent.ofUtf8("x"), CancellationToken.none()));
        assertThrows(WorkspaceException.class, () -> files.delete("", CancellationToken.none()));
        assertEquals(null, invoked.get());
    }

    @Test
    void isolatesHostileFilenamesInPositionalArgumentsNeverScriptLiteral() {
        AtomicReference<List<String>> capturedArgv = new AtomicReference<>();
        AtomicReference<byte[]> capturedStdin = new AtomicReference<>();
        String hostile = "dir/$(id); rm -rf /.txt";
        DockerWorkspaceFiles files = createFiles(
                WorkspacePolicy.builder().allowCommands(true).build(),
                (argv, stdin, timeout, maxBytes, cancel) -> {
                    capturedArgv.set(List.copyOf(argv));
                    capturedStdin.set(stdin);
                    return ok("F\t5\t1700000000\n");
                });

        FileInfo info = files.write(hostile, FileContent.ofUtf8("hello"), CancellationToken.none());
        assertEquals(hostile, info.path());
        assertEquals(5L, info.sizeBytes());
        assertArrayEquals("hello".getBytes(StandardCharsets.UTF_8), capturedStdin.get());

        List<String> argv = capturedArgv.get();
        int scriptIdx = argv.indexOf("-c") + 1;
        String script = argv.get(scriptIdx);
        assertEquals(DockerWorkspaceFiles.WRITE_SCRIPT, script);
        assertFalse(script.contains("$(id)"));
        assertFalse(script.contains("rm -rf /"));
        assertEquals("--", argv.get(scriptIdx + 1));
        assertEquals("/workspace/" + hostile, argv.get(scriptIdx + 2));
        assertEquals("/workspace", argv.get(scriptIdx + 3));
        assertTrue(argv.contains("-i"));
    }

    @Test
    void listParsesNulDelimitedRecordsSortsDeterministicallyAndEnforcesLimit() {
        String raw = "F\t12\t1700000001\tz-file $(id).txt\0"
                + "D\t99\t1700000002\ta-dir\0"
                + "F\t3\t1700000003\tm-extra.txt\0";
        DockerWorkspaceFiles files = createFiles(
                WorkspacePolicy.builder().allowCommands(true).maxListEntries(2).build(),
                (argv, stdin, timeout, maxBytes, cancel) -> ok(raw));

        List<FileInfo> entries = files.list("sub", CancellationToken.none());
        assertEquals(2, entries.size());
        assertEquals("sub/a-dir", entries.get(0).path());
        assertTrue(entries.get(0).directory());
        assertEquals(0L, entries.get(0).sizeBytes());
        assertEquals(Instant.ofEpochSecond(1700000002L), entries.get(0).lastModified());
        assertEquals("sub/z-file $(id).txt", entries.get(1).path());
        assertFalse(entries.get(1).directory());
        assertEquals(12L, entries.get(1).sizeBytes());
    }

    @Test
    void readWriteDeleteStatEnforceLimitsAndExitCodes() {
        WorkspacePolicy tight = WorkspacePolicy.builder()
                .allowCommands(true)
                .maxReadBytes(4L)
                .maxWriteBytes(4L)
                .build();

        DockerWorkspaceFiles tooBigWrite = createFiles(tight, (argv, stdin, timeout, maxBytes, cancel) -> ok(""));
        assertThrows(
                WorkspaceException.class,
                () -> tooBigWrite.write("a.txt", FileContent.ofUtf8("12345"), CancellationToken.none()));

        DockerWorkspaceFiles truncatedRead = createFiles(
                tight,
                (argv, stdin, timeout, maxBytes, cancel) -> new DockerCliRunner.DockerCliResult(
                        0, "1234".getBytes(StandardCharsets.UTF_8), new byte[0], false, true, Duration.ofMillis(1L)));
        assertThrows(WorkspaceException.class, () -> truncatedRead.read("a.txt", CancellationToken.none()));

        DockerWorkspaceFiles okRead = createFiles(
                tight,
                (argv, stdin, timeout, maxBytes, cancel) -> ok("abcd"));
        FileContent content = okRead.read("note.json", CancellationToken.none());
        assertEquals("abcd", content.asUtf8String());
        assertEquals("application/json", content.mimeType());

        DockerWorkspaceFiles missing = createFiles(
                tight,
                (argv, stdin, timeout, maxBytes, cancel) -> exit(44));
        assertEquals(Optional.empty(), missing.stat("missing.txt", CancellationToken.none()));
        assertFalse(missing.delete("missing.txt", CancellationToken.none()));
        assertThrows(WorkspaceException.class, () -> missing.read("missing.txt", CancellationToken.none()));

        DockerWorkspaceFiles present = createFiles(
                tight,
                (argv, stdin, timeout, maxBytes, cancel) -> ok("F\t42\t1700000010\n"));
        Optional<FileInfo> stat = present.stat("file.txt", CancellationToken.none());
        assertTrue(stat.isPresent());
        assertEquals(42L, stat.get().sizeBytes());
        assertTrue(present.delete("file.txt", CancellationToken.none()));

        DockerWorkspaceFiles escape = createFiles(
                tight,
                (argv, stdin, timeout, maxBytes, cancel) -> exit(45));
        assertThrows(WorkspaceException.class, () -> escape.stat("link", CancellationToken.none()));

        DockerWorkspaceFiles nonEmptyDir = createFiles(
                tight,
                (argv, stdin, timeout, maxBytes, cancel) -> exit(48));
        assertThrows(WorkspaceException.class, () -> nonEmptyDir.delete("dir", CancellationToken.none()));
    }

    private static DockerWorkspaceFiles createFiles(WorkspacePolicy policy, DockerCliRunner runner) {
        DockerSandboxOptions options = DockerSandboxOptions.builder("alpine:3.20")
                .policy(policy)
                .build();
        return new DockerWorkspaceFiles("cid-test", options, runner);
    }

    private static DockerCliRunner.DockerCliResult ok(String stdout) {
        return new DockerCliRunner.DockerCliResult(
                0,
                stdout.getBytes(StandardCharsets.UTF_8),
                new byte[0],
                false,
                false,
                Duration.ofMillis(1L));
    }

    private static DockerCliRunner.DockerCliResult exit(int code) {
        return new DockerCliRunner.DockerCliResult(
                code, new byte[0], new byte[0], false, false, Duration.ofMillis(1L));
    }
}
