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
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Loads classpath skills by explicit names for JARs or by directory scanning for development file URLs.
 *
 * @author kongweiguang
 */
public final class ClasspathSkillSource implements SkillSource {
    private static final Logger LOGGER = LoggerFactory.getLogger(ClasspathSkillSource.class);

    private final String sourceId;
    private final String classpathPrefix;
    private final int priority;
    private final ClassLoader classLoader;
    private final SkillMarkdownParser parser;
    private final List<String> skillNames;
    private volatile Map<String, ResourceRef> resources = Map.of();
    private volatile boolean discovered;

    /** Creates a zero-priority source; an empty name list enables development-directory discovery. */
    public ClasspathSkillSource(String sourceId, String classpathPrefix, String... skillNames) {
        this(
                sourceId,
                classpathPrefix,
                0,
                defaultClassLoader(),
                Arrays.asList(Objects.requireNonNull(skillNames, "skillNames")));
    }

    /** Creates a zero-priority source with an explicit or empty known-name collection. */
    public ClasspathSkillSource(
            String sourceId, String classpathPrefix, Collection<String> skillNames) {
        this(sourceId, classpathPrefix, 0, defaultClassLoader(), skillNames);
    }

    /** Creates a source with explicit priority and varargs names. */
    public ClasspathSkillSource(
            String sourceId, String classpathPrefix, int priority, String... skillNames) {
        this(
                sourceId,
                classpathPrefix,
                priority,
                defaultClassLoader(),
                Arrays.asList(Objects.requireNonNull(skillNames, "skillNames")));
    }

    /** Creates a source with explicit priority and known names. */
    public ClasspathSkillSource(
            String sourceId, String classpathPrefix, int priority, Collection<String> skillNames) {
        this(sourceId, classpathPrefix, priority, defaultClassLoader(), skillNames);
    }

