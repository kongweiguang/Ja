/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.json;

/**
 * Sealed provider-neutral JSON value; infrastructure codecs cannot leak into domain APIs.
 *
 * @author kongweiguang
 */
public sealed interface JsonValue permits JsonNull, JsonBoolean, JsonNumber, JsonString, JsonArray, JsonObject {
    /**
     * Wraps a string without introducing a codec dependency.
     *
     * @return JSON string value
     */
    static JsonString of(String value) {
        return new JsonString(value);
    }

    /**
     * Wraps an integer without losing precision.
     *
     * @return JSON number value
     */
    static JsonNumber of(long value) {
        return new JsonNumber(value);
    }

    /**
     * Wraps a boolean value.
     *
     * @return JSON boolean value
     */
    static JsonBoolean of(boolean value) {
        return JsonBoolean.of(value);
    }

    /**
     * Converts this JSON value to a pure-JDK representation with canonicalized numbers.
     *
     * <p>Objects become unmodifiable insertion-ordered maps, arrays become unmodifiable lists,
     * JSON nulls become Java {@code null}, and numbers normalize trailing zeros and signed zero so
     * durable round trips compare equal.
     *
     * @return pure-JDK value, or {@code null} for {@link JsonNull}
     */
    Object toJava();
}
