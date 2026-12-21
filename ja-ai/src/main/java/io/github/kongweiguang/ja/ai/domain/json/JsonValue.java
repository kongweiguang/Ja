/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.json;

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
}
