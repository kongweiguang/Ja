/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.skills.application;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.skills.domain.SkillDescriptor;
import io.github.kongweiguang.ja.skills.domain.SkillDiagnostic;
import io.github.kongweiguang.ja.skills.domain.SkillDocument;
import io.github.kongweiguang.ja.skills.domain.SkillSource;
import io.github.kongweiguang.ja.skills.domain.SkillSourceException;
import io.github.kongweiguang.ja.skills.domain.SkillValidationException;
import io.github.kongweiguang.ja.skills.infrastructure.ClasspathSkillSource;
import io.github.kongweiguang.ja.skills.infrastructure.FileSystemSkillSource;
import io.github.kongweiguang.ja.skills.infrastructure.InMemorySkillSource;
import java.io.IOException;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Source compatibility, catalog composition, diagnostics, and filesystem security tests.
 *
 * @author kongweiguang
 */
class SkillSourcesAndCatalogTest {
    @TempDir
    Path tempDir;

    /** Verifies nested SKILL.md and root flat Markdown discovery plus on-demand body loading. */
    @Test
    void fileSystemSourceDiscoversNestedAndFlatFiles() throws Exception {
        // Arrange
        writeSkill(tempDir.resolve("alpha/SKILL.md"), "alpha", "Alpha body");
        writeSkill(tempDir.resolve("beta.md"), "beta", "Beta body");
        FileSystemSkillSource source = new FileSystemSkillSource("files", tempDir);
        List<SkillDiagnostic> diagnostics = new ArrayList<>();

        // Act
        List<SkillDescriptor> descriptors = source.list(diagnostics);

        // Assert
        assertAll(
                () -> assertEquals(List.of("alpha", "beta"), names(descriptors)),
                () -> assertTrue(diagnostics.isEmpty()),
                () -> assertEquals("Alpha body", source.load("alpha").orElseThrow().body()),
                () -> assertEquals("Beta body", source.load("beta").orElseThrow().body()));
    }

    /** Verifies one malformed file produces a diagnostic without suppressing healthy siblings. */
    @Test
    void fileSystemSourceIsolatesBadFiles() throws Exception {
        // Arrange
        writeSkill(tempDir.resolve("good/SKILL.md"), "good", "Good body");
        Path broken = tempDir.resolve("broken/SKILL.md");
        Files.createDirectories(broken.getParent());
        Files.writeString(broken, "---\nname: broken\n---\nMissing description", StandardCharsets.UTF_8);
        FileSystemSkillSource source = new FileSystemSkillSource("files", tempDir);
        List<SkillDiagnostic> diagnostics = new ArrayList<>();

        // Act
        List<SkillDescriptor> descriptors = source.list(diagnostics);

        // Assert
        assertAll(
                () -> assertEquals(List.of("good"), names(descriptors)),
                () -> assertEquals("Good body", source.load("good").orElseThrow().body()),
                () -> assertTrue(diagnostics.stream().anyMatch(diagnostic ->
                        diagnostic.level().equals("ERROR") && diagnostic.location().contains("broken"))));
    }

    /** Verifies parent traversal is rejected before any filesystem lookup. */
    @Test
    void fileSystemSourceRejectsParentTraversalNames() {
        // Arrange
        FileSystemSkillSource source = new FileSystemSkillSource("files", tempDir);

        // Act and assert
        assertAll(
                () -> assertThrows(SkillValidationException.class, () -> source.load("../outside")),
                () -> assertThrows(SkillValidationException.class, () -> source.load("..\\outside")),
                () -> assertThrows(SkillValidationException.class, () -> source.load("absolute/path")));
    }

