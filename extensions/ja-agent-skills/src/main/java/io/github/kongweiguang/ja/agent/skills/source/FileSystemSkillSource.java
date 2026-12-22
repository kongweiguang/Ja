/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.skills.source;

import io.github.kongweiguang.ja.agent.skills.markdown.SkillMarkdownParser;

import io.github.kongweiguang.ja.agent.skills.SkillDescriptor;
import io.github.kongweiguang.ja.agent.skills.SkillDiagnostic;
import io.github.kongweiguang.ja.agent.skills.SkillDocument;
import io.github.kongweiguang.ja.agent.skills.SkillSource;
import io.github.kongweiguang.ja.agent.skills.SkillSourceException;
import io.github.kongweiguang.ja.agent.skills.SkillValidationException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Discovers nested {@code SKILL.md} and root Markdown files while confining all resolved paths to one root.
 *
 * @author kongweiguang
 */
public final class FileSystemSkillSource implements SkillSource {
    private static final Logger LOGGER = LoggerFactory.getLogger(FileSystemSkillSource.class);
    private static final String SKILL_FILE_NAME = "SKILL.md";

    private final String sourceId;
    private final Path rootDirectory;
    private final int priority;
    private final SkillMarkdownParser parser;
    private volatile Snapshot snapshot = new Snapshot(null, Map.of(), false);

    /** Creates a zero-priority source for a filesystem directory. */
    public FileSystemSkillSource(String sourceId, Path rootDirectory) {
        this(sourceId, rootDirectory, 0, new SkillMarkdownParser());
    }

    /** Creates a zero-priority source for a filesystem directory string. */
    public FileSystemSkillSource(String sourceId, String rootDirectory) {
        this(sourceId, Path.of(Objects.requireNonNull(rootDirectory, "rootDirectory")));
    }

    /** Creates a source with explicit collision priority. */
    public FileSystemSkillSource(String sourceId, Path rootDirectory, int priority) {
        this(sourceId, rootDirectory, priority, new SkillMarkdownParser());
    }

    /** Shares one parser with the classpath directory adapter. */
    FileSystemSkillSource(
            String sourceId, Path rootDirectory, int priority, SkillMarkdownParser parser) {
        if (sourceId == null || sourceId.isBlank()) {
            throw new SkillValidationException("Skill sourceId is required");
        }
        this.sourceId = sourceId;
        this.rootDirectory = Objects.requireNonNull(rootDirectory, "rootDirectory")
                .toAbsolutePath()
                .normalize();
        this.priority = priority;
        this.parser = Objects.requireNonNull(parser, "parser");
    }

    /** Returns the stable source identity. */
    @Override
    public String sourceId() {
        return sourceId;
    }

    /** Returns the configured collision priority. */
    @Override
    public int priority() {
        return priority;
    }

    /**
     * Rescans the root and publishes one immutable name-to-path snapshot; bad files only add diagnostics.
     *
     * <p>A directory containing {@code SKILL.md} is a skill boundary and is not traversed further. Otherwise
     * root-level Markdown files are included and subdirectories are searched recursively.
     */
    @Override
    public synchronized List<SkillDescriptor> list(List<SkillDiagnostic> diagnostics) {
        Objects.requireNonNull(diagnostics, "diagnostics");
        Discovery discovery = new Discovery();
        Path realRoot = resolveRoot(diagnostics);
        if (realRoot != null) {
            scanDirectory(realRoot, realRoot, true, discovery, diagnostics);
        }
        snapshot = new Snapshot(realRoot, Map.copyOf(discovery.paths), true);
        return discovery.descriptors.values().stream()
                .sorted(Comparator.comparing(SkillDescriptor::name))
                .toList();
    }

    /** Loads and parses the current file on demand rather than retaining every Markdown body in the catalog. */
    @Override
    public Optional<SkillDocument> load(String name) {
        String validName = SkillDescriptor.requireValidName(name);
        ensureDiscovered();
        Snapshot current = snapshot;
        Path path = current.paths().get(validName);
        if (path == null) {
            return Optional.empty();
        }
        try {
            if (current.realRoot() == null) {
                throw new IOException("Skill root is unavailable");
            }
            SkillDocument document = parseConfinedFile(current.realRoot(), path);
            if (!document.descriptor().name().equals(validName)) {
                throw new SkillValidationException(
                        "Skill file name changed from '" + validName + "' to '"
                                + document.descriptor().name() + "'");
            }
            return Optional.of(document);
        } catch (IOException | RuntimeException error) {
            throw new SkillSourceException(
                    "Failed to load skill '" + validName + "' from " + path + ": " + safeMessage(error), error);
        }
    }

