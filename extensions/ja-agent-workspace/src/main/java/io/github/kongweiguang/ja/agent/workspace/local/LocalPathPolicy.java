/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.workspace.local;

import io.github.kongweiguang.ja.agent.workspace.WorkspaceException;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;

/**
 * Enforces strict logical-to-host path confinement for local workspace adapters.
 *
 * <p>{@link Mode#SANDBOXED} anchors every relative path to one canonical root directory and rejects
 * absolute paths, Windows drive/UNC syntax, NTFS alternate data streams, {@code ..} segments, NUL
 * bytes, and escaping symlinks or junctions. {@link Mode#ROOTED} permits access only within an
 * explicit whitelist of canonical root directories while keeping the same traversal and symlink
 * checks.
 *
 * @author kongweiguang
 */
public final class LocalPathPolicy {
    /** Confinement mode governing accepted logical paths. */
    public enum Mode {
        /** Single root directory; only relative paths inside the root are accepted. */
        SANDBOXED,
        /** Multiple whitelisted root directories; relative paths target the primary root. */
        ROOTED
    }

    private final Mode mode;
    private final List<Path> allowedRoots;

    private LocalPathPolicy(Mode mode, List<Path> allowedRoots) {
        this.mode = Objects.requireNonNull(mode, "mode");
        this.allowedRoots = List.copyOf(allowedRoots);
    }

    /** Creates a strict single-root policy rejecting all absolute, drive, and UNC paths. */
    public static LocalPathPolicy sandboxed(Path rootDir) {
        Objects.requireNonNull(rootDir, "rootDir");
        return new LocalPathPolicy(Mode.SANDBOXED, List.of(canonicalizeRoot(rootDir)));
    }

    /** Creates a multi-root whitelist policy; the first root serves relative logical paths. */
    public static LocalPathPolicy rooted(List<Path> allowedRoots) {
        Objects.requireNonNull(allowedRoots, "allowedRoots");
        if (allowedRoots.isEmpty()) {
            throw new IllegalArgumentException("allowedRoots cannot be empty");
        }
        List<Path> canonical = new ArrayList<>(allowedRoots.size());
        for (Path root : allowedRoots) {
            Objects.requireNonNull(root, "allowedRoot");
            Path resolved = canonicalizeRoot(root);
            if (!canonical.contains(resolved)) {
                canonical.add(resolved);
            }
        }
        return new LocalPathPolicy(Mode.ROOTED, canonical);
    }

    /** Returns the confinement mode. */
    public Mode mode() {
        return mode;
    }

    /** Returns an immutable snapshot of canonicalized allowed root directories. */
    public List<Path> allowedRoots() {
        return List.copyOf(allowedRoots);
    }

    /** Returns the primary (first) canonical root directory. */
    public Path primaryRoot() {
        return allowedRoots.getFirst();
    }

