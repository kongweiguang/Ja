/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.output;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonBoolean;
import io.github.kongweiguang.ja.ai.domain.json.JsonNull;
import io.github.kongweiguang.ja.ai.domain.json.JsonNumber;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Immutable structured-output contract binding a stable identity to a result type and strict schema.
 *
 * <p>The contract validates its schema locally without any JSON codec dependency so the domain layer
 * stays pure Java and fingerprints stay deterministic across processes and serialization libraries.
 *
 * @author kongweiguang
 * @param id stable contract identity matching {@code [a-zA-Z0-9._-]{1,128}}
 * @param resultType concrete Java result type decoded from the validated JSON value
 * @param schema root-object JSON Schema describing the accepted payload
 * @param strategy explicit or automatic structured-output strategy mode
 * @param maxCorrectionAttempts bounded correction budget in the inclusive range 0..5
 * @param <T> decoded result type
 */
public record OutputContract<T>(
        String id,
        Class<T> resultType,
        JsonObject schema,
        OutputStrategyMode strategy,
        int maxCorrectionAttempts) {
    private static final Pattern VALID_ID = Pattern.compile("^[a-zA-Z0-9._-]{1,128}$");
    private static final int MAX_CORRECTION_ATTEMPTS = 5;
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    /** Validates identity, result type, schema root and references, strategy, and correction budget. */
    public OutputContract {
        if (id == null || id.isBlank() || !VALID_ID.matcher(id).matches()) {
            throw JaException.invalidArgument(
                    "output contract id must match [a-zA-Z0-9._-]{1,128}");
        }
        validateResultType(resultType);
        if (schema == null) {
            throw JaException.invalidArgument("output contract schema is required");
        }
        validateSchema(schema);
        if (strategy == null) {
            throw JaException.invalidArgument("output contract strategy is required");
        }
        if (maxCorrectionAttempts < 0 || maxCorrectionAttempts > MAX_CORRECTION_ATTEMPTS) {
            throw JaException.invalidArgument(
                    "maxCorrectionAttempts must be between 0 and " + MAX_CORRECTION_ATTEMPTS);
        }
    }

    /**
     * Computes a stable SHA-256 fingerprint over identity, result type, and canonical schema JSON.
     *
     * <p>Strategy and correction budget are execution policy rather than contract shape, so changing
     * them through the wither helpers intentionally preserves the fingerprint.
     *
     * @return lowercase hexadecimal SHA-256 digest
     */
    public String fingerprint() {
        String material = id + "|" + resultType.getName() + "|" + canonicalJson(schema);
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(material.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException error) {
            throw JaException.internalError("SHA-256 is unavailable", error);
        }
    }

    /** Returns a copy using a different strategy mode while preserving the contract shape. */
    public OutputContract<T> withStrategy(OutputStrategyMode strategy) {
        return new OutputContract<>(id, resultType, schema, strategy, maxCorrectionAttempts);
    }

    /** Returns a copy using a different correction budget while preserving the contract shape. */
    public OutputContract<T> withMaxCorrectionAttempts(int maxCorrectionAttempts) {
        return new OutputContract<>(id, resultType, schema, strategy, maxCorrectionAttempts);
    }

    /** Rejects non-reference, array, void, and untyped Object result types. */
    private static void validateResultType(Class<?> resultType) {
        if (resultType == null) {
            throw JaException.invalidArgument("output contract resultType is required");
        }
        if (resultType.isPrimitive()
                || resultType.isArray()
                || resultType == void.class
                || resultType == Void.class
                || resultType == Object.class) {
            throw JaException.invalidArgument(
                    "output contract resultType must be a concrete non-array reference type: "
                            + resultType.getName());
        }
    }

    /** Requires an object-root schema and rejects every external or malformed reference. */
    private static void validateSchema(JsonObject schema) {
        JsonValue rootType = schema.get("type");
        if (!(rootType instanceof JsonString type) || !"object".equals(type.value())) {
            throw JaException.invalidArgument("output contract schema root type must be object");
        }
        validateRefs(schema, "$");
    }

    /** Walks objects and arrays so nested references cannot bypass local-only enforcement. */
    private static void validateRefs(JsonValue value, String path) {
        if (value instanceof JsonObject object) {
            for (Map.Entry<String, JsonValue> entry : object.fields().entrySet()) {
                String fieldPath = path + "." + entry.getKey();
                if ("$ref".equals(entry.getKey())) {
                    validateRef(entry.getValue(), fieldPath);
                } else {
                    validateRefs(entry.getValue(), fieldPath);
                }
            }
            return;
        }
        if (value instanceof JsonArray array) {
            List<JsonValue> values = array.values();
            for (int index = 0; index < values.size(); index++) {
                validateRefs(values.get(index), path + "[" + index + "]");
            }
        }
    }

    /** Accepts only local JSON-pointer references and rejects network or relative targets. */
    private static void validateRef(JsonValue value, String path) {
        if (!(value instanceof JsonString ref)) {
            throw JaException.invalidArgument(
                    "output contract schema $ref at " + path + " must be a string");
        }
        String target = ref.value();
        if (target.contains("://") || !target.startsWith("#/")) {
            throw JaException.invalidArgument(
                    "output contract schema $ref at " + path
                            + " must be a local JSON pointer (#/...): " + target);
        }
    }

    /** Serializes a JSON value with sorted object keys and compact separators for hashing. */
    private static String canonicalJson(JsonValue value) {
        StringBuilder output = new StringBuilder();
        appendCanonicalJson(output, value);
        return output.toString();
    }

    /** Appends one canonical JSON value without introducing codec dependencies. */
    private static void appendCanonicalJson(StringBuilder output, JsonValue value) {
        switch (value) {
            case JsonNull ignored -> output.append("null");
            case JsonBoolean bool -> output.append(bool.value());
            case JsonNumber number -> appendCanonicalNumber(output, number.value());
            case JsonString string -> appendJsonString(output, string.value());
            case JsonArray array -> {
                output.append('[');
                List<JsonValue> values = array.values();
                for (int index = 0; index < values.size(); index++) {
                    if (index > 0) {
                        output.append(',');
                    }
                    appendCanonicalJson(output, values.get(index));
                }
                output.append(']');
            }
            case JsonObject object -> {
                output.append('{');
                List<String> keys = new ArrayList<>(object.fields().keySet());
                keys.sort(Comparator.naturalOrder());
                for (int index = 0; index < keys.size(); index++) {
                    if (index > 0) {
                        output.append(',');
                    }
                    String key = keys.get(index);
                    appendJsonString(output, key);
                    output.append(':');
                    appendCanonicalJson(output, object.fields().get(key));
                }
                output.append('}');
            }
        }
    }

    /** Normalizes numerically equal decimals so scale differences cannot change the fingerprint. */
    private static void appendCanonicalNumber(StringBuilder output, BigDecimal value) {
        if (value.signum() == 0) {
            output.append('0');
            return;
        }
        output.append(value.stripTrailingZeros().toPlainString());
    }

    /** Escapes JSON strings identically to standard compact JSON serialization. */
    private static void appendJsonString(StringBuilder output, String value) {
        output.append('"');
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            switch (character) {
                case '"' -> output.append("\\\"");
                case '\\' -> output.append("\\\\");
                case '\b' -> output.append("\\b");
                case '\f' -> output.append("\\f");
                case '\n' -> output.append("\\n");
                case '\r' -> output.append("\\r");
                case '\t' -> output.append("\\t");
                default -> {
                    if (character < 0x20) {
                        output.append("\\u")
                                .append(HEX[(character >> 12) & 0xF])
                                .append(HEX[(character >> 8) & 0xF])
                                .append(HEX[(character >> 4) & 0xF])
                                .append(HEX[character & 0xF]);
                    } else {
                        output.append(character);
                    }
                }
            }
        }
        output.append('"');
    }
}