    /** Performs lazy discovery for direct source users while preserving visibility across worker threads. */
    private synchronized void ensureDiscovered() {
        if (!snapshot.discovered()) {
            list(new ArrayList<>());
        }
    }

    /** Resolves the configured root and reports missing or non-directory roots without affecting other sources. */
    private Path resolveRoot(List<SkillDiagnostic> diagnostics) {
        try {
            Path realRoot = rootDirectory.toRealPath();
            if (!Files.isDirectory(realRoot)) {
                diagnostics.add(SkillDiagnostic.warn(
                        sourceId, rootDirectory.toString(), "Skill root is not a directory"));
                return null;
            }
            return realRoot;
        } catch (IOException | SecurityException error) {
            diagnostics.add(SkillDiagnostic.warn(
                    sourceId, rootDirectory.toString(), "Cannot resolve skill root: " + safeMessage(error)));
            return null;
        }
    }

    /** Recursively scans one directory with real-directory cycle detection and deterministic entry order. */
    private void scanDirectory(
            Path directory,
            Path realRoot,
            boolean includeRootFiles,
            Discovery discovery,
            List<SkillDiagnostic> diagnostics) {
        Path realDirectory = resolveWithinRoot(directory, realRoot, diagnostics);
        if (realDirectory == null || !discovery.visitedDirectories.add(realDirectory)) {
            return;
        }
        List<Path> entries = listEntries(realDirectory, diagnostics);
        if (entries == null) {
            return;
        }
        Optional<Path> declaredSkill = entries.stream()
                .filter(path -> path.getFileName().toString().equals(SKILL_FILE_NAME))
                .filter(Files::isRegularFile)
                .findFirst();
        if (declaredSkill.isPresent()) {
            scanFile(declaredSkill.get(), realRoot, discovery, diagnostics);
            return;
        }
        if (includeRootFiles) {
            entries.stream()
                    .filter(this::isVisibleMarkdownFile)
                    .forEach(path -> scanFile(path, realRoot, discovery, diagnostics));
        }
        entries.stream()
                .filter(this::isVisibleDirectory)
                .forEach(path -> scanDirectory(path, realRoot, false, discovery, diagnostics));
    }

