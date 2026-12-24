/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.json;

import java.math.BigDecimal;
import java.util.Objects;

/**
 * JSON number backed by {@link BigDecimal} so parsing and serialization never lose decimal precision.
 *
 * @author kongweiguang
 * @param value exact decimal value
 */
public record JsonNumber(BigDecimal value) implements JsonValue {
    /** Rejects null and non-finite numeric representations at the domain boundary. */
    public JsonNumber {
        Objects.requireNonNull(value, "value");
    }

    /** Creates an exact integer number. */
    public JsonNumber(long value) {
        this(BigDecimal.valueOf(value));
    }

    /** Creates a decimal using the canonical string representation of a double. */
    public JsonNumber(double value) {
        this(BigDecimal.valueOf(value));
    }

    /** Creates a number from its JSON decimal representation. */
    public static JsonNumber of(String value) {
        try {
            return new JsonNumber(new BigDecimal(value));
        } catch (NumberFormatException error) {
            throw new IllegalArgumentException("Invalid JSON number: " + value, error);
        }
    }

    /** Creates a number from an exact decimal. */
    public static JsonNumber of(BigDecimal value) {
        return new JsonNumber(value);
    }

    /** Returns this value as an int, rejecting fractional or overflowing values. */
    public int intValueExact() {
        return value.intValueExact();
    }

    /**
     * Returns a canonical {@link BigDecimal} with signed zero normalized and trailing zeros removed
     * without introducing negative scales for whole numbers.
     */
    @Override
    public Object toJava() {
        if (value.compareTo(BigDecimal.ZERO) == 0) {
            return BigDecimal.ZERO;
        }
        BigDecimal stripped = value.stripTrailingZeros();
        return stripped.scale() < 0 ? stripped.setScale(0) : stripped;
    }

    /** Compares JSON numbers by numeric value rather than insignificant decimal scale. */
    @Override
    public boolean equals(Object other) {
        return other instanceof JsonNumber number && value.compareTo(number.value) == 0;
    }

    /** Uses a scale-normalized hash consistent with numeric equality. */
    @Override
    public int hashCode() {
        return value.stripTrailingZeros().hashCode();
    }
}
