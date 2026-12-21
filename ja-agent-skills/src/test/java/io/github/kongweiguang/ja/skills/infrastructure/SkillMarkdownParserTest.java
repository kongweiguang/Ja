/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.skills.infrastructure;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.skills.domain.SkillDocument;
import io.github.kongweiguang.ja.skills.domain.SkillValidationException;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Boundary, compatibility, and error tests for the bounded Markdown and YAML parser.
 *
 * @author kongweiguang
 */
class SkillMarkdownParserTest {
    private final SkillMarkdownParser parser = new SkillMarkdownParser();

    /** Verifies standard frontmatter, tags, body extraction, and immutable metadata. */
    @Test
    void parsesStandardFrontmatterAndBody() {
        // Arrange
        String markdown = """
                ---
                name: java-guide
                description: Use for Java tasks
                tags:
                  - java
                  - testing
                disable-model-invocation: false
                ---
                # Guide
                Body text.
                """;

        // Act
        SkillDocument document = parser.parse("test", "memory:java-guide", markdown);

        // Assert
        assertAll(
                () -> assertEquals("java-guide", document.descriptor().name()),
                () -> assertEquals("Use for Java tasks", document.descriptor().description()),
                () -> assertEquals("test", document.descriptor().sourceId()),
                () -> assertEquals("memory:java-guide", document.descriptor().location()),
                () -> assertEquals(2, document.descriptor().tags().size()),
                () -> assertFalse(document.descriptor().disableModelInvocation()),
                () -> assertEquals("# Guide\nBody text.", document.body()),
                () -> assertThrows(UnsupportedOperationException.class,
                        () -> document.descriptor().tags().add("forbidden")));
    }

    /** Verifies UTF-8 BOM and CRLF are accepted and body newlines are normalized. */
    @Test
    void parsesBomAndCrlf() {
        // Arrange
        String markdown = "\uFEFF---\r\nname: windows-skill\r\ndescription: Windows guide\r\n---\r\n"
                + "# Guide\r\nBody\r\n";

        // Act
        SkillDocument document = parser.parse("test", "memory:windows", markdown);

        // Assert
        assertAll(
                () -> assertEquals("windows-skill", document.descriptor().name()),
                () -> assertEquals("# Guide\nBody", document.body()));
    }

    /** Verifies both missing required fields are explicit validation errors. */
    @Test
    void rejectsMissingRequiredFields() {
        // Arrange
        String missingName = "---\ndescription: Missing name\n---\nBody";
        String missingDescription = "---\nname: missing-description\n---\nBody";

        // Act and assert
        assertAll(
                () -> assertThrows(SkillValidationException.class,
                        () -> parser.parse("test", "memory:missing-name", missingName)),
                () -> assertThrows(SkillValidationException.class,
                        () -> parser.parse("test", "memory:missing-description", missingDescription)));
    }

    /** Verifies non-ASCII, non-kebab-case, and parent-path names never reach a resource loader. */
    @ParameterizedTest
    @ValueSource(strings = {"Bad", "-bad", "bad-", "bad--name", "bad_name", "../bad", "输入", " bad "})
    void rejectsIllegalNames(String name) {
        // Arrange
        String markdown = "---\nname: \"" + name + "\"\ndescription: Invalid name\n---\nBody";

        // Act and assert
        assertThrows(SkillValidationException.class, () -> parser.parse("test", "memory:invalid", markdown));
    }

    /** Verifies the 64-character name boundary is enforced. */
    @Test
    void rejectsOverlongName() {
        // Arrange
        String markdown = "---\nname: " + "a".repeat(65) + "\ndescription: Too long\n---\nBody";

        // Act and assert
        assertThrows(SkillValidationException.class, () -> parser.parse("test", "memory:long", markdown));
    }

    /** Verifies the invocation policy is parsed as a real boolean and defaults to false. */
    @Test
    void parsesDisableModelInvocation() {
        // Arrange
        String disabled = "---\nname: manual-skill\ndescription: Manual only\n"
                + "disable-model-invocation: true\n---\nBody";
        String wrongType = "---\nname: wrong-type\ndescription: Wrong type\n"
                + "disable-model-invocation: yes please\n---\nBody";

        // Act
        SkillDocument document = parser.parse("test", "memory:manual", disabled);

        // Assert
        assertAll(
                () -> assertTrue(document.descriptor().disableModelInvocation()),
                () -> assertThrows(SkillValidationException.class,
                        () -> parser.parse("test", "memory:wrong", wrongType)));
    }