    /** Creates a fully explicit source, including the classloader used for both discovery and later reads. */
    public ClasspathSkillSource(
            String sourceId,
            String classpathPrefix,
            int priority,
            ClassLoader classLoader,
            Collection<String> skillNames) {
        if (sourceId == null || sourceId.isBlank()) {
            throw new SkillValidationException("Skill sourceId is required");
        }
        this.sourceId = sourceId;
        this.classpathPrefix = normalizePrefix(classpathPrefix);
        this.priority = priority;
        this.classLoader = Objects.requireNonNull(classLoader, "classLoader");
        this.parser = new SkillMarkdownParser();
        Objects.requireNonNull(skillNames, "skillNames");
        this.skillNames = List.copyOf(new LinkedHashSet<>(skillNames));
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

    /** Discovers descriptors and publishes resource openers without retaining complete Markdown bodies. */
    @Override
    public synchronized List<SkillDescriptor> list(List<SkillDiagnostic> diagnostics) {
        Objects.requireNonNull(diagnostics, "diagnostics");
        Discovery discovery = new Discovery();
        if (skillNames.isEmpty()) {
            discoverDirectories(discovery, diagnostics);
        } else {
            discoverNamedSkills(discovery, diagnostics);
        }
        resources = Map.copyOf(discovery.resources);
        discovered = true;
        return discovery.descriptors.values().stream()
                .sorted(Comparator.comparing(SkillDescriptor::name))
                .toList();
    }

    /** Opens and parses only the requested resource, preserving JAR and exploded-directory compatibility. */
    @Override
    public Optional<SkillDocument> load(String name) {
        String validName = SkillDescriptor.requireValidName(name);
        ensureDiscovered();
        ResourceRef resource = resources.get(validName);
        if (resource == null) {
            return Optional.empty();
        }
        try (InputStream input = resource.opener().open()) {
            SkillDocument document = parser.parse(sourceId, resource.location(), input);
            if (!document.descriptor().name().equals(validName)) {
                throw new SkillValidationException(
                        "Skill resource name changed from '" + validName + "' to '"
                                + document.descriptor().name() + "'");
            }
            return Optional.of(document);
        } catch (IOException | RuntimeException error) {
            throw new SkillSourceException(
                    "Failed to load skill '" + validName + "' from " + resource.location()
                            + ": " + safeMessage(error),
                    error);
        }
    }

    /** Performs lazy discovery for direct source users and safely publishes the resulting resource map. */
    private synchronized void ensureDiscovered() {
        if (!discovered) {
            list(new ArrayList<>());
        }
    }

    /** Resolves each known name to nested {@code SKILL.md} first and flat {@code .md} second. */
    private void discoverNamedSkills(Discovery discovery, List<SkillDiagnostic> diagnostics) {
        for (String name : skillNames) {
            try {
                SkillDescriptor.requireValidName(name);
                List<String> candidates = List.of(
                        classpathPrefix + "/" + name + "/SKILL.md",
                        classpathPrefix + "/" + name + ".md");
                ResourceCandidate candidate = findResource(candidates);
                if (candidate == null) {
                    diagnostics.add(SkillDiagnostic.warn(
                            sourceId,
                            "classpath:" + classpathPrefix,
                            "Classpath skill resource not found for '" + name + "'"));
                    continue;
                }
                addClasspathResource(candidate, discovery, diagnostics);
            } catch (SkillValidationException error) {
                diagnostics.add(SkillDiagnostic.error(
                        sourceId, "classpath:" + classpathPrefix, safeMessage(error)));
            } catch (RuntimeException error) {
                diagnostics.add(SkillDiagnostic.warn(
                        sourceId,
                        "classpath:" + classpathPrefix,
                        "Cannot resolve classpath skill '" + name + "': " + safeMessage(error)));
            }
        }
    }

    /** Finds the first existing candidate through the configured classloader. */
    private ResourceCandidate findResource(List<String> candidates) {
        for (String candidate : candidates) {
            URL resource = classLoader.getResource(candidate);
            if (resource != null) {
                return new ResourceCandidate(candidate, resource);
            }
        }
        return null;
    }

    /** Parses one classpath URL and registers an opener which can reopen it for an on-demand body read. */
    private void addClasspathResource(
            ResourceCandidate candidate, Discovery discovery, List<SkillDiagnostic> diagnostics) {
        String location = "classpath:" + candidate.resourceName();
        if (!discovery.seenLocations.add(resourceKey(candidate.url()))) {
            return;
        }
        ResourceRef reference = new ResourceRef(location, () -> openResource(candidate.resourceName()));
        try (InputStream input = reference.opener().open()) {
            SkillDocument document = parser.parse(sourceId, location, input);
            addDescriptor(document.descriptor(), reference, discovery, diagnostics);
        } catch (SkillValidationException error) {
            diagnostics.add(SkillDiagnostic.error(sourceId, location, safeMessage(error)));
            LOGGER.warn("Skipping invalid classpath skill {}", location, error);
        } catch (IOException | RuntimeException error) {
            diagnostics.add(SkillDiagnostic.warn(
                    sourceId, location, "Cannot read classpath skill: " + safeMessage(error)));
            LOGGER.warn("Skipping unreadable classpath skill {}", location, error);
        }
    }

    /** Opens a named classpath resource or fails explicitly if it disappeared after discovery. */
    private InputStream openResource(String resourceName) throws IOException {
        InputStream input = classLoader.getResourceAsStream(resourceName);
        if (input == null) {
            throw new IOException("Classpath resource not found: " + resourceName);
        }
        return input;
    }

    /** Scans exploded file-URL directories and reports that JAR enumeration requires explicit names. */
    private void discoverDirectories(Discovery discovery, List<SkillDiagnostic> diagnostics) {
        try {
            Enumeration<URL> roots = classLoader.getResources(classpathPrefix);
            while (roots.hasMoreElements()) {
                URL root = roots.nextElement();
                if ("file".equalsIgnoreCase(root.getProtocol())) {
                    addExplodedDirectory(root, discovery, diagnostics);
                } else {
                    diagnostics.add(SkillDiagnostic.warn(
                            sourceId,
                            root.toExternalForm(),
                            "Cannot enumerate this classpath protocol; configure explicit skill names for JAR use"));
                }
            }
        } catch (IOException | RuntimeException error) {
            diagnostics.add(SkillDiagnostic.warn(
                    sourceId,
                    "classpath:" + classpathPrefix,
                    "Cannot enumerate classpath skills: " + safeMessage(error)));
        }
    }

    /** Reuses filesystem confinement and cycle checks for an exploded classpath directory. */
    private void addExplodedDirectory(
            URL root, Discovery discovery, List<SkillDiagnostic> diagnostics) {
        try {
            Path directory = Path.of(root.toURI()).toRealPath();
            FileSystemSkillSource files = new FileSystemSkillSource(sourceId, directory, priority, parser);
            for (SkillDescriptor descriptor : files.list(diagnostics)) {
                addExplodedDescriptor(directory, descriptor, discovery, diagnostics);
            }
        } catch (Exception error) {
            diagnostics.add(SkillDiagnostic.warn(
                    sourceId, root.toExternalForm(), "Cannot scan classpath directory: " + safeMessage(error)));
        }
    }

    /** Isolates one exploded resource failure and revalidates confinement every time its stream is opened. */
    private void addExplodedDescriptor(
            Path directory,
            SkillDescriptor descriptor,
            Discovery discovery,
            List<SkillDiagnostic> diagnostics) {
        try {
            Path path = Path.of(descriptor.location());
            Path realPath = FileSystemSkillSource.resolveConfinedFile(directory, path);
            if (!discovery.seenLocations.add(realPath.toString())) {
                return;
            }
            ResourceRef reference = new ResourceRef(
                    realPath.toString(),
                    () -> Files.newInputStream(FileSystemSkillSource.resolveConfinedFile(directory, path)));
            addDescriptor(descriptor, reference, discovery, diagnostics);
        } catch (IOException | RuntimeException error) {
            diagnostics.add(SkillDiagnostic.warn(
                    sourceId,
                    descriptor.location(),
                    "Cannot register classpath file: " + safeMessage(error)));
            LOGGER.warn("Skipping invalid exploded classpath skill {}", descriptor.location(), error);
        }
    }

    /** Adds a descriptor once and records same-source collisions instead of silently overwriting them. */
    private void addDescriptor(
            SkillDescriptor descriptor,
            ResourceRef reference,
            Discovery discovery,
            List<SkillDiagnostic> diagnostics) {
        SkillDescriptor existing = discovery.descriptors.putIfAbsent(descriptor.name(), descriptor);
        if (existing == null) {
            discovery.resources.put(descriptor.name(), reference);
        } else {
            diagnostics.add(SkillDiagnostic.warn(
                    sourceId,
                    descriptor.location(),
                    "Skill name '" + descriptor.name() + "' collides with " + existing.location()
                            + "; keeping the first resource"));
        }
    }

    /** Returns a stable deduplication key, using real paths for exploded files and external forms for JARs. */
    private static String resourceKey(URL resource) {
        try {
            if ("file".equalsIgnoreCase(resource.getProtocol())) {
                return Path.of(resource.toURI()).toRealPath().toString();
            }
        } catch (Exception error) {
            return resource.toExternalForm();
        }
        return resource.toExternalForm();
    }

    /** Normalizes separators and rejects absolute paths, empty segments, and parent traversal. */
    private static String normalizePrefix(String classpathPrefix) {
        Objects.requireNonNull(classpathPrefix, "classpathPrefix");
        String value = classpathPrefix.trim().replace('\\', '/');
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        if (value.isEmpty() || value.startsWith("/")) {
            throw new SkillValidationException("Classpath prefix must be a non-empty relative resource path");
        }
        for (String segment : value.split("/", -1)) {
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
                throw new SkillValidationException("Classpath prefix contains an invalid segment: " + classpathPrefix);
            }
        }
        return value;
    }

