/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.tool.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.github.kongweiguang.ja.agent.tool.JaParam;
import io.github.kongweiguang.ja.agent.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JsonArray;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.json.JsonString;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Verifies structured-output schema generation and backward-compatible tool schema generation.
 *
 * @author kongweiguang
 */
class RecordOutputSchemaTest {
    private final JavaTypeSchemaGenerator generator = new JavaTypeSchemaGenerator();

    /** Verifies nested records, enums, collections, maps, Optional, dates, and numbers. */
    @Test
    void generatesStrictSchemaForNestedRecordsAndSupportedTypes() {
        JsonObject schema = generator.generateForStructuredOutput(Report.class);

        assertEquals("https://json-schema.org/draft/2020-12/schema", schema.getString("$schema"));
        assertEquals("object", schema.getString("type"));
        assertEquals(Boolean.FALSE, schema.getBoolean("additionalProperties"));
        assertEquals(List.of(
                "title",
                "priority",
                "address",
                "lines",
                "tags",
                "total",
                "revision",
                "createdAt",
                "dueDate",
                "updatedAt",
                "offsetAt",
                "zonedAt",
                "counts"), requiredNames(schema));
        assertFalse(requiredNames(schema).contains("note"));

        JsonObject properties = schema.getObject("properties");
        assertEquals("string", properties.getObject("title").getString("type"));

        JsonObject priority = properties.getObject("priority");
        assertEquals("string", priority.getString("type"));
        assertEquals(
                List.of("LOW", "MEDIUM", "HIGH"),
                stringValues(priority.getArray("enum")));

        JsonObject address = properties.getObject("address");
        assertEquals("object", address.getString("type"));
        assertEquals(Boolean.FALSE, address.getBoolean("additionalProperties"));
        assertTrue(address.getObject("properties").containsKey("postal_code"));
        assertFalse(address.getObject("properties").containsKey("postalCode"));
        assertEquals(List.of("city", "postal_code"), requiredNames(address));

        JsonObject lines = properties.getObject("lines");
        assertEquals("array", lines.getString("type"));
        JsonObject lineItem = lines.getObject("items");
        assertEquals("object", lineItem.getString("type"));
        assertEquals(Boolean.FALSE, lineItem.getBoolean("additionalProperties"));
        assertEquals("string", lineItem.getObject("properties").getObject("sku").getString("type"));
        assertEquals("integer", lineItem.getObject("properties").getObject("quantity").getString("type"));
        assertEquals("number", lineItem.getObject("properties").getObject("unitPrice").getString("type"));
        assertEquals(List.of("sku", "quantity", "unitPrice"), requiredNames(lineItem));

        JsonObject tags = properties.getObject("tags");
        assertEquals("array", tags.getString("type"));
        assertEquals(
                List.of("LOW", "MEDIUM", "HIGH"),
                stringValues(tags.getObject("items").getArray("enum")));

        assertEquals(List.of("string", "null"), stringValues(properties.getObject("note").getArray("type")));
        assertEquals("number", properties.getObject("total").getString("type"));
        assertEquals("integer", properties.getObject("revision").getString("type"));
        assertEquals("string", properties.getObject("createdAt").getString("type"));
        assertEquals("string", properties.getObject("dueDate").getString("type"));
        assertEquals("string", properties.getObject("updatedAt").getString("type"));
        assertEquals("string", properties.getObject("offsetAt").getString("type"));
        assertEquals("string", properties.getObject("zonedAt").getString("type"));

        JsonObject counts = properties.getObject("counts");
        assertEquals("object", counts.getString("type"));
        assertEquals("integer", counts.getObject("additionalProperties").getString("type"));
    }

    /** Verifies Optional components stay optional unless explicitly required by @JaParam. */
    @Test
    void optionalComponentsAreNotRequiredWithoutExplicitAnnotation() {
        JsonObject schema = generator.generateForStructuredOutput(OptionalRecord.class);
        assertEquals(List.of("name"), requiredNames(schema));
        assertEquals(
                List.of("string", "null"),
                stringValues(schema.getObject("properties").getObject("note").getArray("type")));

        JsonObject explicit = generator.generateForStructuredOutput(ExplicitOptionalRecord.class);
        assertEquals(List.of("note"), requiredNames(explicit));
    }