    /** Verifies delimiter, YAML, duplicate-key, and field-type failures are not silently ignored. */
    @Test
    void rejectsMalformedFrontmatter() {
        // Arrange
        String missingOpening = "name: no-frontmatter\ndescription: Invalid\n---\nBody";
        String missingClosing = "---\nname: no-close\ndescription: Invalid\nBody";
        String invalidYaml = "---\nname: [\ndescription: Invalid\n---\nBody";
        String duplicateName = "---\nname: first\nname: second\ndescription: Duplicate\n---\nBody";
        String invalidTags = "---\nname: tags\ndescription: Invalid\ntags: [one, 2]\n---\nBody";

        // Act and assert
        assertAll(
                () -> assertThrows(SkillValidationException.class,
                        () -> parser.parse("test", "memory:opening", missingOpening)),
                () -> assertThrows(SkillValidationException.class,
                        () -> parser.parse("test", "memory:closing", missingClosing)),
                () -> assertThrows(SkillValidationException.class,
                        () -> parser.parse("test", "memory:yaml", invalidYaml)),
                () -> assertThrows(SkillValidationException.class,
                        () -> parser.parse("test", "memory:duplicate", duplicateName)),
                () -> assertThrows(SkillValidationException.class,
                        () -> parser.parse("test", "memory:tags", invalidTags)));
    }

    /** Verifies total-input and retained-body limits prevent excessive memory and prompt use. */
    @Test
    void rejectsOversizedInputAndBody() {
        // Arrange
        String oversizedInput = "x".repeat(SkillMarkdownParser.MAX_FILE_BYTES + 1);
        String oversizedBody = "---\nname: large\ndescription: Large body\n---\n"
                + "x".repeat(SkillDocument.MAX_BODY_LENGTH + 1);

        // Act and assert
        assertAll(
                () -> assertThrows(SkillValidationException.class,
                        () -> parser.parse("test", "memory:huge", oversizedInput)),
                () -> assertThrows(SkillValidationException.class,
                        () -> parser.parse("test", "memory:large", oversizedBody)));
    }

    /** Verifies deeply nested YAML is rejected before it can exhaust the parser stack or heap. */
    @Test
    void rejectsExcessiveYamlNesting() {
        // Arrange
        String nested = "[".repeat(21) + "x" + "]".repeat(21);
        String markdown = "---\nname: nested\ndescription: Nested\nextra: " + nested + "\n---\nBody";

        // Act and assert
        assertThrows(SkillValidationException.class, () -> parser.parse("test", "memory:nested", markdown));
    }

    /** Verifies aliases are rejected explicitly rather than misread as literal anchor names. */
    @Test
    void rejectsYamlAliases() {
        // Arrange
        String markdown = "---\nname: &a java-guide\ndescription: *a\n---\nBody";

        // Act and assert
        assertThrows(SkillValidationException.class, () -> parser.parse("test", "memory:aliases", markdown));
    }

    /** Verifies malformed UTF-8 is rejected rather than decoded with replacement characters. */
    @Test
    void rejectsMalformedUtf8() {
        // Arrange
        ByteArrayInputStream input = new ByteArrayInputStream(
                new byte[] {(byte) 0xC3, (byte) 0x28});

        // Act and assert
        assertThrows(SkillValidationException.class, () -> parser.parse("test", "memory:utf8", input));
    }

    /** Verifies stream parsing accepts valid UTF-8 content. */
    @Test
    void parsesValidUtf8Stream() throws Exception {
        // Arrange
        byte[] bytes = "---\nname: utf8\ndescription: 你好\n---\n正文".getBytes(StandardCharsets.UTF_8);
        ByteArrayInputStream input = new ByteArrayInputStream(bytes);

        // Act
        SkillDocument document = parser.parse("test", "memory:utf8", input);

        // Assert
        assertAll(
                () -> assertEquals("你好", document.descriptor().description()),
                () -> assertEquals("正文", document.body()));
    }
}
