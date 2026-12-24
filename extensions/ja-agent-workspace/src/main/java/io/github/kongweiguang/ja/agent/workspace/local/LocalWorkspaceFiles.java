/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.workspace.local;

import io.github.kongweiguang.ja.agent.tool.ToolOutcomeUnknownException;
import io.github.kongweiguang.ja.agent.workspace.WorkspaceException;
import io.github.kongweiguang.ja.agent.workspace.WorkspaceFiles;
import io.github.kongweiguang.ja.agent.workspace.WorkspacePolicy;
import io.github.kongweiguang.ja.agent.workspace.file.DirectoryListing;
import io.github.kongweiguang.ja.agent.workspace.file.FileContent;
import io.github.kongweiguang.ja.agent.workspace.file.FileInfo;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Pure JDK NIO implementation of {@link WorkspaceFiles} confined by {@link LocalPathPolicy}.
 *
 * <p>Directory listings retain only a bounded top-K heap to avoid buffering massive directories in
 * heap memory, reads verify regular-file attributes before opening streams so FIFOs or device nodes
 * cannot block indefinitely, and writes stream through an exclusive {@code CREATE_NEW} channel
 * before re-validating confinement and atomically replacing the target.
 *
 * @author kongweiguang
 */
final class LocalWorkspaceFiles implements WorkspaceFiles {
    private static final int READ_BUFFER_BYTES = 8192;

    @FunctionalInterface
    interface PostMoveStat {
        FileInfo read(Path target) throws IOException;
    }

    private record ListCandidate(String name, Path path) {
    }

    private record WriteTarget(Path target, Path parent) {
    }

    private final LocalPathPolicy pathPolicy;
    private final WorkspacePolicy policy;
    private final PostMoveStat postMoveStat;

    LocalWorkspaceFiles(LocalPathPolicy pathPolicy, WorkspacePolicy policy) {
        this(pathPolicy, policy, null);
    }

    LocalWorkspaceFiles(LocalPathPolicy pathPolicy, WorkspacePolicy policy, PostMoveStat postMoveStat) {
        this.pathPolicy = Objects.requireNonNull(pathPolicy, "pathPolicy");
        this.policy = Objects.requireNonNull(policy, "policy");
        this.postMoveStat = postMoveStat != null ? postMoveStat : this::toFileInfo;
    }

    /**
     * Lists direct entries sorted deterministically by name up to {@code maxListEntries}, stopping
     * traversal early once {@code maxScannedEntries} raw entries have been inspected.
     */
    @Override
    public List<FileInfo> list(String path, CancellationToken cancellation) {
        return listWithMetadata(path, cancellation).entries();
    }

