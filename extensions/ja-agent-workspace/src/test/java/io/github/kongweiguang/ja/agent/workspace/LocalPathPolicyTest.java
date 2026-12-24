/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.workspace.file.FileInfo;
import io.github.kongweiguang.ja.agent.workspace.local.LocalPathPolicy;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for {@link LocalPathPolicy} traversal, host-escape, symlink, and multi-root checks.
 *
 * @author kongweiguang
 */
class LocalPathPolicyTest {
    @TempDir
    Path tempDir;

    /** Keeps whitespace and newline characters in valid logical paths while rejecting empty and NUL paths. */
    @Test
    void fileInfoPreservesLosslessLogicalPaths() {
        assertEquals("   ", new FileInfo("   ", false, 0L, Instant.EPOCH).path());
        assertEquals(".\n", new FileInfo(".\n", false, 0L, Instant.EPOCH).path());
        assertThrows(IllegalArgumentException.class, () -> new FileInfo("", false, 0L, Instant.EPOCH));
        assertThrows(IllegalArgumentException.class, () -> new FileInfo("a\0b", false, 0L, Instant.EPOCH));
    }

    /** Verifies valid relative paths round-trip while whitespace-only paths follow host filesystem rules. */
    @Test
    void sandboxedResolvesValidRelativePathsAndRoundTrips() throws IOException {
        Path root = Files.createDirectories(tempDir.resolve("sandbox"));
        LocalPathPolicy policy = LocalPathPolicy.sandboxed(root);

        assertEquals(root.toRealPath(), policy.resolve(""));
        assertEquals(root.toRealPath(), policy.resolve("."));
        try {
            assertNotEquals(root.toRealPath(), policy.resolve("   "));
        } catch (InvalidPathException | WorkspaceException error) {
            if (File.separatorChar == '/') {
                throw error;
            }
        }

        Path nested = policy.resolve("./src/main/App.java");
        assertEquals(root.toRealPath().resolve("src").resolve("main").resolve("App.java"), nested);
        assertEquals("src/main/App.java", policy.toLogicalPath(nested));

        Path backslash = policy.resolve("docs\\guide.md");
        assertEquals("docs/guide.md", policy.toLogicalPath(backslash));
    }

    /** Keeps a trailing newline path segment distinct from the workspace root when supported. */
    @Test
    void resolvesTrailingNewlinePathAsAChild() throws IOException {
        Path root = Files.createDirectories(tempDir.resolve("sandbox-newline"));
        LocalPathPolicy policy = LocalPathPolicy.sandboxed(root);

        Path resolved;
        try {
            resolved = policy.resolve(".\n");
        } catch (InvalidPathException | WorkspaceException error) {
            if (File.separatorChar == '/') {
                throw error;
            }
            Assumptions.assumeTrue(
                    false,
                    "Windows filename restrictions may reject a newline path segment: " + error.getMessage());
            return;
        }

        assertNotEquals(policy.primaryRoot(), resolved);
        if (File.separatorChar == '/') {
            assertEquals(policy.primaryRoot().resolve(".\n"), resolved);
        }
    }

    /** Verifies returned POSIX entry segments cannot alias another slash-separated logical path. */
    @Test
    void rejectsUnrepresentablePosixEntryNamesInPrimaryAndSecondaryRoots() throws IOException {
        Assumptions.assumeTrue(File.separatorChar == '/', "Literal backslash filenames require POSIX");
        Path primary = Files.createDirectories(tempDir.resolve("primary"));
        Path secondary = Files.createDirectories(tempDir.resolve("secondary"));
        LocalPathPolicy primaryPolicy = LocalPathPolicy.sandboxed(primary);
        LocalPathPolicy rootedPolicy = LocalPathPolicy.rooted(List.of(primary, secondary));

        for (String name : List.of("a\\b.txt", "a:b.txt")) {
            assertThrows(WorkspaceException.class, () -> primaryPolicy.toLogicalPath(primary.resolve(name)));
            assertThrows(WorkspaceException.class, () -> rootedPolicy.toLogicalPath(secondary.resolve(name)));
        }

        Path secondaryWithBackslash = Files.createDirectories(tempDir.resolve("secondary\\root"));
        LocalPathPolicy rootedPolicyWithUnrepresentableRoot =
                LocalPathPolicy.rooted(List.of(primary, secondaryWithBackslash));
        WorkspaceException secondaryRootError = assertThrows(
                WorkspaceException.class,
                () -> rootedPolicyWithUnrepresentableRoot.toLogicalPath(secondaryWithBackslash.resolve("entry.txt")));
        assertEquals(JaErrorCode.INVALID_ARGUMENT, secondaryRootError.errorCode());
    }

