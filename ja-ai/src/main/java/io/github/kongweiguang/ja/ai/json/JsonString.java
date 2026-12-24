/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.json;

import java.util.Objects;

/**
 * Immutable JSON string value.
 *
 * @author kongweiguang
 * @param value Unicode string value
 */
public record JsonString(String value) implements JsonValue {
    /** Rejects Java null; JSON null is represented by {@link JsonNull}. */
    public JsonString {
        Objects.requireNonNull(value, "value");
    }

    /** Creates a JSON string. */
    public static JsonString of(String value) {
        return new JsonString(value);
    }

    /** Returns the underlying string value. */
    @Override
    public Object toJava() {
        return value;
    }
}
