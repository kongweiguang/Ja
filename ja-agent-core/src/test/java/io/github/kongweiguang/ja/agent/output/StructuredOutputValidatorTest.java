/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.output;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.json.JsonArray;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.json.JsonString;
import io.github.kongweiguang.ja.ai.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.model.StopReason;
import io.github.kongweiguang.ja.ai.model.Usage;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Verifies the strict five-step structured-output validation pipeline and decoder hardening.
 *
 * @author kongweiguang
 */
class StructuredOutputValidatorTest {
    private final JacksonStructuredOutputDecoder decoder = new JacksonStructuredOutputDecoder();
    private final StructuredOutputValidator validator = new StructuredOutputValidator();

    /** Verifies a valid record is decoded and canonicalized with sorted keys and exact numbers. */
    @Test
    void validRecordIsDecodedAndCanonicalJsonIsDeterministic() {
        OutputContract<Report> contract = OutputContracts.of("report", Report.class, reportSchema());

        ValidationOutcome<Report> first = validator.validate(
                contract, "{\"title\":\"hello\",\"count\":3}");
        ValidationOutcome.Valid<Report> valid = valid(first);
        assertEquals(new Report("hello", 3), valid.value());
        assertEquals("{\"count\":3,\"title\":\"hello\"}", valid.canonicalJson());
        assertEquals("hello", valid.jsonObject().getString("title"));

        ValidationOutcome<Report> reordered = validator.validate(
                contract, "  {\"count\":3,\"title\":\"hello\"}  ");
        ValidationOutcome.Valid<Report> second = valid(reordered);
        assertEquals(valid.canonicalJson(), second.canonicalJson());
        assertEquals(valid.jsonObject(), second.jsonObject());
    }

    /** Verifies JsonObject contracts bypass DTO binding and return the parsed object directly. */
    @Test
    void jsonObjectContractReturnsParsedObjectAndCanonicalJson() {
        OutputContract<JsonObject> contract = OutputContracts.json("object", reportSchema());

        ValidationOutcome<JsonObject> outcome = validator.validate(
                contract, "{\"title\":\"hello\",\"count\":3}");

        ValidationOutcome.Valid<JsonObject> valid = valid(outcome);
        assertEquals("hello", valid.value().getString("title"));
        assertEquals(3, valid.value().getInt("count"));
        assertEquals("{\"count\":3,\"title\":\"hello\"}", valid.canonicalJson());
    }

    /** Verifies ISO-8601 Java time values decode through the configured time module. */
    @Test
    void decodesIsoTimeValues() {
        OutputContract<Timed> contract = OutputContracts.forRecord("timed", Timed.class);

        ValidationOutcome<Timed> outcome = validator.validate(
                contract,
                "{\"createdAt\":\"2026-01-02T03:04:05Z\",\"day\":\"2026-01-02\","
                        + "\"elapsed\":\"PT1H30M\"}");

        ValidationOutcome.Valid<Timed> valid = valid(outcome);
        assertEquals(new Timed(
                Instant.parse("2026-01-02T03:04:05Z"),
                LocalDate.of(2026, 1, 2),
                Duration.ofMinutes(90)), valid.value());
    }

    /** Verifies Optional fields decode absent, null, and populated values strictly. */
    @Test
    void decodesOptionalFieldsForAbsentNullAndPresentValues() {
        OutputContract<OptionalNote> contract =
                OutputContracts.forRecord("optional-note", OptionalNote.class);

        assertEquals(
                new OptionalNote("t1", Optional.empty()),
                valid(validator.validate(contract, "{\"title\":\"t1\"}")).value());
        assertEquals(
                new OptionalNote("t2", Optional.empty()),
                valid(validator.validate(contract, "{\"title\":\"t2\",\"note\":null}")).value());
        assertEquals(
                new OptionalNote("t3", Optional.of("details")),
                valid(validator.validate(contract, "{\"title\":\"t3\",\"note\":\"details\"}")).value());
    }

    /** Verifies duplicate keys are rejected before binding and raw candidate values are never echoed. */
    @Test
    void rejectsDuplicateKeysWithoutLeakingRawValues() {
        OutputContract<Report> contract = OutputContracts.of("report", Report.class, reportSchema());

        ValidationOutcome<Report> outcome = validator.validate(
                contract,
                "{\"title\":\"secret-one\",\"title\":\"secret-two\",\"count\":1}");

        OutputViolation violation = invalid(outcome).violations().getFirst();
        assertEquals("/", violation.path());
        assertEquals("duplicate_key", violation.code());
        assertFalse(violation.message().contains("secret-one"));
        assertFalse(violation.message().contains("secret-two"));
        assertTrue(violation.message().contains("Duplicate"));
    }