    /** Returns whether {@code candidate} equals one of the configured allowed root directories. */
    public boolean isAllowedRoot(Path candidate) {
        Objects.requireNonNull(candidate, "candidate");
        Path normalized = candidate.toAbsolutePath().normalize();
        for (Path root : allowedRoots) {
            if (normalized.equals(root)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Validates and resolves a logical workspace path into a confined host {@link Path}.
     *
     * <p>Every existing prefix along the resolved path is verified via {@link Path#toRealPath}
     * (failing closed on dangling or unreadable links) so both POSIX symlinks and Windows NTFS
     * junctions cannot escape the matched root directory.
     */
    public Path resolve(String logicalPath) {
        if (logicalPath != null && logicalPath.indexOf('\0') >= 0) {
            throw WorkspaceException.invalidPath("Workspace path cannot contain NUL byte");
        }
        if (logicalPath == null || logicalPath.isEmpty() || ".".equals(logicalPath)) {
            return primaryRoot();
        }

        String slashPath = logicalPath.replace('\\', '/');
        if (slashPath.startsWith("//?/") || slashPath.startsWith("//./")) {
            throw WorkspaceException.invalidPath("Device namespace paths are not allowed: " + logicalPath);
        }

        boolean hasDrivePrefix = hasWindowsDrivePrefix(slashPath);
        boolean isUnc = slashPath.startsWith("//");
        boolean isAbsoluteSlash = slashPath.startsWith("/");
        boolean isAbsoluteOrDrive = hasDrivePrefix || isUnc || isAbsoluteSlash;

        if (hasDrivePrefix && (slashPath.length() == 2 || slashPath.charAt(2) != '/')) {
            throw WorkspaceException.invalidPath("Drive-relative paths are not allowed: " + logicalPath);
        }

        if (mode == Mode.SANDBOXED && isAbsoluteOrDrive) {
            throw WorkspaceException.invalidPath(
                    "Absolute, drive, or UNC paths are not allowed in SANDBOXED workspace: " + logicalPath);
        }

        validateSegments(slashPath, hasDrivePrefix);

        Path matchedRoot;
        Path candidate;
        if (isAbsoluteOrDrive) {
            candidate = Path.of(logicalPath).toAbsolutePath().normalize();
            matchedRoot = findContainingRoot(candidate);
            if (matchedRoot == null) {
                throw WorkspaceException.accessDenied(
                        "Path is outside allowed workspace roots: " + logicalPath);
            }
        } else {
            matchedRoot = primaryRoot();
            String relative = stripLeadingDotSegments(slashPath);
            candidate = relative.isEmpty() ? matchedRoot : matchedRoot.resolve(relative).normalize();
            if (!candidate.startsWith(matchedRoot)) {
                throw WorkspaceException.accessDenied(
                        "Path escapes workspace root: " + logicalPath);
            }
        }

        verifyExistingPrefixesContained(matchedRoot, candidate, logicalPath);
        return candidate;
    }

    /**
     * Converts a confined host path back to a stable forward-slash logical representation.
     *
     * <p>Paths inside the primary root render relative to that root so round-tripping through
     * {@link #resolve(String)} remains portable; secondary-root entries in {@link Mode#ROOTED}
     * retain their normalized absolute form so subsequent calls target the same root. POSIX names
     * with literal backslashes, colons, or NUL bytes fail because logical paths cannot encode them
     * without aliasing another entry.
     */
    public String toLogicalPath(Path hostPath) {
        Objects.requireNonNull(hostPath, "hostPath");
        Path normalized = hostPath.toAbsolutePath().normalize();
        Path primary = primaryRoot();
        if (normalized.equals(primary)) {
            return "";
        }
        if (normalized.startsWith(primary)) {
            Path relative = primary.relativize(normalized);
            validateRepresentablePath(relative);
            return relative.toString().replace('\\', '/');
        }
        Path matched = findContainingRoot(normalized);
        if (matched == null) {
            throw WorkspaceException.accessDenied("Path is outside allowed workspace roots");
        }
        validateRepresentablePath(normalized);
        return normalized.toString().replace('\\', '/');
    }

    /**
     * Rejects POSIX filename segments that cannot round-trip through slash-separated logical paths;
     * Windows filesystem rules already prohibit these characters in actual filename segments.
     */
    static void validateRepresentableSegment(String segment, boolean posix) {
        if (posix && (segment.indexOf('\\') >= 0 || segment.indexOf(':') >= 0 || segment.indexOf('\0') >= 0)) {
            throw WorkspaceException.invalidPath(
                    "POSIX entry name cannot be represented unambiguously as a workspace logical path");
        }
    }

    /** Checks each path element for characters that cannot be emitted unambiguously as a logical path. */
    private static void validateRepresentablePath(Path path) {
        boolean posix = File.separatorChar == '/';
        for (Path segment : path) {
            validateRepresentableSegment(segment.toString(), posix);
        }
    }

    /** Returns a deterministic SHA-256 hex digest covering mode and canonical root paths. */
    public String fingerprint() {
        StringBuilder canonical = new StringBuilder("v1|mode=").append(mode.name());
        for (Path root : allowedRoots) {
            String text = root.toString();
            canonical.append('|').append(text.length()).append(':').append(text);
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(
                    digest.digest(canonical.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 algorithm is unavailable", error);
        }
    }

    /** Rejects {@code ..} segments and disallowed colons before path normalization can hide them. */
    private void validateSegments(String slashPath, boolean hasDrivePrefix) {
        String[] parts = slashPath.split("/", -1);
        for (int i = 0; i < parts.length; i++) {
            String segment = parts[i];
            if ("..".equals(segment)) {
                throw WorkspaceException.invalidPath(
                        "Parent directory traversal ('..') is not allowed: " + slashPath);
            }
            if (segment.indexOf(':') >= 0) {
                boolean allowedDriveSegment = mode == Mode.ROOTED
                        && hasDrivePrefix
                        && i == 0
                        && segment.length() == 2;
                if (!allowedDriveSegment) {
                    throw WorkspaceException.invalidPath(
                            "Colon is not allowed in workspace path segment: " + slashPath);
                }
            }
        }
    }

    /** Removes harmless leading {@code .} segments after traversal validation has passed. */
    private static String stripLeadingDotSegments(String slashPath) {
        String[] parts = slashPath.split("/");
        List<String> kept = new ArrayList<>(parts.length);
        for (String part : parts) {
            if (!part.isEmpty() && !".".equals(part)) {
                kept.add(part);
            }
        }
        return String.join("/", kept);
    }

    /** Finds the first canonical allowed root containing {@code candidate}, or {@code null}. */
    private Path findContainingRoot(Path candidate) {
        for (Path root : allowedRoots) {
            if (candidate.startsWith(root)) {
                return root;
            }
        }
        return null;
    }

    /**
     * Checks every existing path prefix via {@link Path#toRealPath} to block both POSIX symlinks
     * and Windows NTFS junctions escaping {@code matchedRoot}.
     */
    private static void verifyExistingPrefixesContained(
            Path matchedRoot, Path candidate, String logicalPath) {
        if (candidate.equals(matchedRoot)) {
            return;
        }
        Path relative = matchedRoot.relativize(candidate);
        Path current = matchedRoot;
        for (Path segment : relative) {
            current = current.resolve(segment);
            if (!Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                break;
            }
            try {
                Path real = current.toRealPath();
                if (!real.startsWith(matchedRoot)) {
                    throw WorkspaceException.accessDenied(
                            "Symbolic link or junction escapes workspace root: " + logicalPath);
                }
            } catch (IOException error) {
                // Fail closed when a symlink/reparse point is dangling or cannot be resolved safely.
                throw WorkspaceException.accessDenied(
                        "Unresolvable symbolic link is not allowed in workspace: " + logicalPath);
            }
        }
    }

    /** Resolves symlinks on the deepest existing ancestor so missing roots stay canonical. */
    private static Path canonicalizeRoot(Path root) {
        Path normalized = root.toAbsolutePath().normalize();
        if (Files.exists(normalized)) {
            try {
                return normalized.toRealPath();
            } catch (IOException error) {
                throw WorkspaceException.ioFailure(
                        "Failed to resolve canonical workspace root: " + root, error);
            }
        }
        Deque<Path> missing = new ArrayDeque<>();
        Path cursor = normalized;
        while (cursor != null && !Files.exists(cursor)) {
            Path fileName = cursor.getFileName();
            if (fileName != null) {
                missing.addFirst(fileName);
            }
            cursor = cursor.getParent();
        }
        if (cursor == null) {
            return normalized;
        }
        try {
            Path base = cursor.toRealPath();
            for (Path part : missing) {
                base = base.resolve(part);
            }
            return base.normalize();
        } catch (IOException error) {
            throw WorkspaceException.ioFailure(
                    "Failed to resolve canonical workspace root ancestor: " + root, error);
        }
    }

    /** Returns whether {@code path} begins with an ASCII Windows drive designator such as {@code C:}. */
    private static boolean hasWindowsDrivePrefix(String path) {
        if (path.length() < 2) {
            return false;
        }
        char first = path.charAt(0);
        boolean asciiLetter = (first >= 'A' && first <= 'Z') || (first >= 'a' && first <= 'z');
        return asciiLetter && path.charAt(1) == ':';
    }
}