    @Test
    void sandboxedBlocksTraversalAbsoluteDriveUncDeviceAdsAndNul() throws IOException {
        Path root = Files.createDirectories(tempDir.resolve("sandbox"));
        LocalPathPolicy policy = LocalPathPolicy.sandboxed(root);

        List<String> rejected = List.of(
                "..",
                "../secret.txt",
                "sub/../../secret.txt",
                "sub\\..\\..\\secret.txt",
                "/etc/passwd",
                "\\Windows\\System32",
                "C:\\Windows\\System32",
                "C:/Windows/System32",
                "c:relative.txt",
                "\\\\server\\share\\file.txt",
                "//server/share/file.txt",
                "\\\\?\\C:\\temp\\file.txt",
                "\\\\.\\pipe\\test",
                "file.txt:hiddenStream",
                "bad\0name.txt");

        for (String path : rejected) {
            assertThrows(WorkspaceException.class, () -> policy.resolve(path),
                    () -> "Expected rejection for path: " + path);
        }

        WorkspaceException trimmedNul = assertThrows(WorkspaceException.class, () -> policy.resolve(".\0"));
        assertEquals(JaErrorCode.INVALID_ARGUMENT, trimmedNul.errorCode());
    }

    @Test
    void sandboxedBlocksEscapingAndDanglingSymlinks() throws IOException {
        Path root = Files.createDirectories(tempDir.resolve("sandbox"));
        Path outside = Files.createDirectories(tempDir.resolve("outside"));
        Path secret = outside.resolve("secret.txt");
        Files.writeString(secret, "top-secret");

        Path escapingLink = root.resolve("escape.txt");
        Path escapingDirLink = root.resolve("escape-dir");
        Path danglingLink = root.resolve("dangling.txt");
        try {
            Files.createSymbolicLink(escapingLink, secret);
            Files.createSymbolicLink(escapingDirLink, outside);
            Files.createSymbolicLink(danglingLink, outside.resolve("missing.txt"));
        } catch (UnsupportedOperationException | IOException error) {
            Assumptions.assumeTrue(false, "Filesystem/OS does not permit creating symlinks: " + error.getMessage());
            return;
        }

        LocalPathPolicy policy = LocalPathPolicy.sandboxed(root);
        assertThrows(WorkspaceException.class, () -> policy.resolve("escape.txt"));
        assertThrows(WorkspaceException.class, () -> policy.resolve("escape-dir/secret.txt"));
        assertThrows(WorkspaceException.class, () -> policy.resolve("dangling.txt"));
    }

    @Test
    void rootedAllowsWhitelistedRootsAndBlocksOthers() throws IOException {
        Path rootA = Files.createDirectories(tempDir.resolve("rootA"));
        Path rootB = Files.createDirectories(tempDir.resolve("rootB"));
        Path forbidden = Files.createDirectories(tempDir.resolve("forbidden"));

        LocalPathPolicy policy = LocalPathPolicy.rooted(List.of(rootA, rootB));

        // Relative paths resolve under primary root (rootA).
        Path inPrimary = policy.resolve("alpha.txt");
        assertTrue(inPrimary.startsWith(rootA.toRealPath()));
        assertEquals("alpha.txt", policy.toLogicalPath(inPrimary));

        // Explicit path inside secondary root (rootB) is permitted and round-trips.
        Path inSecondaryTarget = rootB.toRealPath().resolve("sub/beta.txt");
        Path resolvedSecondary = policy.resolve(inSecondaryTarget.toString());
        assertEquals(inSecondaryTarget, resolvedSecondary);
        assertEquals(resolvedSecondary, policy.resolve(policy.toLogicalPath(resolvedSecondary)));

        // Non-whitelisted root and traversal remain rejected.
        assertThrows(WorkspaceException.class,
                () -> policy.resolve(forbidden.resolve("nope.txt").toString()));
        assertThrows(WorkspaceException.class,
                () -> policy.resolve(rootA.resolve("../forbidden/nope.txt").toString()));

        assertNotEquals(
                LocalPathPolicy.sandboxed(rootA).fingerprint(),
                policy.fingerprint());
    }
}
