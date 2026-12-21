/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.json;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Immutable JSON array with a defensive copy of its elements.
 *
 * @author kongweiguang
 * @param values ordered JSON values
 */
public record JsonArray(List<JsonValue> values) implements JsonValue {
    /** Copies the list so later caller mutations cannot change this value. */
    public JsonArray {
        Objects.requireNonNull(values, "values");
        values = List.copyOf(values);
    }

    /** Creates an array from varargs while preserving encounter order. */
    public static JsonArray of(JsonValue... values) {
        return new JsonArray(Arrays.asList(values));
    }

    /** Creates an array from an existing list. */
    public static JsonArray of(List<JsonValue> values) {
        return new JsonArray(values);
    }

    /** Returns the number of elements. */
    public int size() {
        return values.size();
    }

    /** Returns an element by zero-based index. */
    public JsonValue get(int index) {
        return values.get(index);
    }
}