    /** Selects the context classloader with a module-classloader fallback for sparse environments. */
    private static ClassLoader defaultClassLoader() {
        ClassLoader context = Thread.currentThread().getContextClassLoader();
        return context != null ? context : ClasspathSkillSource.class.getClassLoader();
    }

    /** Returns a concise non-null error detail suitable for diagnostics. */
    private static String safeMessage(Throwable error) {
        String message = error.getMessage();
        return error.getClass().getSimpleName() + (message == null || message.isBlank() ? "" : ": " + message);
    }

    /** Mutable state confined to one discovery pass. */
    private static final class Discovery {
        private final Map<String, SkillDescriptor> descriptors = new TreeMap<>();
        private final Map<String, ResourceRef> resources = new HashMap<>();
        private final Set<String> seenLocations = new HashSet<>();
    }

    /** One classpath candidate and its resolved URL. */
    private record ResourceCandidate(String resourceName, URL url) {
    }

    /** A stable location and a fresh stream opener for on-demand reads. */
    private record ResourceRef(String location, ResourceOpener opener) {
    }

    /** Opens a fresh resource stream for each document read. */
    @FunctionalInterface
    private interface ResourceOpener {
        /** Opens the resource or reports an I/O failure. */
        InputStream open() throws IOException;
    }
}