    /** Verifies trailing tokens and non-object roots fail strict parsing. */
    @Test
    void rejectsTrailingTokensAndNonObjectRoots() {
        OutputContract<Report> contract = OutputContracts.of("report", Report.class, reportSchema());

        ValidationOutcome<Report> trailing = validator.validate(
                contract, "{\"title\":\"ok\",\"count\":1} {\"title\":\"extra\",\"count\":2}");
        OutputViolation trailingViolation = invalid(trailing).violations().getFirst();
        assertEquals("trailing_tokens", trailingViolation.code());
        assertFalse(trailingViolation.message().contains("extra"));

        ValidationOutcome<Report> arrayRoot = validator.validate(contract, "[1,2,3]");
        OutputViolation rootViolation = invalid(arrayRoot).violations().getFirst();
        assertEquals("not_object", rootViolation.code());
        assertTrue(rootViolation.message().contains("root must be an object"));

        ValidationOutcome<Report> malformed = validator.validate(contract, "{not json");
        OutputViolation malformedViolation = invalid(malformed).violations().getFirst();
        assertEquals("invalid_json", malformedViolation.code());
        assertFalse(malformedViolation.message().contains("not json"));

        ValidationOutcome<Report> empty = validator.validate(contract, "   ");
        assertEquals("empty", invalid(empty).violations().getFirst().code());
    }

    /** Verifies schema-level and decoder-level unknown property rejection with safe diagnostics. */
    @Test
    void rejectsUnknownPropertiesAndEchoFreeMessages() {
        OutputContract<Report> contract = OutputContracts.of("report", Report.class, reportSchema());
        String raw = "{\"title\":\"ok\",\"count\":1,\"unexpected\":\"sk-raw-secret-value\"}";

        ValidationOutcome<Report> outcome = validator.validate(contract, raw);
        OutputViolation violation = invalid(outcome).violations().stream()
                .filter(item -> "additional_properties".equals(item.code()))
                .findFirst()
                .orElseThrow();
        assertEquals("/unexpected", violation.path());
        assertEquals("Additional property is not allowed.", violation.message());
        assertFalse(violation.message().contains("sk-raw-secret-value"));

        JsonObject parsed = decoder.parseStrictObject(raw);
        StructuredOutputParseException decodeError = assertThrows(
                StructuredOutputParseException.class,
                () -> decoder.decode(parsed, Report.class));
        assertEquals("unknown_property", decodeError.violationCode());
        assertTrue(decodeError.path().contains("unexpected"));
        assertFalse(decodeError.getMessage().contains("sk-raw-secret-value"));
    }

    /** Verifies string-to-integer coercion and null-for-primitive are rejected at both layers. */
    @Test
    void rejectsScalarCoercionAndNullForPrimitive() {
        OutputContract<Report> contract = OutputContracts.of("report", Report.class, reportSchema());

        ValidationOutcome<Report> coerced = validator.validate(
                contract, "{\"title\":\"ok\",\"count\":\"123\"}");
        OutputViolation schemaViolation = invalid(coerced).violations().getFirst();
        assertEquals("/count", schemaViolation.path());
        assertEquals("type", schemaViolation.code());
        assertEquals("Value must match the expected JSON type.", schemaViolation.message());
        assertFalse(schemaViolation.message().contains("123"));

        JsonObject coercedObject = decoder.parseStrictObject(
                "{\"title\":\"ok\",\"count\":\"123\"}");
        StructuredOutputParseException coercionError = assertThrows(
                StructuredOutputParseException.class,
                () -> decoder.decode(coercedObject, Report.class));
        assertEquals("type_mismatch", coercionError.violationCode());
        assertFalse(coercionError.getMessage().contains("123"));

        JsonObject floatObject = decoder.parseStrictObject("{\"title\":\"ok\",\"count\":1.5}");
        assertThrows(
                StructuredOutputParseException.class,
                () -> decoder.decode(floatObject, Report.class));

        JsonObject nullObject = decoder.parseStrictObject("{\"title\":\"ok\",\"count\":null}");
        StructuredOutputParseException nullError = assertThrows(
                StructuredOutputParseException.class,
                () -> decoder.decode(nullObject, Report.class));
        assertEquals("null_primitive", nullError.violationCode());
        assertTrue(nullError.getMessage().contains("Null is not allowed"));

        ValidationOutcome<Report> schemaNull = validator.validate(
                contract, "{\"title\":\"ok\",\"count\":null}");
        OutputViolation nullViolation = invalid(schemaNull).violations().getFirst();
        assertEquals("/count", nullViolation.path());
    }

