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

    /**
     * Parses a tool-argument object with strict duplicate-key and trailing-token rejection.
     *
     * <p>This is a mandatory codec contract rather than a convenience default: every
     * implementation must reject duplicate keys and trailing tokens at the first raw JSON boundary
     * so no provider adapter can silently downgrade strict parsing to {@link #parseObject(String)}.
     */
    JsonObject parseStrictObject(String json);

    /** Serializes an arbitrary DTO through the configured infrastructure codec. */
    <T> String serialize(T value);

    /** Deserializes a DTO or a domain {@link JsonValue} subtype. */
    <T> T deserialize(String json, Class<T> type);
}
