/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.skills.infrastructure;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLParser;
import io.github.kongweiguang.ja.skills.domain.SkillDescriptor;
import io.github.kongweiguang.ja.skills.domain.SkillDocument;
import io.github.kongweiguang.ja.skills.domain.SkillValidationException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Parses Agent Skills Markdown with bounded UTF-8 input and Jackson YAML 2.19 frontmatter.
 *
 * @author kongweiguang
 */
public final class SkillMarkdownParser {
    public static final int MAX_FILE_BYTES = 1_048_576;
    private static final String FRONTMATTER_DELIMITER = "---";
    private static final int MAX_YAML_DEPTH = 20;
    private final ObjectMapper yamlMapper;

    /** Creates a strict-key parser with streaming depth checks and explicit alias rejection before tree building. */
    public SkillMarkdownParser() {
        yamlMapper = new ObjectMapper(new YAMLFactory());
        yamlMapper.enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    }

    /** Parses an in-memory UTF-16 representation after applying the same size and syntax limits as files. */
    public SkillDocument parse(String sourceId, String location, String markdown) {
        Objects.requireNonNull(markdown, "markdown");
        if (markdown.length() > MAX_FILE_BYTES) {
            throw invalid(location, "input exceeds " + MAX_FILE_BYTES + " characters", null);
        }
        String normalized = normalize(markdown);
        Frontmatter frontmatter = extractFrontmatter(location, normalized);
        JsonNode root = parseYaml(location, frontmatter.yaml());
        String name = requiredText(root, "name", location);
        String description = requiredText(root, "description", location).trim();
        List<String> tags = parseTags(root, location);
        boolean disableModelInvocation = parseDisableModelInvocation(root, location);
        try {
            SkillDescriptor descriptor = new SkillDescriptor(
                    name,
                    description,
                    sourceId,
                    tags,
                    disableModelInvocation,
                    location);
            return new SkillDocument(descriptor, frontmatter.body());
        } catch (SkillValidationException error) {
            throw invalid(location, error.getMessage(), error);
        }
    }

    /** Parses a file with a preflight size check and a second bounded read to handle concurrent growth. */
    public SkillDocument parse(String sourceId, Path file) throws IOException {
        Objects.requireNonNull(file, "file");
        Path normalized = file.toAbsolutePath().normalize();
        if (Files.size(normalized) > MAX_FILE_BYTES) {
            throw invalid(normalized.toString(), "file exceeds " + MAX_FILE_BYTES + " bytes", null);
        }
        try (InputStream input = Files.newInputStream(normalized)) {
            return parse(sourceId, normalized.toString(), input);
        }
    }

    /** Reads at most the configured limit plus one byte and rejects malformed UTF-8 instead of replacing it. */
    public SkillDocument parse(String sourceId, String location, InputStream input) throws IOException {
        Objects.requireNonNull(input, "input");
        byte[] bytes = input.readNBytes(MAX_FILE_BYTES + 1);
        if (bytes.length > MAX_FILE_BYTES) {
            throw invalid(location, "input exceeds " + MAX_FILE_BYTES + " bytes", null);
        }
        try {
            String markdown = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
            return parse(sourceId, location, markdown);
        } catch (CharacterCodingException error) {
            throw invalid(location, "input is not valid UTF-8", error);
        }
    }

    /** Normalizes BOM and all common newline conventions before delimiter detection. */
    private static String normalize(String markdown) {
        String withoutBom = markdown.startsWith("\uFEFF") ? markdown.substring(1) : markdown;
        return withoutBom.replace("\r\n", "\n").replace('\r', '\n');
    }

