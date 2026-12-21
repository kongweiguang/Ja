/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.json;

/**
 * JSON null singleton value.
 *
 * @author kongweiguang
 */
public record JsonNull() implements JsonValue {
    /** Shared instance because JSON null has no state. */
    public static final JsonNull INSTANCE = new JsonNull();

    /** Returns the shared null value. */
    public static JsonNull of() {
        return INSTANCE;
    }
}
