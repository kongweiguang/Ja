/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.workspace.local;

import io.github.kongweiguang.ja.agent.workspace.WorkspaceException;
import io.github.kongweiguang.ja.agent.workspace.WorkspaceFiles;
import io.github.kongweiguang.ja.agent.workspace.WorkspacePolicy;
import io.github.kongweiguang.ja.agent.workspace.file.FileContent;
import io.github.kongweiguang.ja.agent.workspace.file.FileInfo;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * Pure JDK NIO implementation of {@link WorkspaceFiles} confined by {@link LocalPathPolicy}.
 *
 * <p>Reads stream into a bounded buffer to prevent TOCTOU growth from causing OOM, and writes use
 * a sibling temporary file plus atomic replace (falling back to standard replace when the host
 * filesystem lacks atomic move).
 *
 * @author kongweiguang
 */
final class LocalWorkspaceFiles implements WorkspaceFiles {
    private static final int READ_BUFFER_BYTES = 8192;

    private final LocalPathPolicy pathPolicy;
    private final WorkspacePolicy policy;

    LocalWorkspaceFiles(LocalPathPolicy pathPolicy, WorkspacePolicy policy) {
        this.pathPolicy = Objects.requireNonNull(pathPolicy, "pathPolicy");
        this.policy = Objects.requireNonNull(policy, "policy");
    }