    /** Verifies real-path deduplication and confinement when the host permits symbolic links. */
    @Test
    void fileSystemSourceDeduplicatesAndConfinesSymbolicLinks() throws Exception {
        // Arrange
        Path root = tempDir.resolve("root");
        Path outside = tempDir.resolve("outside");
        Path skill = root.resolve("alpha/SKILL.md");
        writeSkill(skill, "alpha", "Alpha body");
        Path outsideFile = outside.resolve("outside.md");
        writeSkill(outsideFile, "outside", "Outside body");
        try {
            Files.createSymbolicLink(root.resolve("duplicate.md"), skill);
            Files.createSymbolicLink(root.resolve("outside-link.md"), outsideFile);
        } catch (IOException | UnsupportedOperationException | SecurityException error) {
            Assumptions.assumeTrue(false, "Symbolic links are unavailable: " + error.getMessage());
        }
        FileSystemSkillSource source = new FileSystemSkillSource("files", root);
        List<SkillDiagnostic> diagnostics = new ArrayList<>();

        // Act
        List<SkillDescriptor> descriptors = source.list(diagnostics);

        // Assert
        assertAll(
                () -> assertEquals(List.of("alpha"), names(descriptors)),
                () -> assertEquals("Alpha body", source.load("alpha").orElseThrow().body()),
                () -> assertTrue(diagnostics.stream().anyMatch(diagnostic ->
                        diagnostic.message().contains("outside skill root"))),
                () -> assertFalse(names(descriptors).contains("outside")));

        // Act: replace a previously confined file with an outside link after discovery.
        Files.delete(skill);
        Files.createSymbolicLink(skill, outsideFile);

        // Assert: read-time revalidation prevents the swapped target from being loaded.
        assertThrows(SkillSourceException.class, () -> source.load("alpha"));
    }

    /** Verifies a file whose frontmatter name changes after discovery cannot be loaded under the old name. */
    @Test
    void fileSystemSourceRejectsChangedNameOnLoad() throws Exception {
        // Arrange
        Path skill = tempDir.resolve("alpha/SKILL.md");
        writeSkill(skill, "alpha", "Alpha body");
        FileSystemSkillSource source = new FileSystemSkillSource("files", tempDir);
        source.list(new ArrayList<>());
        writeSkill(skill, "renamed", "Renamed body");

        // Act and assert
        assertThrows(SkillSourceException.class, () -> source.load("alpha"));
    }

    /** Verifies exploded test-classpath directories support both nested and flat resources. */
    @Test
    void classpathSourceDiscoversExplodedDirectories() {
        // Arrange
        ClasspathSkillSource source = new ClasspathSkillSource("classpath", "classpath-skills");
        List<SkillDiagnostic> diagnostics = new ArrayList<>();

        // Act
        List<SkillDescriptor> descriptors = source.list(diagnostics);

        // Assert
        assertAll(
                () -> assertEquals(List.of("flat-skill", "nested-skill"), names(descriptors)),
                () -> assertTrue(diagnostics.isEmpty()),
                () -> assertEquals("# Nested classpath body",
                        source.load("nested-skill").orElseThrow().body()),
                () -> assertEquals("# Flat classpath body", source.load("flat-skill").orElseThrow().body()));
    }

