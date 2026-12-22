/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.workspace.local.LocalPathPolicy;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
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

    @Test
    void sandboxedResolvesValidRelativePathsAndRoundTrips() throws IOException {
        Path root = Files.createDirectories(tempDir.resolve("sandbox"));
        LocalPathPolicy policy = LocalPathPolicy.sandboxed(root);

        assertEquals(root.toRealPath(), policy.resolve(""));
        assertEquals(root.toRealPath(), policy.resolve("."));
        assertEquals(root.toRealPath(), policy.resolve("   "));

        Path nested = policy.resolve("./src/main/App.java");
        assertEquals(root.toRealPath().resolve("src").resolve("main").resolve("App.java"), nested);
        assertEquals("src/main/App.java", policy.toLogicalPath(nested));

        Path backslash = policy.resolve("docs\\guide.md");
        assertEquals("docs/guide.md", policy.toLogicalPath(backslash));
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
