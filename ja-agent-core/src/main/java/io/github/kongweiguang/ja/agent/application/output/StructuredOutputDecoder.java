/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application.output;

import io.github.kongweiguang.ja.ai.domain.json.JsonObject;

/**
 * Dependency-inversion port for strict JSON parsing, strict Java decoding, and canonical serialization.
 *
 * <p>Keeping this port in the application layer lets the validator enforce the fixed five-step
 * pipeline while infrastructure owns the Jackson configuration and exception translation.
 *
 * @author kongweiguang
 */
public interface StructuredOutputDecoder {
    /**
     * Parses raw candidate JSON strictly and requires an object root without duplicate keys or trailing tokens.
     *
     * @param rawJson raw candidate JSON text
     * @return immutable domain JSON object
     * @throws StructuredOutputParseException when parsing, duplicate detection, root typing, or token checks fail
     */
    JsonObject parseStrictObject(String rawJson);

    /**
     * Decodes a validated JSON object into the requested concrete reference type.
     *
     * @param jsonObject parsed candidate object
     * @param resultType concrete target type
     * @param <T> target type
     * @return decoded value, or the original object when {@code resultType == JsonObject.class}
     * @throws StructuredOutputParseException when strict binding or coercion rules reject the value
     */
    <T> T decode(JsonObject jsonObject, Class<T> resultType);

    /**
     * Serializes a JSON object into compact deterministic canonical JSON.
     *
     * @param jsonObject validated candidate object
     * @return canonical JSON text
     */
    String toCanonicalJson(JsonObject jsonObject);
}
