/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.approval;

import io.github.kongweiguang.ja.ai.domain.error.SensitiveDataSanitizer;
import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonBoolean;
import io.github.kongweiguang.ja.ai.domain.json.JsonNull;
import io.github.kongweiguang.ja.ai.domain.json.JsonNumber;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ToolCallContext;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Default fail-closed argument projector: allowlisted scalar strings are sanitized and bounded,
 * sensitive keys are always redacted, and every other field exposes only its JSON type and length.
 *
 * @author kongweiguang
 */
public final class DefaultApprovalArgumentProjector implements ApprovalArgumentProjector {
    /** Fixed replacement for credential-bearing keys. */
    public static final String REDACTED = "[redacted]";
    /** Maximum displayed length of an allowlisted string value. */
    public static final int MAX_ALLOWLISTED_STRING_LENGTH = 256;
    /** Wildcard tool key for an allowlist applied to tools without a dedicated entry. */
    private static final String WILDCARD_TOOL = "*";
    private static final Set<String> SENSITIVE_KEY_WORDS = Set.of(
            "token", "secret", "secrets", "password", "passwd", "pwd", "apikey",
            "authorization", "credential", "credentials", "privatekey", "secretkey", "cookie");
    private static final DefaultApprovalArgumentProjector STRICT_DEFAULT =
            new DefaultApprovalArgumentProjector(Map.of());

    private final Map<String, Set<String>> allowedFieldsByTool;

    /** Creates a projector with no allowlisted fields, so every non-sensitive value is metadata. */
    public DefaultApprovalArgumentProjector() {
        this(Map.of());
    }

    /**
     * Creates a projector with optional per-tool field allowlists; a {@code "*"} key supplies the
     * fallback allowlist for tools without a dedicated entry.
     *
     * @param allowedFieldsByTool map from tool name to allowed top-level field names
     */
    public DefaultApprovalArgumentProjector(
            Map<String, ? extends Collection<String>> allowedFieldsByTool) {
        Objects.requireNonNull(allowedFieldsByTool, "allowedFieldsByTool");
        LinkedHashMap<String, Set<String>> copy = new LinkedHashMap<>();
        allowedFieldsByTool.forEach((toolName, fields) -> {
            Objects.requireNonNull(toolName, "toolName");
            Objects.requireNonNull(fields, "allowed fields");
            if (toolName.isBlank()) {
                throw new IllegalArgumentException("toolName cannot be blank");
            }
            LinkedHashSet<String> fieldNames = new LinkedHashSet<>();
            for (String field : fields) {
                Objects.requireNonNull(field, "field name");
                if (field.isBlank()) {
                    throw new IllegalArgumentException("field name cannot be blank");
                }
                fieldNames.add(field);
            }
            copy.put(toolName, Collections.unmodifiableSet(fieldNames));
        });
        this.allowedFieldsByTool = Collections.unmodifiableMap(copy);
    }

    /** Returns the shared strict projector with no allowlisted fields. */
    public static DefaultApprovalArgumentProjector strictDefault() {
        return STRICT_DEFAULT;
    }

    /** Creates a strict projector with explicit per-tool field allowlists. */
    public static DefaultApprovalArgumentProjector withAllowedFields(
            Map<String, ? extends Collection<String>> allowedFieldsByTool) {
        return new DefaultApprovalArgumentProjector(allowedFieldsByTool);
    }

    /** Projects arguments preserving field order while enforcing redaction and disclosure rules. */
    @Override
    public JsonObject project(ToolCallContext context, AgentTool tool, JsonObject arguments) {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(tool, "tool");
        Objects.requireNonNull(arguments, "arguments");
        String toolName = Objects.requireNonNull(tool.definition(), "tool.definition").name();
        Set<String> allowedFields = allowedFields(toolName, context.toolName());
        JsonObject.Builder projected = JsonObject.builder();
        for (Map.Entry<String, JsonValue> field : arguments.fields().entrySet()) {
            String name = field.getKey();
            JsonValue value = field.getValue();
            if (isSensitiveKey(name)) {
                projected.put(name, JsonString.of(REDACTED));
            } else if (allowedFields.contains(name)) {
                projected.put(name, projectAllowed(value));
            } else {
                projected.put(name, metadata(value));
            }
        }
        return projected.build();
    }

