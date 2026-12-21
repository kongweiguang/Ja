/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.json;

/**
 * JSON codec port keeping Jackson-specific types outside the domain and provider contracts.
 *
 * @author kongweiguang
 */
public interface JsonCodec {
    /** Serializes a domain JSON value. */
    String toJson(JsonValue value);

    /** Parses any JSON value and rejects malformed input with {@code JaException}. */
    JsonValue parse(String json);

    /** Parses an object and rejects valid JSON of another root type. */
    JsonObject parseObject(String json);

    /** Serializes an arbitrary DTO through the configured infrastructure codec. */
    <T> String serialize(T value);

    /** Deserializes a DTO or a domain {@link JsonValue} subtype. */
    <T> T deserialize(String json, Class<T> type);
}
