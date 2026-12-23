/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.sandbox.docker;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.tool.ToolOutcomeUnknownException;
import io.github.kongweiguang.ja.agent.workspace.WorkspaceException;
import io.github.kongweiguang.ja.agent.workspace.WorkspacePolicy;
import io.github.kongweiguang.ja.agent.workspace.file.DirectoryListing;
import io.github.kongweiguang.ja.agent.workspace.file.FileContent;
import io.github.kongweiguang.ja.agent.workspace.file.FileInfo;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.io.IOException;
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
        assertEquals("/workspace/dir/$(id); rm -rf ", argv.get(scriptIdx + 4));
        assertEquals("5", argv.get(scriptIdx + 5));
        assertTrue(argv.contains("-i"));
    }

    @Test
    void scriptsEnforceUnconditionalConfinementParentArgAndExpectedBytes() {
        String statScript = DockerWorkspaceFiles.STAT_SCRIPT;
        assertTrue(statScript.contains("readlink -f -- \"$target\""));
        assertFalse(statScript.contains("if [ -L \"$target\" ]; then"));

        String deleteScript = DockerWorkspaceFiles.DELETE_SCRIPT;
        int parentCheckIdx = deleteScript.indexOf("real_parent=$(readlink -f -- \"$parent\"");
        int symlinkBranchIdx = deleteScript.indexOf("if [ -L \"$target\" ]; then");
        assertTrue(parentCheckIdx >= 0 && symlinkBranchIdx > parentCheckIdx);
        assertTrue(deleteScript.contains("parent=\"$3\""));

        String writeScript = DockerWorkspaceFiles.WRITE_SCRIPT;
        assertTrue(writeScript.contains("parent=\"$3\""));
        assertTrue(writeScript.contains("expected_bytes=\"$4\""));
        int byteCheckIdx = writeScript.indexOf("written=$(wc -c < \"$tmp\" | tr -d ' ')");
        int mvIdx = writeScript.indexOf("mv -f -- \"$tmp\" \"$target\"");
        assertTrue(byteCheckIdx >= 0 && mvIdx > byteCheckIdx);
        assertTrue(writeScript.contains("if [ \"$written\" != \"$expected_bytes\" ]; then exit 49; fi"));
        assertFalse(writeScript.contains("$(dirname"));

        AtomicReference<List<String>> deleteArgv = new AtomicReference<>();
        DockerWorkspaceFiles files = createFiles(
                WorkspacePolicy.builder().allowCommands(true).build(),
                (argv, stdin, timeout, maxBytes, cancel) -> {
                    deleteArgv.set(List.copyOf(argv));
                    return ok("");
                });
        assertTrue(files.delete("a/b\n/c.txt", CancellationToken.none()));
        List<String> argv = deleteArgv.get();
        int scriptIdx = argv.indexOf("-c") + 1;
        assertEquals(DockerWorkspaceFiles.DELETE_SCRIPT, argv.get(scriptIdx));
        assertEquals("/workspace/a/b\n/c.txt", argv.get(scriptIdx + 2));
        assertEquals("/workspace", argv.get(scriptIdx + 3));
        assertEquals("/workspace/a/b\n", argv.get(scriptIdx + 4));

        DockerWorkspaceFiles mismatch = createFiles(
                WorkspacePolicy.builder().allowCommands(true).build(),
                (argv2, stdin, timeout, maxBytes, cancel) -> exit(49));
        WorkspaceException mismatchErr = assertThrows(
                WorkspaceException.class,
                () -> mismatch.write("a.txt", FileContent.ofUtf8("hi"), CancellationToken.none()));
        assertEquals(JaErrorCode.INTERNAL_ERROR, mismatchErr.errorCode());
    }

    @Test
    void listRejectsTruncatedOutputAndMissingNulTerminator() {
        DockerWorkspaceFiles truncated = createFiles(
                WorkspacePolicy.builder().allowCommands(true).build(),
                (argv, stdin, timeout, maxBytes, cancel) -> new DockerCliRunner.DockerCliResult(
                        0,
                        "F\t12\t1700000001\ta.txt\0".getBytes(StandardCharsets.UTF_8),
                        new byte[0],
                        false,
                        true,
                        Duration.ofMillis(1L)));
        assertThrows(WorkspaceException.class, () -> truncated.list("", CancellationToken.none()));

        DockerWorkspaceFiles missingNul = createFiles(
                WorkspacePolicy.builder().allowCommands(true).build(),
                (argv, stdin, timeout, maxBytes, cancel) -> ok("F\t12\t1700000001\tpartial"));
        assertThrows(WorkspaceException.class, () -> missingNul.list("", CancellationToken.none()));

        DockerWorkspaceFiles missingMeta = createFiles(
                WorkspacePolicy.builder().allowCommands(true).build(),
                (argv, stdin, timeout, maxBytes, cancel) -> ok("F\t12\t1700000001\ta.txt\0"));
        assertThrows(WorkspaceException.class, () -> missingMeta.listWithMetadata("", CancellationToken.none()));
    }

    @Test
    void writeAndDeleteClassifyTimeoutDisconnectAndStdinErrorsProperly() {
        WorkspacePolicy policy = WorkspacePolicy.builder().allowCommands(true).build();
        DockerWorkspaceFiles timedOut = createFiles(
                policy,
                (argv, stdin, timeout, maxBytes, cancel) -> new DockerCliRunner.DockerCliResult(
                        -1, new byte[0], new byte[0], true, false, Duration.ofSeconds(1L)));
        assertThrows(
                ToolOutcomeUnknownException.class,
                () -> timedOut.write("a.txt", FileContent.ofUtf8("hi"), CancellationToken.none()));
        assertThrows(
                ToolOutcomeUnknownException.class,
                () -> timedOut.delete("a.txt", CancellationToken.none()));
        assertThrows(
                WorkspaceException.class,
                () -> timedOut.read("a.txt", CancellationToken.none()));
        assertThrows(
                WorkspaceException.class,
                () -> timedOut.stat("a.txt", CancellationToken.none()));
        assertThrows(
                WorkspaceException.class,
                () -> timedOut.list("", CancellationToken.none()));

        DockerWorkspaceFiles disconnected125 = createFiles(
                policy,
                (argv, stdin, timeout, maxBytes, cancel) -> new DockerCliRunner.DockerCliResult(
                        125,
                        new byte[0],
                        "Cannot connect to the Docker daemon".getBytes(StandardCharsets.UTF_8),
                        false,
                        false,
                        Duration.ofMillis(5L)));
        assertThrows(
                ToolOutcomeUnknownException.class,
                () -> disconnected125.write("a.txt", FileContent.ofUtf8("hi"), CancellationToken.none()));
        assertThrows(
                ToolOutcomeUnknownException.class,
                () -> disconnected125.delete("a.txt", CancellationToken.none()));

        DockerWorkspaceFiles disconnectedMinusOne = createFiles(
                policy,
                (argv, stdin, timeout, maxBytes, cancel) -> exit(-1));
        assertThrows(
                ToolOutcomeUnknownException.class,
                () -> disconnectedMinusOne.write("a.txt", FileContent.ofUtf8("hi"), CancellationToken.none()));
        assertThrows(
                ToolOutcomeUnknownException.class,
                () -> disconnectedMinusOne.delete("a.txt", CancellationToken.none()));

        DockerWorkspaceFiles ioFailure = createFiles(
                policy,
                (argv, stdin, timeout, maxBytes, cancel) -> {
                    throw WorkspaceException.ioFailure("broken pipe", new IOException("closed"));
                });
        assertThrows(
                ToolOutcomeUnknownException.class,
                () -> ioFailure.write("a.txt", FileContent.ofUtf8("hi"), CancellationToken.none()));
        assertThrows(
                ToolOutcomeUnknownException.class,
                () -> ioFailure.delete("a.txt", CancellationToken.none()));

        DockerWorkspaceFiles stdinErrorExitZero = createFiles(
                policy,
                (argv, stdin, timeout, maxBytes, cancel) -> new DockerCliRunner.DockerCliResult(
                        0,
                        "F\t2\t1700000000\n".getBytes(StandardCharsets.UTF_8),
                        new byte[0],
                        false,
                        false,
                        Duration.ofMillis(1L),
                        "IOException: broken pipe"));
        assertThrows(
                ToolOutcomeUnknownException.class,
                () -> stdinErrorExitZero.write("a.txt", FileContent.ofUtf8("hi"), CancellationToken.none()));

        DockerWorkspaceFiles stdinErrorExit49 = createFiles(
                policy,
                (argv, stdin, timeout, maxBytes, cancel) -> new DockerCliRunner.DockerCliResult(
                        49,
                        new byte[0],
                        new byte[0],
                        false,
                        false,
                        Duration.ofMillis(1L),
                        "IOException: broken pipe"));
        WorkspaceException deterministic = assertThrows(
                WorkspaceException.class,
                () -> stdinErrorExit49.write("a.txt", FileContent.ofUtf8("hi"), CancellationToken.none()));
        assertInstanceOf(WorkspaceException.class, deterministic);
    }

    @Test
    void listParsesNulDelimitedRecordsSortsDeterministicallyAndEnforcesLimit() {
        String raw = "F\t12\t1700000001\tz-file $(id).txt\0"
                + "D\t99\t1700000002\ta-dir\0"
                + "F\t3\t1700000003\tm-extra.txt\0"
                + "META\t3\t0\0";
        DockerWorkspaceFiles files = createFiles(
                WorkspacePolicy.builder().allowCommands(true).maxListEntries(2).build(),
                (argv, stdin, timeout, maxBytes, cancel) -> ok(raw));

        DirectoryListing listing = files.listWithMetadata("sub", CancellationToken.none());
        assertTrue(listing.truncated());
        assertEquals(3, listing.scannedEntries());
        List<FileInfo> entries = listing.entries();
        assertEquals(2, entries.size());
        assertEquals("sub/a-dir", entries.get(0).path());
        assertTrue(entries.get(0).directory());
        assertEquals(0L, entries.get(0).sizeBytes());
        assertEquals(Instant.ofEpochSecond(1700000002L), entries.get(0).lastModified());
        assertEquals("sub/z-file $(id).txt", entries.get(1).path());
        assertFalse(entries.get(1).directory());
        assertEquals(12L, entries.get(1).sizeBytes());
        assertEquals(entries, files.list("sub", CancellationToken.none()));
    }

    @Test
    void listWithMetadataReportsScanTruncationListTruncationAndCompleteListing() {
        // (a) maxScannedEntries hit sets truncated = true and exact scannedEntries
        String scanCappedRaw = "F\t1\t1700000001\ta.txt\0"
                + "F\t2\t1700000002\tb.txt\0"
                + "META\t5\t1\0";
        DockerWorkspaceFiles scanCapped = createFiles(
                WorkspacePolicy.builder().allowCommands(true).maxListEntries(10).maxScannedEntries(5).build(),
                (argv, stdin, timeout, maxBytes, cancel) -> ok(scanCappedRaw));
        DirectoryListing scanTruncated = scanCapped.listWithMetadata("many", CancellationToken.none());
        assertTrue(scanTruncated.truncated());
        assertEquals(5, scanTruncated.scannedEntries());
        assertEquals(2, scanTruncated.entries().size());
        assertEquals(scanTruncated.entries(), scanCapped.list("many", CancellationToken.none()));

        // (b) maxListEntries hit sets truncated = true (both via META trailer and local cap)
        String listCappedMetaRaw = "F\t1\t1700000001\ta.txt\0"
                + "F\t2\t1700000002\tb.txt\0"
                + "META\t2\t1\0";
        DockerWorkspaceFiles listCapped = createFiles(
                WorkspacePolicy.builder().allowCommands(true).maxListEntries(2).maxScannedEntries(20).build(),
                (argv, stdin, timeout, maxBytes, cancel) -> ok(listCappedMetaRaw));
        DirectoryListing listTruncated = listCapped.listWithMetadata("many", CancellationToken.none());
        assertTrue(listTruncated.truncated());
        assertEquals(2, listTruncated.scannedEntries());
        assertEquals(2, listTruncated.entries().size());

        // (c) Normal directory within both bounds reports truncated = false and accurate scannedEntries
        String completeRaw = "F\t4\t1700000001\tMETA\0"
                + "D\t0\t1700000002\tsubdir\0"
                + "META\t3\t0\0";
        DockerWorkspaceFiles normal = createFiles(
                WorkspacePolicy.builder().allowCommands(true).maxListEntries(10).maxScannedEntries(10).build(),
                (argv, stdin, timeout, maxBytes, cancel) -> ok(completeRaw));
        DirectoryListing complete = normal.listWithMetadata("", CancellationToken.none());
        assertFalse(complete.truncated());
        assertEquals(3, complete.scannedEntries());
        assertEquals(2, complete.entries().size());
        assertEquals("META", complete.entries().get(0).path());
        assertEquals("subdir", complete.entries().get(1).path());

        // Empty directory reports truncated = false and scannedEntries = 0
        DockerWorkspaceFiles empty = createFiles(
                WorkspacePolicy.builder().allowCommands(true).maxListEntries(10).maxScannedEntries(10).build(),
                (argv, stdin, timeout, maxBytes, cancel) -> ok("META\t0\t0\0"));
        DirectoryListing emptyListing = empty.listWithMetadata("empty", CancellationToken.none());
        assertFalse(emptyListing.truncated());
        assertEquals(0, emptyListing.scannedEntries());
        assertTrue(emptyListing.entries().isEmpty());
    }

    @Test
    void listScriptPassesBoundedListAndScanPositionalArgsWithoutGlobExpansion() {
        AtomicReference<List<String>> capturedArgv = new AtomicReference<>();
        DockerWorkspaceFiles files = createFiles(
                WorkspacePolicy.builder().allowCommands(true).maxListEntries(17).maxScannedEntries(42).build(),
                (argv, stdin, timeout, maxBytes, cancel) -> {
                    capturedArgv.set(List.copyOf(argv));
                    return ok("META\t0\t0\0");
                });

        DirectoryListing listing = files.listWithMetadata("sub/dir", CancellationToken.none());
        assertFalse(listing.truncated());
        assertEquals(0, listing.scannedEntries());

        List<String> argv = capturedArgv.get();
        int scriptIdx = argv.indexOf("-c") + 1;
        String script = argv.get(scriptIdx);
        assertEquals(DockerWorkspaceFiles.LIST_SCRIPT, script);
        assertTrue(script.contains("max_list=\"$3\""));
        assertTrue(script.contains("max_scan=\"$4\""));
        assertTrue(script.contains("find \"$prefix/.\" ! -name . -prune"));
        assertFalse(script.contains("for entry in \"$dir\"/*"));
        assertTrue(script.contains("META\\t%s\\t%s\\0"));
        assertEquals("--", argv.get(scriptIdx + 1));
        assertEquals("/workspace/sub/dir", argv.get(scriptIdx + 2));
        assertEquals("/workspace", argv.get(scriptIdx + 3));
        assertEquals("17", argv.get(scriptIdx + 4));
        assertEquals("42", argv.get(scriptIdx + 5));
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