    /**
     * Lists direct entries using a bounded top-K max-heap while capping raw directory traversal at
     * {@link WorkspacePolicy#maxScannedEntries()} so massive directories cannot stall or exhaust I/O.
     * Every confined name is validated before top-K selection so an unrepresentable POSIX name
     * fails the listing instead of being silently omitted or aliased.
     */
    @Override
    public DirectoryListing listWithMetadata(String path, CancellationToken cancellation) {
        CancellationToken token = safeToken(cancellation);
        token.throwIfCancelled();
        Path directory = pathPolicy.resolve(path);
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
            throw WorkspaceException.notFound("Directory does not exist: " + displayPath(path));
        }
        if (!Files.isDirectory(directory)) {
            throw WorkspaceException.invalidPath("Path is not a directory: " + displayPath(path));
        }
        int maxEntries = policy.maxListEntries();
        int maxScanned = policy.maxScannedEntries();
        int scanned = 0;
        boolean truncated = false;
        PriorityQueue<ListCandidate> topEntries = new PriorityQueue<>(
                Comparator.comparing(ListCandidate::name).reversed());
        try (Stream<Path> children = Files.list(directory)) {
            Iterator<Path> iterator = children.iterator();
            while (iterator.hasNext()) {
                token.throwIfCancelled();
                if (scanned >= maxScanned) {
                    truncated = true;
                    break;
                }
                Path child = iterator.next();
                scanned++;
                String name = Objects.toString(child.getFileName(), "");
                String logical = pathPolicy.toLogicalPath(child);
                if (topEntries.size() == maxEntries && name.compareTo(topEntries.peek().name()) >= 0) {
                    continue;
                }
                if (isConfinedEntry(logical)) {
                    topEntries.add(new ListCandidate(name, child));
                    if (topEntries.size() > maxEntries) {
                        topEntries.poll();
                    }
                }
            }
            List<ListCandidate> sorted = new ArrayList<>(topEntries);
            sorted.sort(Comparator.comparing(ListCandidate::name));
            List<FileInfo> entries = new ArrayList<>(sorted.size());
            for (ListCandidate candidate : sorted) {
                token.throwIfCancelled();
                entries.add(toFileInfo(candidate.path()));
            }
            return new DirectoryListing(entries, scanned, truncated);
        } catch (DirectoryIteratorException error) {
            throw WorkspaceException.ioFailure(
                    "Failed to list directory: " + displayPath(path), error.getCause());
        } catch (IOException error) {
            throw WorkspaceException.ioFailure(
                    "Failed to list directory: " + displayPath(path), error);
        }
    }

    /**
     * Reads a regular file after resolving symlinks and checking {@link BasicFileAttributes} with
     * {@link LinkOption#NOFOLLOW_LINKS} so FIFOs, named pipes, and device nodes are rejected before
     * opening an input stream.
     */
    @Override
    public FileContent read(String path, CancellationToken cancellation) {
        CancellationToken token = safeToken(cancellation);
        token.throwIfCancelled();
        Path file = pathPolicy.resolve(path);
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            throw WorkspaceException.notFound("File does not exist: " + displayPath(path));
        }
        long maxReadBytes = policy.maxReadBytes();
        try {
            Path realFile = file.toRealPath();
            // Re-check containment in case the path changed between resolve and toRealPath.
            pathPolicy.toLogicalPath(realFile);
            BasicFileAttributes attrs = Files.readAttributes(
                    realFile, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attrs.isDirectory()) {
                throw WorkspaceException.invalidPath("Cannot read directory as file: " + displayPath(path));
            }
            if (!attrs.isRegularFile()) {
                throw WorkspaceException.invalidPath("Cannot read non-regular file: " + displayPath(path));
            }
            long reportedSize = attrs.size();
            if (reportedSize > maxReadBytes) {
                throw WorkspaceException.limitExceeded(
                        "File '" + displayPath(path) + "' size (" + reportedSize
                                + " bytes) exceeds maxReadBytes (" + maxReadBytes + ")");
            }
            byte[] data = readBounded(realFile, path, maxReadBytes, token);
            return FileContent.ofBytes(data, detectMimeType(file));
        } catch (NoSuchFileException error) {
            throw WorkspaceException.notFound("File does not exist: " + displayPath(path));
        } catch (IOException error) {
            throw WorkspaceException.ioFailure("Failed to read file: " + displayPath(path), error);
        }
    }

    /**
     * Writes atomically through an exclusive sibling temp channel and replaces the target only
     * after re-verifying parent and target confinement.
     *
     * <p>If metadata retrieval fails after the move has already committed, returns deterministic
     * fallback metadata derived from the written payload rather than falsely reporting failure.
     */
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
        WriteTarget initial = revalidateTargetForWrite(path, null);
        Path tempFile = null;
        boolean moved = false;
        try {
            Files.createDirectories(initial.parent());
            // Re-validate after creating directories to guard against concurrent symlink substitution.
            WriteTarget prepared = revalidateTargetForWrite(path, null);
            tempFile = prepared.parent().resolve(".ja-tmp-" + UUID.randomUUID() + ".part");
            writeExclusive(tempFile, content, token);
            token.throwIfCancelled();

            WriteTarget finalTarget = revalidateTargetForWrite(path, prepared.parent());
            moveReplacing(tempFile, finalTarget.target(), prepared.parent(), path);
            moved = true;
            tempFile = null;
            try {
                return postMoveStat.read(finalTarget.target());
            } catch (IOException statError) {
                String logical = pathPolicy.toLogicalPath(finalTarget.target());
                String display = logical.isEmpty() ? displayPath(path) : logical;
                return new FileInfo(display, false, content.sizeBytes(), Instant.now());
            }
        } catch (IOException error) {
            throw WorkspaceException.ioFailure("Failed to write file: " + displayPath(path), error);
        } finally {
            if (!moved && tempFile != null) {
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

    /**
     * Streams payload bytes directly through an exclusive {@code CREATE_NEW} channel so the temp
     * file is never re-opened by path after creation.
     */
    private static void writeExclusive(Path tempFile, FileContent content, CancellationToken token)
            throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(content.content());
        try (SeekableByteChannel channel = Files.newByteChannel(
                tempFile,
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE)) {
            token.throwIfCancelled();
            while (buffer.hasRemaining()) {
                token.throwIfCancelled();
                channel.write(buffer);
            }
        }
    }

    /**
     * Re-validates write target confinement, rejecting workspace roots, directories, symlinks, and
     * concurrent parent directory swaps.
     */
    private WriteTarget revalidateTargetForWrite(String logicalPath, Path expectedParent) {
        Path target = pathPolicy.resolve(logicalPath);
        if (pathPolicy.isAllowedRoot(target)) {
            throw WorkspaceException.invalidPath("Cannot write directly to workspace root");
        }
        Path parent = target.getParent();
        if (parent == null) {
            throw WorkspaceException.invalidPath(
                    "Target path has no parent directory: " + displayPath(logicalPath));
        }
        if (expectedParent != null) {
            try {
                if (!parent.toRealPath().equals(expectedParent.toRealPath())) {
                    throw WorkspaceException.accessDenied(
                            "Target parent directory changed concurrently: " + displayPath(logicalPath));
                }
            } catch (IOException error) {
                throw WorkspaceException.accessDenied(
                        "Failed to verify target parent directory: " + displayPath(logicalPath));
            }
        }
        if (Files.isSymbolicLink(target)) {
            throw WorkspaceException.accessDenied(
                    "Cannot overwrite symbolic link directly: " + displayPath(logicalPath));
        }
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)
                && Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
            throw WorkspaceException.invalidPath(
                    "Cannot overwrite directory with file: " + displayPath(logicalPath));
        }
        return new WriteTarget(target, parent);
    }

    /**
     * Prefers atomic replace; on {@link AtomicMoveNotSupportedException}, re-verifies confinement
     * before non-atomic replacement and surfaces ambiguous fallback failures as
     * {@link ToolOutcomeUnknownException}.
     */
    private void moveReplacing(Path tempFile, Path target, Path expectedParent, String logicalPath)
            throws IOException {
        try {
            Files.move(
                    tempFile,
                    target,
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException unsupported) {
            WriteTarget revalidated = revalidateTargetForWrite(logicalPath, expectedParent);
            try {
                Files.move(tempFile, revalidated.target(), StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException fallbackError) {
                throw new ToolOutcomeUnknownException(
                        "Non-atomic file replace failed for '" + displayPath(logicalPath)
                                + "'; target state may be incomplete",
                        fallbackError);
            }
        }
    }

    /** Skips resolved targets that escape an allowed root; the caller validates each logical name first. */
    private boolean isConfinedEntry(String logical) {
        try {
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
