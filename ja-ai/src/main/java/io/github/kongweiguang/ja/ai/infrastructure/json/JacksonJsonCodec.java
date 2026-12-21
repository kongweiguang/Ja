/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.infrastructure.json;

import com.fasterxml.jackson.core.JacksonException;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonBoolean;
import io.github.kongweiguang.ja.ai.domain.json.JsonCodec;
import io.github.kongweiguang.ja.ai.domain.json.JsonNull;
import io.github.kongweiguang.ja.ai.domain.json.JsonNumber;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import java.util.Iterator;
import java.util.Map;
import java.util.Objects;

/**
 * Thread-safe Jackson 2 codec adapter; Jackson nodes remain private implementation details.
 *
 * @author kongweiguang
 */
public final class JacksonJsonCodec implements JsonCodec {
    private static final int STRICT_MAX_NESTING_DEPTH = 64;
    private static final int STRICT_MAX_NUMBER_LENGTH = 256;
    private static final int STRICT_MAX_STRING_LENGTH = 16_777_216;

    private final ObjectMapper objectMapper;
    private final ObjectMapper strictObjectMapper;

    /** Creates an immutable-after-construction mapper with Java time support and exact decimals. */
    public JacksonJsonCodec() {
        this(defaultMapper());
    }

    /**
     * Uses a caller-configured mapper without mutating it, preserving safe concurrent publication.
     *
     * @param objectMapper fully configured Jackson 2 mapper
     */
    public JacksonJsonCodec(ObjectMapper objectMapper) {
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper")
                .copy()
                .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
        this.strictObjectMapper = strictObjectMapper(this.objectMapper);
    }

    /** Serializes any domain JSON value without exposing a Jackson node. */
    @Override
    public String toJson(JsonValue value) {
        Objects.requireNonNull(value, "value");
        try {
            return objectMapper.writeValueAsString(toNode(value));
        } catch (JacksonException error) {
            throw JaException.internalError("Failed to serialize JSON value", error);
        }
    }

    /** Parses malformed input as a third-party protocol failure. */
    @Override
    public JsonValue parse(String json) {
        Objects.requireNonNull(json, "json");
        try {
            return fromNode(objectMapper.readTree(json));
        } catch (JacksonException error) {
            throw JaException.protocolError("Invalid JSON: " + error.getOriginalMessage(), error);
        }
    }

    /** Parses an object root and rejects arrays, scalars, and null roots. */
    @Override
    public JsonObject parseObject(String json) {
        JsonValue value = parse(json);
        if (value instanceof JsonObject object) {
            return object;
        }
        throw JaException.protocolError("Expected a JSON object root");
    }

    /**
     * Parses tool-call arguments with duplicate-key, trailing-token, and bounded parser constraints.
     *
     * <p>Strict parsing happens at the first raw JSON boundary so duplicate fields cannot collapse
     * and trailing tokens cannot be discarded before a structured-output fallback sees the value.
     * The thrown protocol error retains only parser diagnostics, never re-serialized partial input.
     */
    @Override
    public JsonObject parseStrictObject(String json) {
        Objects.requireNonNull(json, "json");
        try {
            JsonNode node = strictObjectMapper.readValue(json, JsonNode.class);
            if (node == null || !node.isObject()) {
                throw JaException.protocolError("Expected a JSON object root");
            }
            return (JsonObject) fromNode(node);
        } catch (JacksonException error) {
            String detail = error.getOriginalMessage();
            throw JaException.protocolError(
                    "Invalid strict JSON object: "
                            + (detail == null || detail.isBlank() ? "malformed JSON" : detail),
                    error);
        }
    }

    /** Serializes DTOs and domain values through the same mapper. */
    @Override
    public <T> String serialize(T value) {
        if (value instanceof JsonValue jsonValue) {
            return toJson(jsonValue);
        }
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JacksonException error) {
            throw JaException.internalError("Failed to serialize value as JSON", error);
        }
    }

    /** Deserializes DTOs or domain JSON subtypes without leaking nodes through the interface. */
    @Override
    public <T> T deserialize(String json, Class<T> type) {
        Objects.requireNonNull(type, "type");
        if (JsonValue.class.isAssignableFrom(type)) {
            JsonValue value = parse(json);
            if (type.isInstance(value)) {
                return type.cast(value);
            }
            throw JaException.protocolError("JSON root is not " + type.getSimpleName());
        }
        try {
            return objectMapper.readValue(json, type);
        } catch (JacksonException error) {
            throw JaException.protocolError("Failed to deserialize JSON: " + error.getOriginalMessage(), error);
        }
    }

    /** Builds an isolated mapper enforcing strict duplicate, trailing-token, and size limits. */
    private static ObjectMapper strictObjectMapper(ObjectMapper base) {
        ObjectMapper strict = base.copy();
        strict.enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
        strict.enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        strict.getFactory().setStreamReadConstraints(StreamReadConstraints.builder()
                .maxNestingDepth(STRICT_MAX_NESTING_DEPTH)
                .maxNumberLength(STRICT_MAX_NUMBER_LENGTH)
                .maxStringLength(STRICT_MAX_STRING_LENGTH)
                .build());
        return strict;
    }

    /** Builds the default mapper before safe publication to worker threads. */
    private static ObjectMapper defaultMapper() {
        ObjectMapper mapper = new ObjectMapper();
        mapper.registerModule(new JavaTimeModule());
        mapper.enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
        mapper.setNodeFactory(JsonNodeFactory.withExactBigDecimals(true));
        return mapper;
    }

    /** Converts domain values to private Jackson nodes recursively. */
    private JsonNode toNode(JsonValue value) {
        if (value instanceof JsonNull) {
            return JsonNodeFactory.instance.nullNode();
        }
        if (value instanceof JsonBoolean bool) {
            return JsonNodeFactory.instance.booleanNode(bool.value());
        }
        if (value instanceof JsonNumber number) {
            return JsonNodeFactory.instance.numberNode(number.value());
        }
        if (value instanceof JsonString string) {
            return JsonNodeFactory.instance.textNode(string.value());
        }
        if (value instanceof JsonArray array) {
            ArrayNode node = JsonNodeFactory.instance.arrayNode();
            array.values().forEach(item -> node.add(toNode(item)));
            return node;
        }
        if (value instanceof JsonObject object) {
            ObjectNode node = JsonNodeFactory.instance.objectNode();
            object.fields().forEach((key, item) -> node.set(key, toNode(item)));
            return node;
        }
        throw JaException.internalError("Unsupported JSON value: " + value.getClass().getName(), null);
    }

    /** Converts private Jackson nodes to immutable domain values recursively. */
    private JsonValue fromNode(JsonNode node) {
        if (node == null || node.isNull()) {
            return JsonNull.INSTANCE;
        }
        if (node.isBoolean()) {
            return JsonBoolean.of(node.booleanValue());
        }
        if (node.isNumber()) {
            return new JsonNumber(node.decimalValue());
        }
        if (node.isTextual()) {
            return new JsonString(node.textValue());
        }
        if (node.isArray()) {
            JsonValue[] values = new JsonValue[node.size()];
            for (int index = 0; index < node.size(); index++) {
                values[index] = fromNode(node.get(index));
            }
            return new JsonArray(java.util.Arrays.asList(values));
        }
        if (node.isObject()) {
            JsonObject.Builder builder = JsonObject.builder();
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                builder.put(field.getKey(), fromNode(field.getValue()));
            }
            return builder.build();
        }
        throw JaException.protocolError("Unsupported JSON node type: " + node.getNodeType());
    }
}
