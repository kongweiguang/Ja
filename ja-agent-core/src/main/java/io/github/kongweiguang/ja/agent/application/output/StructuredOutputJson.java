/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application.output;

import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonBoolean;
import io.github.kongweiguang.ja.ai.domain.json.JsonNull;
import io.github.kongweiguang.ja.ai.domain.json.JsonNumber;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * Deterministic JSON writer shared by structured-output strategies, diagnostics, and the strict decoder.
 *
 * <p>Object keys are sorted so canonical output is stable across key insertion orders, and numbers are
 * normalized to their plain decimal form when that expansion stays within a bounded digit budget
 * (huge magnitudes fall back to compact scientific notation) so equal decimals never produce
 * different text and hostile exponents cannot force excessive allocations. The writer stays
 * dependency-free so application-layer diagnostics never need a Jackson mapper.
 *
 * @author kongweiguang
 */
public final class StructuredOutputJson {
    private static final char[] HEX = "0123456789abcdef".toCharArray();
    /**
     * Maximum absolute decimal scale or integer-digit count permitted before falling back to
     * scientific notation. Prevents {@link BigDecimal#toPlainString()} from allocating gigabytes
     * for hostile inputs such as {@code 1e10000000}.
     */
    private static final int MAX_PLAIN_DECIMAL_DIGITS = 1_024;

    /** Prevents instantiation of this stateless utility. */
    private StructuredOutputJson() {
    }

    /**
     * Serializes a domain JSON value into compact canonical JSON with recursively sorted object keys.
     *
     * @param value JSON value to serialize
     * @return deterministic compact JSON text
     */
    public static String canonical(JsonValue value) {
        Objects.requireNonNull(value, "value");
        StringBuilder output = new StringBuilder();
        appendCanonical(output, value);
        return output.toString();
    }

    /**
     * Quotes one Java string as a JSON string literal with standard escapes for control characters.
     *
     * @param value string value to quote
     * @return quoted JSON string literal
     */
    public static String quote(String value) {
        Objects.requireNonNull(value, "value");
        StringBuilder output = new StringBuilder(value.length() + 2);
        appendQuoted(output, value);
        return output.toString();
    }

    /** Appends one canonical JSON value without introducing dependency on any codec library. */
    private static void appendCanonical(StringBuilder output, JsonValue value) {
        switch (value) {
            case JsonNull ignored -> output.append("null");
            case JsonBoolean bool -> output.append(bool.value());
            case JsonNumber number -> appendCanonicalNumber(output, number.value());
            case JsonString string -> appendQuoted(output, string.value());
            case JsonArray array -> {
                output.append('[');
                List<JsonValue> values = array.values();
                for (int index = 0; index < values.size(); index++) {
                    if (index > 0) {
                        output.append(',');
                    }
                    appendCanonical(output, values.get(index));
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
                    appendQuoted(output, key);
                    output.append(':');
                    appendCanonical(output, object.fields().get(key));
                }
                output.append('}');
            }
        }
    }

    /**
     * Formats one decimal with bounded allocation so hostile exponents cannot exhaust memory.
     *
     * <p>Removes insignificant decimal zeros and avoids scientific notation when the plain
     * representation stays within a safe digit budget; otherwise keeps the compact scientific
     * form. This is the single bounded numeric formatter shared by structured output and tool
     * fingerprint canonicalization.
     *
     * @param value decimal to format
     * @return deterministic bounded decimal text
     */
    public static String formatNumber(BigDecimal value) {
        Objects.requireNonNull(value, "value");
        if (value.signum() == 0) {
            return "0";
        }
        BigDecimal stripped = value.stripTrailingZeros();
        int scale = stripped.scale();
        int precision = stripped.precision();
        // toPlainString() allocates precision - scale digits for the integer part plus scale
        // fractional digits. Reject any representation whose total plain digit count would
        // exceed the cap, keeping BigDecimal.toString() (scientific) as the safe fallback.
        long integerDigits = (long) precision - scale;
        long fractionalDigits = Math.max(0, scale);
        if (Math.abs((long) scale) > MAX_PLAIN_DECIMAL_DIGITS
                || integerDigits > MAX_PLAIN_DECIMAL_DIGITS
                || fractionalDigits > MAX_PLAIN_DECIMAL_DIGITS
                || integerDigits + fractionalDigits > MAX_PLAIN_DECIMAL_DIGITS) {
            return stripped.toString();
        }
        return stripped.toPlainString();
    }

    /** Appends one bounded canonical decimal number to the shared output buffer. */
    private static void appendCanonicalNumber(StringBuilder output, BigDecimal value) {
        output.append(formatNumber(value));
    }

    /** Escapes strings according to JSON syntax while keeping printable Unicode text readable. */
    private static void appendQuoted(StringBuilder output, String value) {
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
