/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.sandbox.docker;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.kongweiguang.ja.agent.tool.ToolOutcomeUnknownException;
import io.github.kongweiguang.ja.agent.workspace.WorkspaceException;
import io.github.kongweiguang.ja.agent.workspace.WorkspacePolicy;
import io.github.kongweiguang.ja.agent.workspace.file.DirectoryListing;
import io.github.kongweiguang.ja.agent.workspace.file.FileContent;
import io.github.kongweiguang.ja.agent.workspace.file.FileInfo;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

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
        WorkspaceException trimmedNul = assertThrows(
                WorkspaceException.class, () -> DockerWorkspaceFiles.normalizeLogicalPath(".\0"));
        assertEquals(JaErrorCode.INVALID_ARGUMENT, trimmedNul.errorCode());
        assertThrows(WorkspaceException.class, () -> files.read("", CancellationToken.none()));
        assertThrows(WorkspaceException.class, () -> files.write(".", FileContent.ofUtf8("x"), CancellationToken.none()));
        assertThrows(WorkspaceException.class, () -> files.delete("", CancellationToken.none()));
        assertEquals(null, invoked.get());
    }

    /** Confirms whitespace-only logical paths survive Docker write and stat metadata parsing. */
    @Test
    void preservesWhitespaceOnlyPathInDockerStatMetadata() {
        DockerWorkspaceFiles files = createFiles(
                WorkspacePolicy.builder().allowCommands(true).build(),
                (argv, stdin, timeout, maxBytes, cancel) -> ok("F\t5\t1700000000\n"));

        FileInfo written = files.write("   ", FileContent.ofUtf8("hello"), CancellationToken.none());
        assertEquals("   ", written.path());
        assertEquals("   ", files.stat("   ", CancellationToken.none()).orElseThrow().path());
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

    /** Preserves a trailing newline so a POSIX filename cannot alias the workspace root. */
    @Test
    void preservesTrailingNewlineInLogicalPathNormalization() {
        assertEquals(".\n", DockerWorkspaceFiles.normalizeLogicalPath(".\n"));
    }

    /** Ensures decoded POSIX entry names cannot produce ambiguous workspace logical paths. */
    @Test
    void rejectsUnrepresentableListingNamesBeforeReturningAnyEntries() {
        for (String name : List.of("a\\b.txt", "a:b.txt", "a/b.txt")) {
            String raw = "F\t1\t1700000000\t" + name + "\0META\t1\t0\0";
            WorkspaceException error = assertThrows(
                    WorkspaceException.class,
                    () -> DockerWorkspaceFiles.parseListing("", raw, 10));
            assertEquals(JaErrorCode.INVALID_ARGUMENT, error.errorCode());
        }

        WorkspaceException nulError = assertThrows(
                WorkspaceException.class,
                () -> DockerWorkspaceFiles.validateRepresentableListingName("a\0b.txt"));
        assertEquals(JaErrorCode.INVALID_ARGUMENT, nulError.errorCode());
        String nulDelimitedName = "F\t1\t1700000000\ta\0b\0META\t2\t0\0";
        assertThrows(
                WorkspaceException.class,
                () -> DockerWorkspaceFiles.parseListing("", nulDelimitedName, 10));
        assertEquals("docs/guide.md", DockerWorkspaceFiles.normalizeLogicalPath("docs\\guide.md"));
    }

    /** Confirms Docker list fails closed while CRUD scripts target only the slash-separated sibling. */
    @Test
    void rejectsUnrepresentablePosixEntryAndKeepsLogicalSiblingOperationsExact(
            @TempDir Path tempDir) throws IOException, InterruptedException {
        assumeTrue(File.separatorChar == '/', "Literal backslash filenames require POSIX");
        String sh = findPosixShell();
        assumeTrue(sh != null, "POSIX sh is required to execute workspace scripts");
        Path root = Files.createDirectories(tempDir.resolve("docker-alias-root"));
        Path literalEntry = root.resolve("a\\b.txt");
        Path logicalEntry = root.resolve("a").resolve("b.txt");
        Files.createDirectories(logicalEntry.getParent());
        Files.writeString(literalEntry, "literal-entry");
        Files.writeString(logicalEntry, "logical-entry");
        String rootPosix = toPosixPath(sh, root);
        DockerSandboxOptions options = DockerSandboxOptions.builder("alpine:3.20")
                .workspaceDir(rootPosix)
                .policy(WorkspacePolicy.builder().allowCommands(true).build())
                .build();
        DockerWorkspaceFiles files = new DockerWorkspaceFiles(
                "cid-test", options, posixShellRunner(sh, null));

        assertThrows(WorkspaceException.class, () -> files.list("", CancellationToken.none()));
        assertEquals("logical-entry", files.read("a/b.txt", CancellationToken.none()).asUtf8String());
        assertEquals("a/b.txt", files.stat("a/b.txt", CancellationToken.none()).orElseThrow().path());
        assertEquals(
                "a/b.txt",
                files.write("a/b.txt", FileContent.ofUtf8("updated-entry"), CancellationToken.none()).path());
        assertEquals("updated-entry", Files.readString(logicalEntry));
        assertEquals("literal-entry", Files.readString(literalEntry));
        assertTrue(files.delete("a/b.txt", CancellationToken.none()));
        assertFalse(Files.exists(logicalEntry));
        assertEquals("literal-entry", Files.readString(literalEntry));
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
        assertTrue(script.contains("-exec sh -c"));
        assertTrue(script.contains("-o -quit"));
        assertFalse(script.contains("{} +"));
        assertTrue(script.contains("exec 3>&1"));
        assertTrue(script.contains("exit 50"));
        assertFalse(script.contains("for entry in \"$dir\"/*"));
        assertTrue(script.contains("META\\t%s\\t%s\\0"));
        assertEquals("--", argv.get(scriptIdx + 1));
        assertEquals("/workspace/sub/dir", argv.get(scriptIdx + 2));
        assertEquals("/workspace", argv.get(scriptIdx + 3));
        assertEquals("17", argv.get(scriptIdx + 4));
        assertEquals("42", argv.get(scriptIdx + 5));
    }

    @Test
    void listMapsExitIoError50ToWorkspaceIoFailure() {
        DockerWorkspaceFiles failed = createFiles(
                WorkspacePolicy.builder().allowCommands(true).build(),
                (argv, stdin, timeout, maxBytes, cancel) -> new DockerCliRunner.DockerCliResult(
                        50,
                        new byte[0],
                        "find: '/workspace': Permission denied".getBytes(StandardCharsets.UTF_8),
                        false,
                        false,
                        Duration.ofMillis(1L)));
        WorkspaceException error = assertThrows(
                WorkspaceException.class,
                () -> failed.listWithMetadata("", CancellationToken.none()));
        assertEquals(JaErrorCode.INTERNAL_ERROR, error.errorCode());
        assertTrue(error.getMessage().contains("Permission denied"));
    }

    @Test
    void listScriptStopsProducerEarlyOnMaxScan(@TempDir Path tempDir) throws Exception {
        String sh = findPosixShell();
        assumeTrue(sh != null, "POSIX sh is required to execute LIST_SCRIPT");

        Path workDir = Files.createDirectories(tempDir.resolve("work"));
        for (int i = 1; i <= 50; i++) {
            Files.writeString(workDir.resolve(String.format("f%02d.txt", i)), "x", StandardCharsets.UTF_8);
        }
        Path fakeBin = Files.createDirectories(tempDir.resolve("bin"));
        Path countFile = tempDir.resolve("readlink.count");
        Files.writeString(countFile, "", StandardCharsets.UTF_8);
        String realReadlink = resolveCommandPath(sh, "readlink");
        String countPosix = toPosixPath(sh, countFile);
        writeExecutable(fakeBin.resolve("readlink"), "#!/bin/sh\n"
                + "echo 1 >> '" + countPosix + "'\n"
                + "exec '" + realReadlink + "' \"$@\"\n");

        String rootPosix = toPosixPath(sh, workDir);
        DockerSandboxOptions options = DockerSandboxOptions.builder("alpine:3.20")
                .workspaceDir(rootPosix)
                .policy(WorkspacePolicy.builder()
                        .allowCommands(true)
                        .maxListEntries(10)
                        .maxScannedEntries(5)
                        .build())
                .build();
        DockerWorkspaceFiles files = new DockerWorkspaceFiles(
                "cid-test", options, posixShellRunner(sh, fakeBin));

        DirectoryListing listing = files.listWithMetadata("", CancellationToken.none());
        assertTrue(listing.truncated());
        assertEquals(5, listing.scannedEntries());
        assertEquals(5, listing.entries().size());
        long invocations = Files.readAllLines(countFile, StandardCharsets.UTF_8).size();
        // 1 call for real_dir + 5 scanned; zero readlink calls on the lookahead entry or beyond.
        assertEquals(6, invocations, "Expected exact readlink count (1 dir + 5 scanned)");
    }

    @Test
    void listScriptStopsProducerEarlyOnMaxList(@TempDir Path tempDir) throws Exception {
        String sh = findPosixShell();
        assumeTrue(sh != null, "POSIX sh is required to execute LIST_SCRIPT");

        Path workDir = Files.createDirectories(tempDir.resolve("work"));
        for (int i = 1; i <= 50; i++) {
            Files.writeString(workDir.resolve(String.format("f%02d.txt", i)), "x", StandardCharsets.UTF_8);
        }
        Path fakeBin = Files.createDirectories(tempDir.resolve("bin"));
        Path countFile = tempDir.resolve("readlink.count");
        Files.writeString(countFile, "", StandardCharsets.UTF_8);
        String realReadlink = resolveCommandPath(sh, "readlink");
        String countPosix = toPosixPath(sh, countFile);
        writeExecutable(fakeBin.resolve("readlink"), "#!/bin/sh\n"
                + "echo 1 >> '" + countPosix + "'\n"
                + "exec '" + realReadlink + "' \"$@\"\n");

        String rootPosix = toPosixPath(sh, workDir);
        DockerSandboxOptions options = DockerSandboxOptions.builder("alpine:3.20")
                .workspaceDir(rootPosix)
                .policy(WorkspacePolicy.builder()
                        .allowCommands(true)
                        .maxListEntries(4)
                        .maxScannedEntries(50)
                        .build())
                .build();
        DockerWorkspaceFiles files = new DockerWorkspaceFiles(
                "cid-test", options, posixShellRunner(sh, fakeBin));

        DirectoryListing listing = files.listWithMetadata("", CancellationToken.none());
        assertTrue(listing.truncated());
        assertEquals(4, listing.scannedEntries());
        assertEquals(4, listing.entries().size());
        long invocations = Files.readAllLines(countFile, StandardCharsets.UTF_8).size();
        // 1 call for real_dir + 4 accepted; zero readlink calls on the lookahead entry or beyond.
        assertEquals(5, invocations, "Expected exact readlink count (1 dir + 4 accepted)");
    }

    @Test
    void listScriptHandlesExactBoundaryAndSpecialFilenames(@TempDir Path tempDir) throws Exception {
        String sh = findPosixShell();
        assumeTrue(sh != null, "POSIX sh is required to execute LIST_SCRIPT");

        Path workDir = Files.createDirectories(tempDir.resolve("work"));
        List<String> candidates = new ArrayList<>(List.of(
                ".hidden",
                "..two",
                "META",
                "with space.txt",
                "-dash",
                "quote's.txt",
                "$(id).txt"));
        List<String> created = new ArrayList<>();
        for (String name : candidates) {
            Files.writeString(workDir.resolve(name), "ok", StandardCharsets.UTF_8);
            created.add(name);
        }
        try {
            Path tabFile = workDir.resolve("with\ttab.txt");
            Files.writeString(tabFile, "ok", StandardCharsets.UTF_8);
            created.add("with\ttab.txt");
        } catch (Exception ignored) {
            // Windows NTFS forbids control characters such as TAB in filenames; covered by round-trip test.
        }
        created.sort(String::compareTo);

        String rootPosix = toPosixPath(sh, workDir);
        DockerSandboxOptions options = DockerSandboxOptions.builder("alpine:3.20")
                .workspaceDir(rootPosix)
                .policy(WorkspacePolicy.builder()
                        .allowCommands(true)
                        .maxListEntries(created.size())
                        .maxScannedEntries(created.size())
                        .build())
                .build();
        DockerWorkspaceFiles files = new DockerWorkspaceFiles(
                "cid-test", options, posixShellRunner(sh, null));

        DirectoryListing listing = files.listWithMetadata("", CancellationToken.none());
        assertFalse(listing.truncated());
        assertEquals(created.size(), listing.scannedEntries());
        assertEquals(created, listing.entries().stream().map(FileInfo::path).toList());
        for (FileInfo entry : listing.entries()) {
            assertFalse(entry.directory());
            assertEquals(2L, entry.sizeBytes());
        }
    }

    @Test
    void listScriptPropagatesProducerEnumerationError(@TempDir Path tempDir) throws Exception {
        String sh = findPosixShell();
        assumeTrue(sh != null, "POSIX sh is required to execute LIST_SCRIPT");

        Path workDir = Files.createDirectories(tempDir.resolve("work"));
        Path fakeBin = Files.createDirectories(tempDir.resolve("bin"));
        writeExecutable(fakeBin.resolve("find"), "#!/bin/sh\n"
                + "echo \"find: '$1': Permission denied\" >&2\n"
                + "exit 1\n");

        String rootPosix = toPosixPath(sh, workDir);
        DockerCliRunner runner = posixShellRunner(sh, fakeBin);
        DockerCliRunner.DockerCliResult raw = runner.run(
                List.of("docker", "exec", "cid-test", "sh", "-c", DockerWorkspaceFiles.LIST_SCRIPT,
                        "--", rootPosix, rootPosix, "10", "10"),
                new byte[0], Duration.ofSeconds(10L), 65536, CancellationToken.none());
        assertEquals(50, raw.exitCode());
        assertTrue(raw.stderrUtf8().contains("Permission denied"));
        assertFalse(raw.stdoutUtf8().contains("META\t"));

        DockerSandboxOptions options = DockerSandboxOptions.builder("alpine:3.20")
                .workspaceDir(rootPosix)
                .policy(WorkspacePolicy.builder().allowCommands(true).maxListEntries(10).maxScannedEntries(10).build())
                .build();
        DockerWorkspaceFiles files = new DockerWorkspaceFiles("cid-test", options, runner);
        WorkspaceException error = assertThrows(
                WorkspaceException.class,
                () -> files.listWithMetadata("", CancellationToken.none()));
        assertEquals(JaErrorCode.INTERNAL_ERROR, error.errorCode());
        assertTrue(error.getMessage().contains("Permission denied"));
    }

    @Test
    void listScriptPropagatesPartialProducerFailureWithoutMeta(@TempDir Path tempDir) throws Exception {
        String sh = findPosixShell();
        assumeTrue(sh != null, "POSIX sh is required to execute LIST_SCRIPT");

        Path workDir = Files.createDirectories(tempDir.resolve("work"));
        Path fakeBin = Files.createDirectories(tempDir.resolve("bin"));
        writeExecutable(fakeBin.resolve("find"), "#!/bin/sh\n"
                + "printf '%s/a.txt\\n' \"$1\"\n"
                + "printf '%s/b.txt\\n' \"$1\"\n"
                + "echo 'find: I/O error' >&2\n"
                + "exit 1\n");

        String rootPosix = toPosixPath(sh, workDir);
        DockerCliRunner runner = posixShellRunner(sh, fakeBin);
        DockerCliRunner.DockerCliResult raw = runner.run(
                List.of("docker", "exec", "cid-test", "sh", "-c", DockerWorkspaceFiles.LIST_SCRIPT,
                        "--", rootPosix, rootPosix, "10", "10"),
                new byte[0], Duration.ofSeconds(10L), 65536, CancellationToken.none());
        assertEquals(50, raw.exitCode());
        assertTrue(raw.stderrUtf8().contains("I/O error"));
        assertFalse(raw.stdoutUtf8().contains("META\t"));
    }

    @Test
    void listScriptEscapesAndUnescapesBackslashesAndNewlinesLosslessly() throws Exception {
        String sh = findPosixShell();
        assumeTrue(sh != null, "POSIX sh is required to execute LIST_SCRIPT");

        String script = DockerWorkspaceFiles.LIST_SCRIPT;
        int encStart = script.indexOf("      nl=\"\n");
        int encEnd = script.indexOf("      printf \"%s\\n\" \"$out\"", encStart);
        int decStart = script.indexOf("      case \"$enc\" in\n");
        int decEnd = script.indexOf("      if ! real_entry_s=", decStart);
        assertTrue(encStart >= 0 && encEnd > encStart);
        assertTrue(decStart >= 0 && decEnd > decStart);

        // Execute the exact encoder + decoder snippets from LIST_SCRIPT verbatim.
        String encSnippet = script.substring(encStart, encEnd);
        String decSnippet = script.substring(decStart, decEnd);
        String roundTrip = "set -eu\n"
                + "nl='\n'\n"
                + "bs='\\'\n"
                + "entry=$(cat; printf x)\n"
                + "entry=${entry%x}\n"
                + encSnippet
                + "enc=\"$out\"\n"
                + decSnippet
                + "printf '%s' \"$entry\"\n";

        List<String> samples = List.of(
                "a\\b",
                "a\\\\b",
                "a\nb",
                "a\\nb",
                "a\\\nb",
                "trailing\n",
                "trailing\\",
                "with\ttab",
                "a\n\nb",
                "\\\n\\");
        for (String sample : samples) {
            DockerCliRunner.DockerCliResult res = execScript(
                    sh, roundTrip, List.of(), sample.getBytes(StandardCharsets.UTF_8), 4096, null);
            assertEquals(0, res.exitCode(), () -> "Round-trip failed for " + sample + ": " + res.stderrUtf8());
            assertEquals(sample, res.stdoutUtf8(), () -> "Round-trip mismatch for " + sample
                    + " (stderr=" + res.stderrUtf8() + ")");
        }
    }

    @Test
    void listScriptRejectsTruncatedNonPipeProducerFailureAndHandlesEmptyDir(@TempDir Path tempDir)
            throws Exception {
        String sh = findPosixShell();
        assumeTrue(sh != null, "POSIX sh is required to execute LIST_SCRIPT");

        Path emptyDir = Files.createDirectories(tempDir.resolve("empty"));
        String emptyPosix = toPosixPath(sh, emptyDir);
        DockerSandboxOptions emptyOpts = DockerSandboxOptions.builder("alpine:3.20")
                .workspaceDir(emptyPosix)
                .policy(WorkspacePolicy.builder().allowCommands(true).maxListEntries(10).maxScannedEntries(10).build())
                .build();
        DockerWorkspaceFiles emptyFiles = new DockerWorkspaceFiles(
                "cid-test", emptyOpts, posixShellRunner(sh, null));
        DirectoryListing emptyListing = emptyFiles.listWithMetadata("", CancellationToken.none());
        assertFalse(emptyListing.truncated());
        assertEquals(0, emptyListing.scannedEntries());
        assertTrue(emptyListing.entries().isEmpty());

        Path fakeBin = Files.createDirectories(tempDir.resolve("bin"));
        writeExecutable(fakeBin.resolve("find"), "#!/bin/sh\n"
                + "for i in 1 2 3 4 5 6; do printf '%s/f%s.txt\\n' \"$1\" \"$i\"; done\n"
                + "echo 'find: I/O error' >&2\n"
                + "exit 1\n");
        DockerCliRunner runner = posixShellRunner(sh, fakeBin);
        DockerCliRunner.DockerCliResult raw = runner.run(
                List.of("docker", "exec", "cid-test", "sh", "-c", DockerWorkspaceFiles.LIST_SCRIPT,
                        "--", emptyPosix, emptyPosix, "10", "5"),
                new byte[0], Duration.ofSeconds(10L), 65536, CancellationToken.none());
        assertEquals(50, raw.exitCode());
        assertTrue(raw.stderrUtf8().contains("I/O error"));
        assertFalse(raw.stdoutUtf8().contains("META\t"));
    }

    /** Verifies trailing newlines survive LIST_SCRIPT decoding and logical path normalization. */
    @Test
    void listScriptPreservesTrailingNewlineFilenamesForStatAndMetadata(@TempDir Path tempDir)
            throws Exception {
        Path workDir = Files.createDirectories(tempDir.resolve("work"));
        Path fakeBin = Files.createDirectories(tempDir.resolve("bin"));
        Path statLog = tempDir.resolve("stat-size.arg");
        String expectedName = "a_b\nc\n";
        boolean createdRealFile;
        try {
            Files.writeString(
                    workDir.resolve(expectedName),
                    "x".repeat(321),
                    StandardCharsets.UTF_8);
            createdRealFile = true;
        } catch (InvalidPathException | IOException ignored) {
            createdRealFile = false;
        }

        if (createdRealFile) {
            String sh = findPosixShell();
            assumeTrue(sh != null, "POSIX sh is required to execute LIST_SCRIPT");
            String rootPosix = toPosixPath(sh, workDir);
            String statLogPosix = toPosixPath(sh, statLog);
            String expectedEntry = rootPosix + "/" + expectedName;
            String realStat = resolveCommandPath(sh, "stat");
            // Pure POSIX wrapper records the exact path passed for stat -c %s before delegating to real stat.
            writeExecutable(fakeBin.resolve("stat"), "#!/bin/sh\n"
                    + "if [ \"$#\" -ge 4 ] && [ \"$2\" = \"%s\" ]; then\n"
                    + "  printf '%s' \"$4\" > '" + statLogPosix + "'\n"
                    + "fi\n"
                    + "exec '" + realStat + "' \"$@\"\n");

            DockerSandboxOptions options = DockerSandboxOptions.builder("alpine:3.20")
                    .workspaceDir(rootPosix)
                    .policy(WorkspacePolicy.builder()
                            .allowCommands(true)
                            .maxListEntries(10)
                            .maxScannedEntries(10)
                            .build())
                    .build();
            DockerWorkspaceFiles files = new DockerWorkspaceFiles(
                    "cid-test", options, posixShellRunner(sh, fakeBin));

            DirectoryListing listing = files.listWithMetadata("", CancellationToken.none());
            assertFalse(listing.truncated());
            assertEquals(1, listing.scannedEntries());
            assertEquals(1, listing.entries().size());
            FileInfo entry = listing.entries().get(0);
            assertFalse(entry.directory());
            assertEquals(expectedName, entry.path());
            assertEquals(expectedName, DockerWorkspaceFiles.normalizeLogicalPath(entry.path()));
            assertEquals(321L, entry.sizeBytes());
            assertEquals(expectedEntry, Files.readString(statLog, StandardCharsets.UTF_8));
            return;
        }

        // Windows NTFS forbids newlines in filenames; run the synthetic [ wrapper solely under bash
        // so Dash /bin/sh never executes bash-specific syntax.
        String bash = findBashShell();
        assumeTrue(bash != null, "bash is required for synthetic trailing-newline fallback test");
        String rootPosix = toPosixPath(bash, workDir);
        String statLogPosix = toPosixPath(bash, statLog);
        String expectedEntry = rootPosix + "/" + expectedName;

        // Fake find invokes LIST_SCRIPT's real inner sh -c encoder with embedded and trailing newlines.
        writeExecutable(fakeBin.resolve("find"), "#!/bin/sh\n"
                + "while [ \"$#\" -gt 0 ] && [ \"$1\" != \"-exec\" ]; do shift; done\n"
                + "shift\n"
                + "sh_cmd=\"$1\"; shift\n"
                + "sh_flag=\"$1\"; shift\n"
                + "sh_script=\"$1\"; shift\n"
                + "sh_arg0=\"$1\"; shift\n"
                + "nl='\n'\n"
                + "entry_s=$(printf '%s/a_b%sc%s' '" + rootPosix + "' \"$nl\" \"$nl\" && printf x)\n"
                + "entry=${entry_s%x}\n"
                + "exec \"$sh_cmd\" \"$sh_flag\" \"$sh_script\" \"$sh_arg0\" \"$entry\"\n");
        // Fake readlink preserves the embedded and trailing newlines without stripping them.
        writeExecutable(fakeBin.resolve("readlink"), "#!/bin/sh\n"
                + "if [ \"$1\" = \"-f\" ]; then shift; fi\n"
                + "if [ \"$1\" = \"--\" ]; then shift; fi\n"
                + "printf '%s\\n' \"$1\"\n");
        // Fake stat records the exact path passed for -c %s and returns deterministic metadata.
        writeExecutable(fakeBin.resolve("stat"), "#!/bin/sh\n"
                + "fmt=\"$2\"\n"
                + "target=\"$4\"\n"
                + "if [ \"$fmt\" = \"%s\" ]; then\n"
                + "  printf '%s' \"$target\" > '" + statLogPosix + "'\n"
                + "  printf '321\\n'\n"
                + "elif [ \"$fmt\" = \"%Y\" ]; then\n"
                + "  printf '1700000009\\n'\n"
                + "else\n"
                + "  exit 1\n"
                + "fi\n");

        String testWrapperPrefix = "ja_nl='\n'\n"
                + "ja_mock_s=$(printf '%s/a_b%sc%s' '" + rootPosix + "' \"$ja_nl\" \"$ja_nl\" && printf x)\n"
                + "ja_mock_entry=${ja_mock_s%x}\n"
                + "[() {\n"
                + "  if builtin [ \"$#\" -eq 3 ] && builtin [ \"$1\" = \"-e\" ] && builtin [ \"$2\" = \"$ja_mock_entry\" ]; then\n"
                + "    return 0\n"
                + "  fi\n"
                + "  if builtin [ \"$#\" -eq 3 ] && builtin [ \"$1\" = \"-d\" ] && builtin [ \"$2\" = \"$ja_mock_entry\" ]; then\n"
                + "    return 1\n"
                + "  fi\n"
                + "  builtin [ \"$@\"\n"
                + "}\n";
        DockerCliRunner runner = (argv, stdin, timeout, maxBytes, cancel) -> {
            int scriptIdx = argv.indexOf("-c") + 1;
            String script = testWrapperPrefix + argv.get(scriptIdx);
            List<String> scriptArgs = argv.subList(scriptIdx + 2, argv.size());
            try {
                return execScript(bash, script, scriptArgs, stdin, maxBytes, fakeBin);
            } catch (IOException | InterruptedException error) {
                throw new RuntimeException(error);
            }
        };

        DockerSandboxOptions options = DockerSandboxOptions.builder("alpine:3.20")
                .workspaceDir(rootPosix)
                .policy(WorkspacePolicy.builder()
                        .allowCommands(true)
                        .maxListEntries(10)
                        .maxScannedEntries(10)
                        .build())
                .build();
        DockerWorkspaceFiles files = new DockerWorkspaceFiles("cid-test", options, runner);

        DirectoryListing listing = files.listWithMetadata("", CancellationToken.none());
        assertFalse(listing.truncated());
        assertEquals(1, listing.scannedEntries());
        assertEquals(1, listing.entries().size());
        FileInfo entry = listing.entries().get(0);
        assertFalse(entry.directory());
        assertEquals(expectedName, entry.path());
        assertEquals(expectedName, DockerWorkspaceFiles.normalizeLogicalPath(entry.path()));
        assertEquals(321L, entry.sizeBytes());
        assertEquals(Instant.ofEpochSecond(1700000009L), entry.lastModified());
        assertEquals(expectedEntry, Files.readString(statLog, StandardCharsets.UTF_8));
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

    private static String findPosixShell() {
        Path gitSh = Path.of("C:\\Program Files\\Git\\bin\\sh.exe");
        if (Files.isRegularFile(gitSh)) {
            return gitSh.toString();
        }
        try {
            DockerCliRunner.DockerCliResult check = execProcess(List.of("sh", "-c", "echo ok"), 64);
            if (check.exitCode() == 0 && "ok".equals(check.stdoutUtf8().trim())) {
                return "sh";
            }
        } catch (IOException | InterruptedException ignored) {
            // Unavailable on this host.
        }
        return null;
    }

    /**
     * Locates {@code bash} explicitly for tests requiring bash builtins on non-POSIX filesystems
     * (such as Windows NTFS) so ordinary Dash {@code /bin/sh} paths never receive bash syntax.
     */
    private static String findBashShell() {
        for (Path candidate : List.of(
                Path.of("C:\\Program Files\\Git\\bin\\bash.exe"),
                Path.of("C:\\Program Files\\Git\\usr\\bin\\bash.exe"))) {
            if (Files.isRegularFile(candidate)) {
                return candidate.toString();
            }
        }
        try {
            DockerCliRunner.DockerCliResult check = execProcess(List.of("bash", "-c", "echo ok"), 64);
            if (check.exitCode() == 0 && "ok".equals(check.stdoutUtf8().trim())) {
                return "bash";
            }
        } catch (IOException | InterruptedException ignored) {
            // Unavailable on this host.
        }
        return null;
    }

    private static String toPosixPath(String sh, Path path) throws IOException, InterruptedException {
        String normalized = path.toAbsolutePath().toString().replace('\\', '/');
        String helper = "if command -v cygpath >/dev/null 2>&1; then p=$(cygpath -u \"$1\"); else p=\"$1\"; fi\n"
                + "readlink -f -- \"$p\" 2>/dev/null || printf '%s\\n' \"$p\"\n";
        DockerCliRunner.DockerCliResult res = execScript(
                sh, helper, List.of(normalized), new byte[0], 4096, null);
        assertEquals(0, res.exitCode(), () -> "Failed converting path: " + res.stderrUtf8());
        return res.stdoutUtf8().trim();
    }

    private static String resolveCommandPath(String sh, String command) throws IOException, InterruptedException {
        DockerCliRunner.DockerCliResult res = execProcess(
                List.of(sh, "-c", "command -v " + command), 4096);
        assertEquals(0, res.exitCode(), () -> "Command unavailable: " + command);
        return res.stdoutUtf8().trim();
    }

    private static void writeExecutable(Path target, String content) throws IOException {
        Files.writeString(target, content, StandardCharsets.UTF_8);
        if (!target.toFile().setExecutable(true, false)) {
            throw new IOException("Failed to mark test helper script executable: " + target);
        }
    }

    private static DockerCliRunner posixShellRunner(String sh, Path fakeBin) {
        return (argv, stdin, timeout, maxBytes, cancel) -> {
            int scriptIdx = argv.indexOf("-c") + 1;
            String script = argv.get(scriptIdx);
            List<String> scriptArgs = argv.subList(scriptIdx + 2, argv.size());
            try {
                return execScript(sh, script, scriptArgs, stdin, maxBytes, fakeBin);
            } catch (IOException | InterruptedException error) {
                throw new RuntimeException(error);
            }
        };
    }

    /**
     * Executes {@code script} verbatim from a temporary {@code .sh} file so Windows JDK
     * {@link ProcessBuilder} never corrupts embedded quotes, backslashes, or newlines inside argv.
     */
    private static DockerCliRunner.DockerCliResult execScript(
            String sh,
            String script,
            List<String> args,
            byte[] stdin,
            int maxBytes,
            Path fakeBin) throws IOException, InterruptedException {
        Path scriptFile = Files.createTempFile("ja-list-script-", ".sh");
        try {
            Files.writeString(scriptFile, script, StandardCharsets.UTF_8);
            List<String> cmd = new ArrayList<>();
            cmd.add(sh);
            cmd.add(scriptFile.toAbsolutePath().toString());
            cmd.addAll(args);
            return execProcess(cmd, stdin, maxBytes, fakeBin);
        } finally {
            Files.deleteIfExists(scriptFile);
        }
    }

    private static DockerCliRunner.DockerCliResult execProcess(List<String> command, int maxBytes)
            throws IOException, InterruptedException {
        return execProcess(command, new byte[0], maxBytes, null);
    }

    private static DockerCliRunner.DockerCliResult execProcess(
            List<String> command, byte[] stdin, int maxBytes, Path fakeBin)
            throws IOException, InterruptedException {
        long start = System.nanoTime();
        ProcessBuilder pb = new ProcessBuilder(command);
        java.util.Map<String, String> env = pb.environment();
        env.put("MSYS_NO_PATHCONV", "1");
        env.put("MSYS2_ARG_CONV_EXCL", "*");
        Path gitUsrBin = Path.of("C:\\Program Files\\Git\\usr\\bin");
        if (fakeBin != null || Files.isDirectory(gitUsrBin)) {
            String existing = env.getOrDefault("PATH", env.getOrDefault("Path", ""));
            StringBuilder pathBuilder = new StringBuilder();
            if (fakeBin != null) {
                pathBuilder.append(fakeBin.toAbsolutePath());
            }
            if (Files.isDirectory(gitUsrBin)) {
                if (!pathBuilder.isEmpty()) {
                    pathBuilder.append(java.io.File.pathSeparator);
                }
                pathBuilder.append(gitUsrBin);
            }
            if (!existing.isEmpty()) {
                if (!pathBuilder.isEmpty()) {
                    pathBuilder.append(java.io.File.pathSeparator);
                }
                pathBuilder.append(existing);
            }
            String updated = pathBuilder.toString();
            env.put("PATH", updated);
            env.put("Path", updated);
        }
        Process process = pb.start();
        if (stdin != null && stdin.length > 0) {
            process.getOutputStream().write(stdin);
        }
        process.getOutputStream().close();
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        Thread errReader = new Thread(() -> {
            try {
                process.getErrorStream().transferTo(stderr);
            } catch (IOException ignored) {
                // Stream closed.
            }
        });
        errReader.setDaemon(true);
        errReader.start();
        byte[] buf = new byte[4096];
        boolean truncated = false;
        int read;
        while ((read = process.getInputStream().read(buf)) >= 0) {
            int remaining = maxBytes - stdout.size();
            if (remaining <= 0) {
                truncated = true;
            } else if (read > remaining) {
                stdout.write(buf, 0, remaining);
                truncated = true;
            } else {
                stdout.write(buf, 0, read);
            }
        }
        boolean finished = process.waitFor(30L, TimeUnit.SECONDS);
        if (!finished) {
            process.destroyForcibly();
            errReader.join(1000L);
            return new DockerCliRunner.DockerCliResult(
                    -1, stdout.toByteArray(), stderr.toByteArray(), true, truncated,
                    Duration.ofNanos(System.nanoTime() - start));
        }
        errReader.join(5000L);
        return new DockerCliRunner.DockerCliResult(
                process.exitValue(), stdout.toByteArray(), stderr.toByteArray(), false, truncated,
                Duration.ofNanos(System.nanoTime() - start));
    }
}
