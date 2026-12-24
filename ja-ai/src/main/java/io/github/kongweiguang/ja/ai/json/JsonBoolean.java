/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.json;

/**
 * Immutable JSON boolean value.
 *
 * @author kongweiguang
 * @param value boolean value
 */
public record JsonBoolean(boolean value) implements JsonValue {
    /** Shared true value. */
    public static final JsonBoolean TRUE = new JsonBoolean(true);
    /** Shared false value. */
    public static final JsonBoolean FALSE = new JsonBoolean(false);

    /** Returns a shared boolean instance to avoid needless allocation. */
    public static JsonBoolean of(boolean value) {
        return value ? TRUE : FALSE;
    }

    /** Returns the underlying boolean scalar. */
    @Override
    public Object toJava() {
        return value;
    }
}