    /** Verifies @JsonProperty renames record components and POJO fields in properties and required. */
    @Test
    void respectsJsonPropertyNamesOnRecordsAndPojoFields() {
        JsonObject recordSchema = generator.generateForStructuredOutput(Address.class);
        assertTrue(recordSchema.getObject("properties").containsKey("postal_code"));
        assertFalse(recordSchema.getObject("properties").containsKey("postalCode"));
        assertEquals(List.of("city", "postal_code"), requiredNames(recordSchema));

        JsonObject pojoSchema = generator.generateForStructuredOutput(CustomerPojo.class);
        JsonObject properties = pojoSchema.getObject("properties");
        assertTrue(properties.containsKey("full_name"));
        assertTrue(properties.containsKey("age"));
        assertTrue(properties.containsKey("home_address"));
        assertFalse(properties.containsKey("fullName"));
        assertFalse(properties.containsKey("address"));
        assertEquals(List.of("full_name", "age", "home_address"), requiredNames(pojoSchema));

        JsonObject nestedAddress = properties.getObject("home_address");
        assertEquals("object", nestedAddress.getString("type"));
        assertEquals(Boolean.FALSE, nestedAddress.getBoolean("additionalProperties"));
        assertEquals(List.of("city", "postal_code"), requiredNames(nestedAddress));

        JsonObject emptyPojo = generator.generateForStructuredOutput(EmptyPojo.class);
        assertEquals("object", emptyPojo.getString("type"));
        assertEquals(Boolean.FALSE, emptyPojo.getBoolean("additionalProperties"));
        assertTrue(emptyPojo.getObject("properties").fields().isEmpty());
    }

    /** Verifies map values use nested schemas and collections of nested records remain closed. */
    @Test
    void mapsAndCollectionsNestClosedObjectSchemas() {
        JsonObject schema = generator.generateForStructuredOutput(MapHolder.class);
        JsonObject byKey = schema.getObject("properties").getObject("byKey");
        assertEquals("object", byKey.getString("type"));
        JsonObject address = byKey.getObject("additionalProperties");
        assertEquals("object", address.getString("type"));
        assertEquals(Boolean.FALSE, address.getBoolean("additionalProperties"));
        assertEquals(List.of("city", "postal_code"), requiredNames(address));
    }

    /** Verifies cyclic record graphs fail deterministically rather than overflowing the stack. */
    @Test
    void rejectsCyclicRecordTypes() {
        for (Class<?> cyclic : List.of(
                CyclicRecord.class,
                CyclicListRecord.class,
                OptionalCycleRecord.class,
                MutualA.class)) {
            JaException error = assertThrows(
                    JaException.class,
                    () -> generator.generateForStructuredOutput(cyclic));
            assertEquals(JaErrorCode.INVALID_ARGUMENT, error.errorCode());
            assertTrue(error.getMessage().contains("Cyclic schema type is not supported"));
        }
    }

    /** Verifies cyclic POJO graphs are also rejected without StackOverflowError. */
    @Test
    void rejectsCyclicPojoTypes() {
        for (Class<?> cyclic : List.of(CyclicPojo.class, MutualPojoA.class)) {
            JaException error = assertThrows(
                    JaException.class,
                    () -> generator.generateForStructuredOutput(cyclic));
            assertEquals(JaErrorCode.INVALID_ARGUMENT, error.errorCode());
            assertTrue(error.getMessage().contains("Cyclic schema type is not supported"));
        }
    }

    /** Verifies structured-output generation rejects non-object roots. */
    @Test
    void rejectsNonObjectStructuredRoots() {
        for (Class<?> nonObject : List.of(String.class, int.class, List.class)) {
            JaException error = assertThrows(
                    JaException.class,
                    () -> generator.generateForStructuredOutput(nonObject));
            assertEquals(JaErrorCode.INVALID_ARGUMENT, error.errorCode());
            assertTrue(error.getMessage().contains("must be an object"));
        }
        assertThrows(JaException.class, () -> generator.generateForStructuredOutput(null));
    }