    /** Verifies explicit known names load resources from a real JAR rather than relying on directory listing. */
    @Test
    void classpathSourceLoadsKnownNamesFromJar() throws Exception {
        // Arrange
        Path jar = tempDir.resolve("skills.jar");
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(jar))) {
            addJarEntry(output, "jar-skills/jar-skill/SKILL.md", skillMarkdown("jar-skill", "# Jar body"));
        }
        try (URLClassLoader loader = new URLClassLoader(
                new java.net.URL[] {jar.toUri().toURL()}, null)) {
            ClasspathSkillSource source = new ClasspathSkillSource(
                    "jar", "jar-skills", 7, loader, List.of("jar-skill"));
            List<SkillDiagnostic> diagnostics = new ArrayList<>();

            // Act
            List<SkillDescriptor> descriptors = source.list(diagnostics);

            // Assert
            assertAll(
                    () -> assertEquals(List.of("jar-skill"), names(descriptors)),
                    () -> assertEquals(7, source.priority()),
                    () -> assertTrue(diagnostics.isEmpty()),
                    () -> assertEquals("# Jar body", source.load("jar-skill").orElseThrow().body()));
        }
    }

    /** Verifies programmatic registration is immediately visible to direct source callers. */
    @Test
    void inMemorySourceSupportsProgrammaticRegistration() {
        // Arrange
        InMemorySkillSource source = new InMemorySkillSource("memory");
        source.register(document("memory", "embedded", "Embedded body"));

        // Act
        List<SkillDescriptor> descriptors = source.list(new ArrayList<>());

        // Assert
        assertAll(
                () -> assertEquals(List.of("embedded"), names(descriptors)),
                () -> assertEquals("Embedded body", source.load("embedded").orElseThrow().body()),
                () -> assertTrue(source.load("missing").isEmpty()));
    }

    /** Verifies high priority wins a collision, loser diagnostics remain visible, and reads use the winner. */
    @Test
    void catalogPrefersHigherPriorityAndReportsCollisions() {
        // Arrange
        InMemorySkillSource low = new InMemorySkillSource(
                "low", 0, List.of(document("low", "shared", "Low body")));
        InMemorySkillSource high = new InMemorySkillSource(
                "high", 10, List.of(document("high", "shared", "High body")));

        // Act
        SkillCatalog catalog = new SkillCatalog(low, high);

        // Assert
        assertAll(
                () -> assertEquals("high", catalog.descriptors().getFirst().sourceId()),
                () -> assertEquals("High body", catalog.read("shared").orElseThrow().body()),
                () -> assertTrue(catalog.diagnostics().stream().anyMatch(diagnostic ->
                        diagnostic.level().equals("WARN") && diagnostic.message().contains("collision"))));
    }

    /** Verifies model visibility filters disabled skills and reload publishes newly registered descriptors. */
    @Test
    void catalogFiltersDisabledSkillsAndReloads() {
        // Arrange
        InMemorySkillSource source = new InMemorySkillSource("memory", 0, List.of(
                document("memory", "visible", "Visible body"),
                document("memory", "hidden", "Hidden body", true)));
        SkillCatalog catalog = new SkillCatalog(source);
        source.register(document("memory", "later", "Later body"));

        // Act and assert before reload
        assertAll(
                () -> assertEquals(List.of("visible"), names(catalog.visibleForModel())),
                () -> assertTrue(catalog.read("later").isEmpty()));

        // Act
        catalog.reload();

        // Assert
        assertAll(
                () -> assertEquals(List.of("hidden", "later", "visible"), names(catalog.descriptors())),
                () -> assertEquals(List.of("later", "visible"), names(catalog.visibleForModel())),
                () -> assertEquals("Later body", catalog.read("later").orElseThrow().body()));
    }

    /** Verifies a throwing source cannot prevent a healthy source from composing and loading. */
    @Test
    void catalogIsolatesFailingSources() {
        // Arrange
        SkillSource broken = new SkillSource() {
            /** Returns the failing source identity. */
            @Override
            public String sourceId() {
                return "broken";
            }

            /** Simulates a source-wide discovery failure. */
            @Override
            public List<SkillDescriptor> list(List<SkillDiagnostic> diagnostics) {
                throw new IllegalStateException("boom");
            }

            /** Returns no document for this failing fixture. */
            @Override
            public Optional<SkillDocument> load(String name) {
                return Optional.empty();
            }
        };
        InMemorySkillSource healthy = new InMemorySkillSource(
                "healthy", List.of(document("healthy", "working", "Working body")));

        // Act
        SkillCatalog catalog = new SkillCatalog(broken, healthy);

        // Assert
        assertAll(
                () -> assertEquals(List.of("working"), names(catalog.descriptors())),
                () -> assertEquals("Working body", catalog.read("working").orElseThrow().body()),
                () -> assertTrue(catalog.diagnostics().stream().anyMatch(diagnostic ->
                        diagnostic.sourceId().equals("broken") && diagnostic.level().equals("ERROR"))));
    }

    /** Writes one valid skill Markdown file with UTF-8 encoding. */
    private static void writeSkill(Path path, String name, String body) throws IOException {
        Files.createDirectories(path.getParent());
        Files.writeString(path, skillMarkdown(name, body), StandardCharsets.UTF_8);
    }

    /** Creates valid Markdown text for filesystem and JAR fixtures. */
    private static String skillMarkdown(String name, String body) {
        return "---\nname: " + name + "\ndescription: " + name + " description\n---\n" + body;
    }

    /** Adds one UTF-8 JAR entry and closes only the entry, leaving the jar stream open. */
    private static void addJarEntry(JarOutputStream output, String name, String content) throws IOException {
        output.putNextEntry(new JarEntry(name));
        output.write(content.getBytes(StandardCharsets.UTF_8));
        output.closeEntry();
    }

    /** Creates an enabled in-memory document with deterministic metadata. */
    private static SkillDocument document(String sourceId, String name, String body) {
        return document(sourceId, name, body, false);
    }

    /** Creates an in-memory document with an explicit model-invocation policy. */
    private static SkillDocument document(
            String sourceId, String name, String body, boolean disableModelInvocation) {
        return new SkillDocument(
                new SkillDescriptor(
                        name,
                        name + " description",
                        sourceId,
                        List.of("test"),
                        disableModelInvocation,
                        sourceId + ":" + name),
                body);
    }

    /** Extracts names in descriptor encounter order for concise assertions. */
    private static List<String> names(List<SkillDescriptor> descriptors) {
        return descriptors.stream().map(SkillDescriptor::name).toList();
    }
}