    /** Verifies nesting and number length constraints reject oversized candidates safely. */
    @Test
    void rejectsExcessiveNestingAndOversizedNumbers() {
        OutputContract<Report> contract = OutputContracts.of("report", Report.class, reportSchema());
        String deep = "{\"a\":".repeat(70) + "1" + "}".repeat(70);
        OutputViolation deepViolation = invalid(validator.validate(contract, deep))
                .violations().getFirst();
        assertEquals("json_limit_exceeded", deepViolation.code());

        String hugeNumber = "{\"title\":\"ok\",\"count\":" + "1".repeat(260) + "}";
        OutputViolation numberViolation = invalid(validator.validate(contract, hugeNumber))
                .violations().getFirst();
        assertEquals("json_limit_exceeded", numberViolation.code());
        assertFalse(numberViolation.message().contains("111"));
    }

    /** Verifies schema violations are capped at eight and every message stays bounded. */
    @Test
    void capsSchemaViolationsAtEight() {
        OutputContract<JsonObject> contract = OutputContracts.json("many", manyRequiredSchema(12));

        ValidationOutcome<JsonObject> outcome = validator.validate(contract, "{}");

        ValidationOutcome.Invalid<JsonObject> invalid = invalid(outcome);
        assertEquals(8, invalid.violations().size());
        for (OutputViolation violation : invalid.violations()) {
            assertFalse(violation.message().isBlank());
            assertTrue(violation.message().length() <= 256);
            assertTrue(violation.path().startsWith("/"));
        }
    }

    /** Verifies candidate variants are handled, including invalid-candidate capping and business calls. */
    @Test
    void handlesOutputCandidateVariants() {
        OutputContract<Report> contract = OutputContracts.of("report", Report.class, reportSchema());
        ValidationOutcome<Report> validOutcome = validator.validate(
                contract, new OutputCandidate.Json("{\"title\":\"ok\",\"count\":2}"));
        assertEquals(new Report("ok", 2), valid(validOutcome).value());

        List<OutputViolation> violations = new ArrayList<>();
        for (int index = 0; index < 12; index++) {
            violations.add(new OutputViolation(
                    "/p" + index, "required", "Required property is missing."));
        }
        ValidationOutcome<Report> invalidCandidate = validator.validate(
                contract, new OutputCandidate.Invalid(violations));
        assertEquals(8, invalid(invalidCandidate).violations().size());

        AssistantMessage assistant = new AssistantMessage(
                List.of(),
                "mock",
                "mock",
                "mock-model",
                null,
                Usage.ZERO,
                StopReason.TOOL_USE,
                null,
                Instant.EPOCH,
                Duration.ZERO);
        ValidationOutcome<Report> businessCandidate = validator.validate(
                contract, new OutputCandidate.BusinessTools(assistant));
        assertEquals(
                "business_tools",
                invalid(businessCandidate).violations().getFirst().code());
    }

    /** Casts an outcome to its generic invalid branch after asserting the branch at runtime. */
    @SuppressWarnings("unchecked")
    private static <T> ValidationOutcome.Invalid<T> invalid(ValidationOutcome<T> outcome) {
        return (ValidationOutcome.Invalid<T>) assertInstanceOf(
                ValidationOutcome.Invalid.class, outcome);
    }

    /** Casts an outcome to its generic valid branch after asserting the branch at runtime. */
    @SuppressWarnings("unchecked")
    private static <T> ValidationOutcome.Valid<T> valid(ValidationOutcome<T> outcome) {
        return (ValidationOutcome.Valid<T>) assertInstanceOf(
                ValidationOutcome.Valid.class, outcome);
    }

    /** Returns the strict report schema used across validator tests. */
    private static JsonObject reportSchema() {
        return JsonObject.builder()
                .put("type", "object")
                .put("properties", JsonObject.builder()
                        .put("title", JsonObject.builder().put("type", "string").build())
                        .put("count", JsonObject.builder().put("type", "integer").build())
                        .build())
                .put("required", JsonArray.of(
                        new JsonString("title"), new JsonString("count")))
                .put("additionalProperties", false)
                .build();
    }

    /** Builds a closed object schema with the requested number of required string properties. */
    private static JsonObject manyRequiredSchema(int count) {
        JsonObject.Builder properties = JsonObject.builder();
        List<io.github.kongweiguang.ja.ai.json.JsonValue> required = new ArrayList<>();
        for (int index = 0; index < count; index++) {
            String name = "field" + index;
            properties.put(name, JsonObject.builder().put("type", "string").build());
            required.add(new JsonString(name));
        }
        return JsonObject.builder()
                .put("type", "object")
                .put("properties", properties.build())
                .put("required", JsonArray.of(required))
                .put("additionalProperties", false)
                .build();
    }

    /** Minimal record fixture for strict decoding tests. */
    record Report(String title, int count) {
    }

    /** Record fixture covering Java time binding through the configured time module. */
    record Timed(Instant createdAt, LocalDate day, Duration elapsed) {
    }

    /** Record fixture covering Optional binding across absent, null, and populated values. */
    record OptionalNote(String title, Optional<String> note) {
    }
}