    /** Verifies existing tool method generation keeps runtime injection, descriptions, and required flags. */
    @Test
    void keepsExistingGenerateForMethodBehavior() throws Exception {
        Method method = ToolBean.class.getMethod(
                "sum",
                SumRequest.class,
                ToolCallContext.class,
                CancellationToken.class,
                ToolUpdateSink.class);
        JsonObject schema = generator.generateForMethod(method);

        assertEquals("https://json-schema.org/draft/2020-12/schema", schema.getString("$schema"));
        assertEquals("object", schema.getString("type"));
        assertEquals(Boolean.FALSE, schema.getBoolean("additionalProperties"));
        assertEquals(List.of("request"), requiredNames(schema));
        assertEquals(1, schema.getObject("properties").size());

        JsonObject request = schema.getObject("properties").getObject("request");
        assertEquals("object", request.getString("type"));
        assertEquals(Boolean.FALSE, request.getBoolean("additionalProperties"));
        assertEquals(List.of("left", "right"), requiredNames(request));
        assertEquals("integer", request.getObject("properties").getObject("left").getString("type"));
        assertEquals(
                "Left operand",
                request.getObject("properties").getObject("left").getString("description"));
        assertEquals(
                "Right operand",
                request.getObject("properties").getObject("right").getString("description"));
        assertEquals(
                "Optional note",
                request.getObject("properties").getObject("note").getString("description"));
        assertEquals("Sum request", request.getString("description"));

        JsonObject generatedType = generator.generateForType(SumRequest.class);
        assertEquals("object", generatedType.getString("type"));
        assertEquals(Boolean.FALSE, generatedType.getBoolean("additionalProperties"));
        assertEquals(List.of("left", "right"), requiredNames(generatedType));
        assertTrue(generatedType.getObject("properties").containsKey("note"));
        assertTrue(generator.isRuntimeInjected(ToolCallContext.class));
        assertTrue(generator.isRuntimeInjected(CancellationToken.class));
        assertTrue(generator.isRuntimeInjected(ToolUpdateSink.class));
        assertFalse(generator.isRuntimeInjected(SumRequest.class));
    }

    /** Extracts required names from an object schema, or an empty list when absent. */
    private static List<String> requiredNames(JsonObject schema) {
        JsonArray required = schema.getArray("required");
        return required == null ? List.of() : stringValues(required);
    }

    /** Converts a JSON string array into Java strings for assertions. */
    private static List<String> stringValues(JsonArray array) {
        return array.values().stream()
                .map(JsonString.class::cast)
                .map(JsonString::value)
                .toList();
    }

    /** Priority enum used to verify enum value generation. */
    enum Priority {
        LOW,
        MEDIUM,
        HIGH
    }

    /** Nested address record with a Jackson-renamed component. */
    record Address(String city, @JsonProperty("postal_code") String postalCode) {
    }

    /** Nested record used inside collections. */
    record OrderLine(String sku, int quantity, BigDecimal unitPrice) {
    }

    /** Record exercising every supported structured-output type family. */
    record Report(
            String title,
            Priority priority,
            Address address,
            List<OrderLine> lines,
            Set<Priority> tags,
            Optional<String> note,
            BigDecimal total,
            BigInteger revision,
            Instant createdAt,
            LocalDate dueDate,
            LocalDateTime updatedAt,
            OffsetDateTime offsetAt,
            ZonedDateTime zonedAt,
            Map<String, Integer> counts) {
    }

    /** Record with an optional component that has no @JaParam annotation. */
    record OptionalRecord(String name, Optional<String> note) {
    }

    /** Record with an explicitly required Optional component. */
    record ExplicitOptionalRecord(@JaParam(required = true) Optional<String> note) {
    }

    /** POJO with private fields and Jackson property renames. */
    static final class CustomerPojo {
        @JsonProperty("full_name")
        private String fullName;
        private int age;
        @JsonProperty("home_address")
        private Address address;
    }

    /** POJO with no fields closes to an empty object schema. */
    static final class EmptyPojo {
    }

    /** Record holding a map of nested records. */
    record MapHolder(Map<String, Address> byKey) {
    }

    /** Directly self-referential record. */
    record CyclicRecord(CyclicRecord next) {
    }

    /** Record cycling through a generic collection. */
    record CyclicListRecord(List<CyclicListRecord> children) {
    }

    /** Record cycling through an Optional container. */
    record OptionalCycleRecord(Optional<OptionalCycleRecord> next) {
    }

    /** First half of a mutual record cycle. */
    record MutualA(MutualB b) {
    }

    /** Second half of a mutual record cycle. */
    record MutualB(MutualA a) {
    }

    /** Directly self-referential POJO. */
    static final class CyclicPojo {
        private CyclicPojo next;
    }

    /** First half of a mutual POJO cycle. */
    static final class MutualPojoA {
        private MutualPojoB b;
    }

    /** Second half of a mutual POJO cycle. */
    static final class MutualPojoB {
        private MutualPojoA a;
    }

    /** Record parameter fixture asserting backward compatibility of tool schema generation. */
    record SumRequest(
            @JaParam(description = "Left operand") int left,
            @JaParam(description = "Right operand") int right,
            @JaParam(description = "Optional note", required = false) String note) {
    }

    /** Bean whose method has runtime-injected parameters. */
    public static final class ToolBean {
        /** Test tool method with runtime-injected arguments that must be omitted from the schema. */
        public String sum(
                @JaParam(description = "Sum request") SumRequest request,
                ToolCallContext context,
                CancellationToken cancellation,
                ToolUpdateSink updates) {
            return Integer.toString(request.left() + request.right());
        }
    }
}