    /** Splits exactly one opening and closing delimiter pair and trims only the Markdown body edges. */
    private static Frontmatter extractFrontmatter(String location, String markdown) {
        int firstLineEnd = markdown.indexOf('\n');
        int openingEnd = firstLineEnd < 0 ? markdown.length() : firstLineEnd;
        if (!markdown.substring(0, openingEnd).equals(FRONTMATTER_DELIMITER) || firstLineEnd < 0) {
            throw invalid(location, "missing opening --- frontmatter delimiter", null);
        }
        int yamlStart = firstLineEnd + 1;
        int cursor = yamlStart;
        while (cursor <= markdown.length()) {
            int lineEnd = markdown.indexOf('\n', cursor);
            if (lineEnd < 0) {
                lineEnd = markdown.length();
            }
            if (markdown.substring(cursor, lineEnd).equals(FRONTMATTER_DELIMITER)) {
                String yaml = markdown.substring(yamlStart, cursor);
                int bodyStart = lineEnd < markdown.length() ? lineEnd + 1 : lineEnd;
                return new Frontmatter(yaml, markdown.substring(bodyStart).trim());
            }
            if (lineEnd == markdown.length()) {
                break;
            }
            cursor = lineEnd + 1;
        }
        throw invalid(location, "missing closing --- frontmatter delimiter", null);
    }

    /** Parses YAML into a tree so unknown extension fields remain inert data. */
    private JsonNode parseYaml(String location, String yaml) {
        try {
            validateYamlStructure(location, yaml);
            JsonNode root = yamlMapper.readTree(yaml);
            if (root == null || !root.isObject()) {
                throw invalid(location, "frontmatter must be a YAML object", null);
            }
            return root;
        } catch (IOException error) {
            throw invalid(location, "invalid YAML frontmatter: " + error.getMessage(), error);
        }
    }

    /** Rejects excessive depth and aliases during streaming, before recursive tree materialization. */
    private void validateYamlStructure(String location, String yaml) throws IOException {
        int depth = 0;
        try (JsonParser parser = yamlMapper.getFactory().createParser(yaml)) {
            JsonToken token;
            while ((token = parser.nextToken()) != null) {
                if (token == JsonToken.START_OBJECT || token == JsonToken.START_ARRAY) {
                    depth++;
                    if (depth > MAX_YAML_DEPTH) {
                        throw invalid(location, "YAML nesting exceeds " + MAX_YAML_DEPTH, null);
                    }
                } else if (token == JsonToken.END_OBJECT || token == JsonToken.END_ARRAY) {
                    depth--;
                }
                if (parser instanceof YAMLParser yamlParser && yamlParser.isCurrentAlias()) {
                    throw invalid(location, "YAML aliases are not supported", null);
                }
            }
        }
    }

    /** Reads a required non-blank textual frontmatter field. */
    private static String requiredText(JsonNode root, String field, String location) {
        JsonNode value = root.get(field);
        if (value == null || !value.isTextual() || value.textValue().isBlank()) {
            throw invalid(location, "frontmatter field '" + field + "' must be a non-blank string", null);
        }
        return value.textValue();
    }

    /** Reads optional string tags while rejecting mixed-type arrays. */
    private static List<String> parseTags(JsonNode root, String location) {
        JsonNode value = root.get("tags");
        if (value == null) {
            return List.of();
        }
        if (!value.isArray()) {
            throw invalid(location, "frontmatter field 'tags' must be an array of strings", null);
        }
        List<String> tags = new ArrayList<>();
        for (JsonNode tag : value) {
            if (!tag.isTextual() || tag.textValue().isBlank()) {
                throw invalid(location, "frontmatter field 'tags' must contain only non-blank strings", null);
            }
            tags.add(tag.textValue());
        }
        return List.copyOf(tags);
    }

    /** Reads the optional boolean invocation policy without accepting truthy strings or numbers. */
    private static boolean parseDisableModelInvocation(JsonNode root, String location) {
        JsonNode value = root.get("disable-model-invocation");
        if (value == null) {
            return false;
        }
        if (!value.isBoolean()) {
            throw invalid(location, "frontmatter field 'disable-model-invocation' must be boolean", null);
        }
        return value.booleanValue();
    }

    /** Creates a consistent validation error containing the resource location. */
    private static SkillValidationException invalid(String location, String message, Throwable cause) {
        String detail = "Invalid skill at " + location + ": " + message;
        return cause == null ? new SkillValidationException(detail) : new SkillValidationException(detail, cause);
    }

    /** Internal parsed frontmatter pair. */
    private record Frontmatter(String yaml, String body) {
    }
}