    /** Lists direct entries sorted deterministically by logical path up to {@code maxListEntries}. */
    @Override
    public List<FileInfo> list(String path, CancellationToken cancellation) {
        CancellationToken token = safeToken(cancellation);
        token.throwIfCancelled();
        Path directory = pathPolicy.resolve(path);
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
            throw WorkspaceException.notFound("Directory does not exist: " + displayPath(path));
        }
        if (!Files.isDirectory(directory)) {
            throw WorkspaceException.invalidPath("Path is not a directory: " + displayPath(path));
        }
        List<FileInfo> entries = new ArrayList<>();
        try (Stream<Path> children = Files.list(directory)) {
            List<Path> sorted = children
                    .sorted(Comparator.comparing(child -> Objects.toString(child.getFileName(), "")))
                    .toList();
            for (Path child : sorted) {
                token.throwIfCancelled();
                if (entries.size() >= policy.maxListEntries()) {
                    break;
                }
                if (isConfinedEntry(child)) {
                    entries.add(toFileInfo(child));
                }
            }
            return List.copyOf(entries);
        } catch (IOException error) {
            throw WorkspaceException.ioFailure(
                    "Failed to list directory: " + displayPath(path), error);
        }
    }

    /** Reads a regular file with both pre-check and streaming byte-budget enforcement. */
    @Override
    public FileContent read(String path, CancellationToken cancellation) {
        CancellationToken token = safeToken(cancellation);
        token.throwIfCancelled();
        Path file = pathPolicy.resolve(path);
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            throw WorkspaceException.notFound("File does not exist: " + displayPath(path));
        }
        if (Files.isDirectory(file)) {
            throw WorkspaceException.invalidPath("Cannot read directory as file: " + displayPath(path));
        }
        long maxReadBytes = policy.maxReadBytes();
        try {
            long reportedSize = Files.size(file);
            if (reportedSize > maxReadBytes) {
                throw WorkspaceException.limitExceeded(
                        "File '" + displayPath(path) + "' size (" + reportedSize
                                + " bytes) exceeds maxReadBytes (" + maxReadBytes + ")");
            }
            byte[] data = readBounded(file, path, maxReadBytes, token);
            return FileContent.ofBytes(data, detectMimeType(file));
        } catch (IOException error) {
            throw WorkspaceException.ioFailure("Failed to read file: " + displayPath(path), error);
        }
    }

    /** Writes atomically via a temporary sibling file after verifying parent containment. */
    @Override
    public FileInfo write(String path, FileContent content, CancellationToken cancellation) {
        CancellationToken token = safeToken(cancellation);
        token.throwIfCancelled();
        Objects.requireNonNull(content, "content");
        if (content.sizeBytes() > policy.maxWriteBytes()) {
            throw WorkspaceException.limitExceeded(
                    "Payload size (" + content.sizeBytes()
                            + " bytes) exceeds maxWriteBytes (" + policy.maxWriteBytes() + ")");
        }
        Path target = pathPolicy.resolve(path);
        if (pathPolicy.isAllowedRoot(target)) {
            throw WorkspaceException.invalidPath("Cannot write directly to workspace root");
        }
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) && Files.isDirectory(target)) {
            throw WorkspaceException.invalidPath("Cannot overwrite directory with file: " + displayPath(path));
        }
        Path parent = target.getParent();
        if (parent == null) {
            throw WorkspaceException.invalidPath("Target path has no parent directory: " + displayPath(path));
        }
        Path tempFile = null;
        try {
            Files.createDirectories(parent);
            // Re-validate after creating directories to guard against concurrent symlink substitution.
            target = pathPolicy.resolve(path);
            parent = target.getParent();
            if (parent == null) {
                throw WorkspaceException.invalidPath("Target path has no parent directory: " + displayPath(path));
            }
            tempFile = Files.createTempFile(parent, ".ja-tmp-", ".part");
            token.throwIfCancelled();
            Files.write(tempFile, content.content());
            token.throwIfCancelled();
            moveReplacing(tempFile, target);
            tempFile = null;
            return toFileInfo(target);
        } catch (IOException error) {
            throw WorkspaceException.ioFailure("Failed to write file: " + displayPath(path), error);
        } finally {
            if (tempFile != null) {
                try {
                    Files.deleteIfExists(tempFile);
                } catch (IOException ignored) {
                    // Best-effort temp cleanup must not mask the primary failure or cancellation.
                }
            }
        }
    }

    /** Deletes a file or empty directory; missing targets return {@code false} idempotently. */
    @Override
    public boolean delete(String path, CancellationToken cancellation) {
        CancellationToken token = safeToken(cancellation);
        token.throwIfCancelled();
        Path target = pathPolicy.resolve(path);
        if (pathPolicy.isAllowedRoot(target)) {
            throw WorkspaceException.accessDenied("Cannot delete workspace root directory");
        }
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        try {
            return Files.deleteIfExists(target);
        } catch (DirectoryNotEmptyException error) {
            throw WorkspaceException.invalidPath(
                    "Directory is not empty and cannot be deleted: " + displayPath(path));
        } catch (IOException error) {
            throw WorkspaceException.ioFailure("Failed to delete path: " + displayPath(path), error);
        }
    }

    /** Returns metadata for an existing entry, or {@link Optional#empty()} when absent. */
    @Override
    public Optional<FileInfo> stat(String path, CancellationToken cancellation) {
        CancellationToken token = safeToken(cancellation);
        token.throwIfCancelled();
        Path target = pathPolicy.resolve(path);
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            return Optional.empty();
        }
        try {
            return Optional.of(toFileInfo(target));
        } catch (IOException error) {
            throw WorkspaceException.ioFailure("Failed to stat path: " + displayPath(path), error);
        }
    }

    /** Reads bytes incrementally while honoring cancellation and guarding against TOCTOU growth. */
    private static byte[] readBounded(
            Path file, String logicalPath, long maxReadBytes, CancellationToken token) throws IOException {
        try (InputStream in = Files.newInputStream(file);
                ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[READ_BUFFER_BYTES];
            long total = 0L;
            int read;
            while ((read = in.read(buffer)) != -1) {
                token.throwIfCancelled();
                total += read;
                if (total > maxReadBytes) {
                    throw WorkspaceException.limitExceeded(
                            "File '" + displayPath(logicalPath)
                                    + "' exceeds maxReadBytes (" + maxReadBytes + ")");
                }
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        }
    }

    /** Prefers atomic replace and falls back cleanly on filesystems lacking atomic move. */
    private static void moveReplacing(Path tempFile, Path target) throws IOException {
        try {
            Files.move(
                    tempFile,
                    target,
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException unsupported) {
            Files.move(tempFile, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** Skips directory entries whose real path escapes the allowed root without failing the listing. */
    private boolean isConfinedEntry(Path entry) {
        try {
            String logical = pathPolicy.toLogicalPath(entry);
            pathPolicy.resolve(logical);
            return true;
        } catch (WorkspaceException error) {
            return false;
        }
    }

    /** Converts filesystem attributes into a logical {@link FileInfo} using one syscall. */
    private FileInfo toFileInfo(Path path) throws IOException {
        BasicFileAttributes attrs = Files.readAttributes(
                path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        String logical = pathPolicy.toLogicalPath(path);
        String display = logical.isEmpty() ? "." : logical;
        return new FileInfo(
                display,
                attrs.isDirectory(),
                attrs.isDirectory() ? 0L : attrs.size(),
                attrs.lastModifiedTime().toInstant());
    }

    /** Infers a safe MIME type for common text files, falling back to octet-stream. */
    private static String detectMimeType(Path file) {
        Path fileName = file.getFileName();
        String name = fileName == null ? "" : fileName.toString().toLowerCase(Locale.ROOT);
        if (name.endsWith(".json")) {
            return "application/json";
        }
        if (name.endsWith(".xml")) {
            return "application/xml";
        }
        if (name.endsWith(".md")) {
            return "text/markdown; charset=utf-8";
        }
        if (name.endsWith(".txt")
                || name.endsWith(".java")
                || name.endsWith(".yaml")
                || name.endsWith(".yml")
                || name.endsWith(".properties")
                || name.endsWith(".csv")
                || name.endsWith(".log")
                || name.endsWith(".sql")
                || name.endsWith(".toml")
                || name.endsWith(".sh")
                || name.endsWith(".py")
                || name.endsWith(".js")
                || name.endsWith(".ts")
                || name.endsWith(".html")
                || name.endsWith(".css")) {
            return FileContent.UTF8_TEXT_MIME_TYPE;
        }
        return FileContent.DEFAULT_MIME_TYPE;
    }

    /** Normalizes nullable cancellation tokens to the never-cancelled singleton. */
    private static CancellationToken safeToken(CancellationToken cancellation) {
        return cancellation == null ? CancellationToken.none() : cancellation;
    }

    /** Formats empty or null paths consistently for diagnostics. */
    private static String displayPath(String path) {
        return path == null || path.isBlank() ? "." : path;
    }
}