    /** Reads and sorts direct children so collision winners do not depend on filesystem iteration order. */
    private List<Path> listEntries(Path directory, List<SkillDiagnostic> diagnostics) {
        List<Path> entries = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory)) {
            stream.forEach(entries::add);
            entries.sort(Comparator.comparing(path -> path.getFileName().toString()));
            return entries;
        } catch (IOException | SecurityException error) {
            diagnostics.add(SkillDiagnostic.warn(
                    sourceId, directory.toString(), "Cannot list skill directory: " + safeMessage(error)));
            return null;
        }
    }

    /** Parses one candidate and isolates syntax, validation, and read failures to that file. */
    private void scanFile(
            Path file, Path realRoot, Discovery discovery, List<SkillDiagnostic> diagnostics) {
        Path realFile = resolveWithinRoot(file, realRoot, diagnostics);
        if (realFile == null || !Files.isRegularFile(realFile) || !discovery.visitedFiles.add(realFile)) {
            return;
        }
        Path location = realFile;
        try {
            SkillDocument document = parseConfinedFile(realRoot, realFile);
            SkillDescriptor descriptor = document.descriptor();
            SkillDescriptor existing = discovery.descriptors.putIfAbsent(descriptor.name(), descriptor);
            if (existing == null) {
                discovery.paths.put(descriptor.name(), realFile);
            } else {
                diagnostics.add(SkillDiagnostic.warn(
                        sourceId,
                        location.toString(),
                        "Skill name '" + descriptor.name() + "' collides with " + existing.location()
                                + "; keeping the first path"));
            }
        } catch (SkillValidationException error) {
            diagnostics.add(SkillDiagnostic.error(sourceId, location.toString(), safeMessage(error)));
            LOGGER.warn("Skipping invalid skill file {}", location, error);
        } catch (IOException | RuntimeException error) {
            diagnostics.add(SkillDiagnostic.warn(
                    sourceId, location.toString(), "Cannot read skill file: " + safeMessage(error)));
            LOGGER.warn("Skipping unreadable skill file {}", location, error);
        }
    }

    /**
     * Reads one confined skill file after no-follow inspection, then rechecks root ownership after open and read.
     * Checking file identity when the filesystem exposes a file key catches same-root replacement races as well.
     */
    private SkillDocument parseConfinedFile(Path realRoot, Path candidate) throws IOException {
        Path confined = resolveConfinedFile(realRoot, candidate);
        BasicFileAttributes attributes = readAttributesNoFollow(confined, "Cannot inspect skill file");
        Object fileKey = attributes.fileKey();
        try (InputStream input = openConfinedStream(realRoot, confined, fileKey)) {
            SkillDocument document = parser.parse(sourceId, confined.toString(), input);
            verifyBoundary(realRoot, confined, fileKey, "after read");
            return document;
        }
    }

    /**
     * Rejects symbolic-link drift with NOFOLLOW attributes and revalidates real-path confinement at read time.
     * Permission and I/O failures are wrapped with the affected path so diagnostics stay actionable.
     */
    static Path resolveConfinedFile(Path realRoot, Path candidate) throws IOException {
        if (realRoot == null) {
            throw new IOException("Skill root is unavailable");
        }
        if (!Files.isDirectory(realRoot)) {
            throw new IOException("Skill root is not a directory: " + realRoot);
        }
        if (candidate == null) {
            throw new IOException("Skill path is unavailable");
        }
        Path normalized = candidate.toAbsolutePath().normalize();
        BasicFileAttributes attributes = readAttributesNoFollow(normalized, "Cannot inspect skill path");
        if (attributes.isSymbolicLink()) {
            throw new IOException("Skill path is a symbolic link: " + normalized);
        }
        if (!attributes.isRegularFile()) {
            throw new IOException("Skill path is not a regular file: " + normalized);
        }
        Path realPath = resolveRealPath(normalized, "Cannot resolve skill path");
        if (!realPath.startsWith(realRoot)) {
            throw new IOException("Path outside skill root: " + realPath);
        }
        return realPath;
    }

    /** Opens a no-follow read channel, then verifies the opened path still belongs to the root. */
    private static InputStream openConfinedStream(
            Path realRoot, Path confined, Object expectedFileKey) throws IOException {
        SeekableByteChannel channel = openReadChannel(confined);
        boolean transferred = false;
        try {
            verifyBoundary(realRoot, confined, expectedFileKey, "after open");
            InputStream input = Channels.newInputStream(channel);
            transferred = true;
            return input;
        } finally {
            if (!transferred) {
                closeQuietly(channel);
            }
        }
    }

    /** Opens a read-only channel with NOFOLLOW_LINKS, falling back only when the provider cannot honor it. */
    private static SeekableByteChannel openReadChannel(Path file) throws IOException {
        try {
            return Files.newByteChannel(
                    file, Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS));
        } catch (UnsupportedOperationException error) {
            return openFallbackReadChannel(file);
        } catch (SecurityException error) {
            throw new IOException("Cannot open skill file due to restricted permissions: " + file, error);
        } catch (IOException error) {
            throw new IOException(
                    "Cannot open skill file: " + file + " (" + safeMessage(error) + ")", error);
        }
    }

    /** Opens the fallback read-only channel after preflight validation when NOFOLLOW is unsupported. */
    private static SeekableByteChannel openFallbackReadChannel(Path file) throws IOException {
        try {
            return FileChannel.open(file, StandardOpenOption.READ);
        } catch (SecurityException error) {
            throw new IOException("Cannot open skill file due to restricted permissions: " + file, error);
        } catch (IOException error) {
            throw new IOException(
                    "Cannot open skill file: " + file + " (" + safeMessage(error) + ")", error);
        }
    }

    /** Rechecks no-follow type, optional file identity, and real-path confinement for one boundary phase. */
    private static void verifyBoundary(
            Path realRoot, Path file, Object expectedFileKey, String phase) throws IOException {
        BasicFileAttributes attributes = readAttributesNoFollow(file, "Cannot verify skill path " + phase);
        if (attributes.isSymbolicLink()) {
            throw new IOException("Skill path became a symbolic link " + phase + ": " + file);
        }
        if (!attributes.isRegularFile()) {
            throw new IOException("Skill path is not a regular file " + phase + ": " + file);
        }
        if (expectedFileKey != null
                && attributes.fileKey() != null
                && !expectedFileKey.equals(attributes.fileKey())) {
            throw new IOException("Skill file changed " + phase + ": " + file);
        }
        Path realPath = resolveRealPath(file, "Cannot resolve skill path " + phase);
        if (!realPath.startsWith(realRoot)) {
            throw new IOException("Path outside skill root " + phase + ": " + realPath);
        }
    }

    /** Reads NOFOLLOW attributes and turns permission or I/O failures into clear path-aware errors. */
    private static BasicFileAttributes readAttributesNoFollow(Path path, String action) throws IOException {
        try {
            return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (SecurityException error) {
            throw new IOException(action + " due to restricted permissions: " + path, error);
        } catch (IOException error) {
            throw new IOException(action + ": " + path + " (" + safeMessage(error) + ")", error);
        }
    }

    /** Resolves the canonical path and reports permission or I/O failures with the affected path. */
    private static Path resolveRealPath(Path path, String action) throws IOException {
        try {
            return path.toRealPath();
        } catch (SecurityException error) {
            throw new IOException(action + " due to restricted permissions: " + path, error);
        } catch (IOException error) {
            throw new IOException(action + ": " + path + " (" + safeMessage(error) + ")", error);
        }
    }

    /** Closes an unclaimed channel without hiding the boundary failure that caused the abandonment. */
    private static void closeQuietly(SeekableByteChannel channel) {
        try {
            channel.close();
        } catch (IOException ignored) {
            // Preserve the original open or validation error.
        }
    }

    /** Resolves symlinks and rejects any real path outside the configured root before reading it. */
    private Path resolveWithinRoot(Path candidate, Path realRoot, List<SkillDiagnostic> diagnostics) {
        try {
            Path realPath = candidate.toRealPath();
            if (!realPath.startsWith(realRoot)) {
                diagnostics.add(SkillDiagnostic.warn(
                        sourceId,
                        candidate.toString(),
                        "Skipping path outside skill root: " + realPath));
                return null;
            }
            return realPath;
        } catch (IOException | SecurityException error) {
            diagnostics.add(SkillDiagnostic.warn(
                    sourceId, candidate.toString(), "Cannot resolve skill path: " + safeMessage(error)));
            return null;
        }
    }

    /** Returns whether a path is a visible root-level Markdown candidate. */
    private boolean isVisibleMarkdownFile(Path path) {
        String filename = path.getFileName().toString();
        return !filename.startsWith(".") && filename.endsWith(".md") && Files.isRegularFile(path);
    }

    /** Returns whether a path is a visible directory candidate, following safe symlinks during later resolution. */
    private boolean isVisibleDirectory(Path path) {
        return !path.getFileName().toString().startsWith(".") && Files.isDirectory(path);
    }

    /** Returns a concise non-null error detail suitable for diagnostics. */
    private static String safeMessage(Throwable error) {
        String message = error.getMessage();
        return error.getClass().getSimpleName() + (message == null || message.isBlank() ? "" : ": " + message);
    }

    /** Atomic root and path mapping generation published after each complete scan. */
    private record Snapshot(Path realRoot, Map<String, Path> paths, boolean discovered) {
        /** Takes an immutable path snapshot; the root itself is an immutable resolved path. */
        private Snapshot {
            paths = Map.copyOf(paths);
        }
    }

    /** Mutable state confined to one scan and published only as immutable snapshots. */
    private static final class Discovery {
        private final Map<String, SkillDescriptor> descriptors = new TreeMap<>();
        private final Map<String, Path> paths = new HashMap<>();
        private final Set<Path> visitedDirectories = new HashSet<>();
        private final Set<Path> visitedFiles = new HashSet<>();
    }
}
