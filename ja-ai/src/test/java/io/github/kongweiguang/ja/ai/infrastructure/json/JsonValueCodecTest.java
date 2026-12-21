/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.infrastructure.json;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonBoolean;
import io.github.kongweiguang.ja.ai.domain.json.JsonNull;
import io.github.kongweiguang.ja.ai.domain.json.JsonNumber;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * AIR/BCDE tests for every JSON type, ordering, defensive copies, DTOs, and malformed input.
 *
 * @author kongweiguang
 */
class JsonValueCodecTest {
    private final JacksonJsonCodec codec = new JacksonJsonCodec();

    /** Verifies correct round trips for all types, nesting, exact decimals, and field order. */
    @Test
    void roundTripsEveryTypeWithNestingAndFieldOrder() {
        JsonObject original = JsonObject.builder()
                .put("string", "hello\n世界")
                .put("integer", 7)
                .put("decimal", new JsonNumber(new BigDecimal("1.2300")))
                .put("boolean", true)
                .putNull("nothing")
                .put("array", new JsonArray(List.of(
                        new JsonString("x"),
                        JsonBoolean.FALSE,
                        JsonObject.builder().put("nested", 9).build())))
                .build();

        String json = codec.toJson(original);
        JsonObject parsed = codec.parseObject(json);

        assertEquals(original, parsed);
        assertEquals(List.of("string", "integer", "decimal", "boolean", "nothing", "array"),
                List.copyOf(parsed.fields().keySet()));
        assertEquals(0, new BigDecimal("1.2300").compareTo(
                ((JsonNumber) parsed.get("decimal")).value()));
        assertEquals(json, codec.toJson(parsed));
    }

    /** Verifies malformed JSON and valid non-object roots are explicit protocol errors. */
    @Test
    void rejectsMalformedJsonAndWrongObjectRoot() {
        JaException malformed = assertThrows(JaException.class, () -> codec.parse("{"));
        JaException wrongRoot = assertThrows(JaException.class, () -> codec.parseObject("[]"));

        assertEquals(JaErrorCode.PROTOCOL_ERROR, malformed.errorCode());
        assertEquals(JaErrorCode.PROTOCOL_ERROR, wrongRoot.errorCode());
    }

    /**
     * Verifies the strict tool-argument boundary rejects duplicate keys, trailing tokens, and
     * parser streams that exceed the configured nesting and numeric limits.
     */
    @Test
    void strictObjectParsingRejectsDuplicateTrailingAndOversizedArguments() {
        JsonObject valid = codec.parseStrictObject("{\"a\":1,\"nested\":{\"b\":true}}");
        assertEquals(1, valid.getInt("a"));

        JaException duplicate = assertThrows(
                JaException.class,
                () -> codec.parseStrictObject("{\"a\":1,\"a\":2}"));
        assertEquals(JaErrorCode.PROTOCOL_ERROR, duplicate.errorCode());

        JaException trailing = assertThrows(
                JaException.class,
                () -> codec.parseStrictObject("{\"a\":1} trailing"));
        assertEquals(JaErrorCode.PROTOCOL_ERROR, trailing.errorCode());

        JaException nestedDuplicate = assertThrows(
                JaException.class,
                () -> codec.parseStrictObject("{\"outer\":{\"x\":1,\"x\":2}}"));
        assertEquals(JaErrorCode.PROTOCOL_ERROR, nestedDuplicate.errorCode());

        String tooDeep = "{\"a\":".repeat(65) + "1" + "}".repeat(65);
        assertEquals(
                JaErrorCode.PROTOCOL_ERROR,
                assertThrows(JaException.class, () -> codec.parseStrictObject(tooDeep))
                        .errorCode());

        String longNumber = "{\"n\":" + "1".repeat(300) + "}";
        assertEquals(
                JaErrorCode.PROTOCOL_ERROR,
                assertThrows(JaException.class, () -> codec.parseStrictObject(longNumber))
                        .errorCode());
    }

    /** Verifies generic DTO serialization and domain subtype deserialization share the SPI. */
    @Test
    void serializesDtosAndDomainSubtypes() {
        TestDto dto = new TestDto("ja", 21);
        TestDto copy = codec.deserialize(codec.serialize(dto), TestDto.class);
        JsonObject object = codec.deserialize("{\"name\":\"ja\"}", JsonObject.class);

        assertEquals(dto, copy);
        assertEquals("ja", object.getString("name"));
    }

    /** Verifies boundary accessors and that caller mutations cannot alter built values. */
    @Test
    void enforcesDefensiveCopiesAndAccessorBoundaries() {
        LinkedHashMap<String, JsonValue> fields = new LinkedHashMap<>();
        fields.put("name", new JsonString("before"));
        JsonObject object = new JsonObject(fields);
        fields.put("name", new JsonString("after"));
        fields.put("later", JsonNull.INSTANCE);

        List<JsonValue> values = new ArrayList<>();
        values.add(new JsonNumber(1));
        JsonArray array = new JsonArray(values);
        values.clear();

        assertEquals("before", object.getString("name"));
        assertFalse(object.containsKey("later"));
        assertEquals(1, array.size());
        assertNull(object.getString("missing"));
        assertTrue(object.containsKey("name"));
        assertEquals(JaErrorCode.INVALID_ARGUMENT, assertThrows(
                JaException.class, () -> object.getInt("name")).errorCode());
        assertEquals(JaErrorCode.INVALID_ARGUMENT, assertThrows(
                JaException.class,
                () -> JsonObject.builder().put("n", new JsonNumber(1.5)).build().getInt("n"))
                .errorCode());
    }

    /** DTO fixture for generic codec verification. */
    public record TestDto(String name, int value) {
    }
}