    /** Looks up a definition/tool allowlist in order and falls back to the wildcard entry. */
    private Set<String> allowedFields(String definitionToolName, String contextToolName) {
        Set<String> fields = allowedFieldsByTool.get(definitionToolName);
        if (fields == null) {
            fields = allowedFieldsByTool.get(contextToolName);
        }
        if (fields == null) {
            fields = allowedFieldsByTool.get(WILDCARD_TOOL);
        }
        return fields == null ? Set.of() : fields;
    }

    /** Sanitizes and bounds allowlisted scalar strings; nested values never expose raw payloads. */
    private static JsonValue projectAllowed(JsonValue value) {
        if (value instanceof JsonString string) {
            String sanitized = SensitiveDataSanitizer.sanitize(string.value());
            if (sanitized.length() > MAX_ALLOWLISTED_STRING_LENGTH) {
                sanitized = sanitized.substring(0, MAX_ALLOWLISTED_STRING_LENGTH);
            }
            return JsonString.of(sanitized);
        }
        if (value instanceof JsonObject || value instanceof JsonArray) {
            return metadata(value);
        }
        return value;
    }

    /** Builds a metadata-only placeholder carrying JSON type and a safe structural length. */
    private static JsonObject metadata(JsonValue value) {
        return JsonObject.builder()
                .put("type", typeName(value))
                .put("length", valueLength(value))
                .build();
    }

    /** Returns the JSON type name without inspecting nested values. */
    private static String typeName(JsonValue value) {
        return switch (value) {
            case JsonString ignored -> "string";
            case JsonNumber ignored -> "number";
            case JsonBoolean ignored -> "boolean";
            case JsonNull ignored -> "null";
            case JsonArray ignored -> "array";
            case JsonObject ignored -> "object";
        };
    }

    /** Returns a safe length: character count, textual number length, element count, or field count. */
    private static long valueLength(JsonValue value) {
        return switch (value) {
            case JsonString string -> string.value().length();
            case JsonNumber number -> number.value().toString().length();
            case JsonBoolean bool -> bool.value() ? 4L : 5L;
            case JsonNull ignored -> 0L;
            case JsonArray array -> array.size();
            case JsonObject object -> object.size();
        };
    }

    /**
     * Classifies credential-bearing keys using both the shared suffix predicate and word-boundary
     * matching so names such as {@code authorizationHeader} or {@code tokenValue} are redacted,
     * while plural accounting names such as {@code max_tokens} remain metadata.
     */
    private static boolean isSensitiveKey(String key) {
        if (SensitiveDataSanitizer.isSensitiveKeyName(key)) {
            return true;
        }
        List<String> words = keyWords(key);
        for (String word : words) {
            if (SENSITIVE_KEY_WORDS.contains(word)) {
                return true;
            }
        }
        for (int index = 0; index + 1 < words.size(); index++) {
            if (SENSITIVE_KEY_WORDS.contains(words.get(index) + words.get(index + 1))) {
                return true;
            }
        }
        return false;
    }

    /** Splits camelCase and separator-delimited keys into normalized lowercase words. */
    private static List<String> keyWords(String key) {
        List<String> words = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (int index = 0; index < key.length(); index++) {
            char c = key.charAt(index);
            if (!Character.isLetterOrDigit(c)) {
                flushWord(current, words);
                continue;
            }
            if (Character.isUpperCase(c)
                    && current.length() > 0
                    && index > 0
                    && Character.isLowerCase(key.charAt(index - 1))) {
                flushWord(current, words);
            }
            current.append(Character.toLowerCase(c));
        }
        flushWord(current, words);
        return words;
    }

    /** Moves one accumulated word into the result list when non-empty. */
    private static void flushWord(StringBuilder current, List<String> words) {
        if (current.length() > 0) {
            words.add(current.toString().toLowerCase(Locale.ROOT));
            current.setLength(0);
        }
    }
}
