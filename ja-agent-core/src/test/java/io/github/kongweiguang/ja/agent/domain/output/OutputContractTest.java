/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.output;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.application.OutputContracts;
import io.github.kongweiguang.ja.agent.domain.governance.RunAccounting;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.RunKey;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Verifies structured-output contract validation, canonical fingerprinting, and result invariants.
 *
 * @author kongweiguang
 */
class OutputContractTest {
    /** Verifies factory defaults and immutable wither helpers. */
    @Test
    void factoryAppliesDefaultsAndWithersPreserveContractShape() {
        OutputContract<JsonObject> contract = OutputContracts.json("order.v1", objectSchema());

        assertEquals("order.v1", contract.id());
        assertEquals(JsonObject.class, contract.resultType());
        assertEquals(OutputStrategyMode.AUTO, contract.strategy());
        assertEquals(2, contract.maxCorrectionAttempts());
        assertEquals(2, OutputContracts.DEFAULT_MAX_CORRECTION_ATTEMPTS);
        assertEquals(OutputStrategyMode.AUTO, OutputContracts.DEFAULT_STRATEGY);

        OutputContract<JsonObject> nativeContract = contract.withStrategy(
                OutputStrategyMode.NATIVE_JSON_SCHEMA);
        assertEquals(OutputStrategyMode.NATIVE_JSON_SCHEMA, nativeContract.strategy());
        assertEquals(contract.fingerprint(), nativeContract.fingerprint());
        assertEquals(OutputStrategyMode.AUTO, contract.strategy());

        OutputContract<JsonObject> bounded = contract.withMaxCorrectionAttempts(5);
        assertEquals(5, bounded.maxCorrectionAttempts());
        assertEquals(contract.fingerprint(), bounded.fingerprint());
        assertEquals(2, contract.maxCorrectionAttempts());

        OutputContract<JsonObject> explicit = OutputContracts.json(
                "order.v1", objectSchema(), OutputStrategyMode.TOOL_FALLBACK, 0);
        assertEquals(OutputStrategyMode.TOOL_FALLBACK, explicit.strategy());
        assertEquals(0, explicit.maxCorrectionAttempts());
    }

    /** Verifies the stable identifier pattern accepts boundaries and rejects unsafe names. */
    @Test
    void validatesContractIdPattern() {
        assertEquals("a", OutputContracts.json("a", objectSchema()).id());
        String maxLength = "a".repeat(128);
        assertEquals(maxLength, OutputContracts.json(maxLength, objectSchema()).id());
        assertEquals("Order_Report-1.2", OutputContracts.json("Order_Report-1.2", objectSchema()).id());

        List<String> invalidIds = List.of(
                "",
                "   ",
                "bad id",
                "bad/id",
                "id@1",
                "订单",
                "a".repeat(129));
        for (String invalid : invalidIds) {
            JaException error = assertThrows(
                    JaException.class, () -> OutputContracts.json(invalid, objectSchema()));
            assertEquals(JaErrorCode.INVALID_ARGUMENT, error.errorCode());
        }
        assertThrows(JaException.class, () -> OutputContracts.json(null, objectSchema()));
    }

    /** Verifies result types reject primitives, arrays, void, and untyped Object. */
    @Test
    void validatesResultType() {
        assertThrows(JaException.class, () -> OutputContracts.of(
                "primitive", int.class, objectSchema()));
        assertThrows(JaException.class, () -> OutputContracts.of(
                "void", void.class, objectSchema()));
        assertThrows(JaException.class, () -> OutputContracts.of(
                "void_wrapper", Void.class, objectSchema()));
        assertThrows(JaException.class, () -> OutputContracts.of(
                "array", String[].class, objectSchema()));
        assertThrows(JaException.class, () -> OutputContracts.of(
                "object", Object.class, objectSchema()));
        assertThrows(JaException.class, () -> OutputContracts.of(
                "null", null, objectSchema()));

        OutputContract<String> stringContract = OutputContracts.of(
                "string_value", String.class, objectSchema());
        assertEquals(String.class, stringContract.resultType());
    }

    /** Verifies root schemas must be object-shaped and strategy/correction bounds are enforced. */
    @Test
    void validatesRootObjectSchemaAndPolicyBounds() {
        JsonObject stringSchema = JsonObject.builder().put("type", "string").build();
        JaException rootError = assertThrows(
                JaException.class, () -> OutputContracts.json("bad_root", stringSchema));
        assertEquals(JaErrorCode.INVALID_ARGUMENT, rootError.errorCode());

        assertThrows(JaException.class, () -> OutputContracts.json(
                "missing_type", JsonObject.builder().build()));
        assertThrows(JaException.class, () -> OutputContracts.json(
                "array_root", JsonObject.builder().put("type", "array").build()));
        assertThrows(JaException.class, () -> OutputContracts.json(
                "numeric_type", JsonObject.builder().put("type", 1).build()));
        assertThrows(JaException.class, () -> OutputContracts.json("null_schema", null));

        assertEquals(0, OutputContracts.json(
                "zero_attempts", objectSchema(), OutputStrategyMode.AUTO, 0).maxCorrectionAttempts());
        assertEquals(5, OutputContracts.json(
                "five_attempts", objectSchema(), OutputStrategyMode.AUTO, 5).maxCorrectionAttempts());

        JaException tooLow = assertThrows(JaException.class, () -> OutputContracts.json(
                "low_attempts", objectSchema(), OutputStrategyMode.AUTO, -1));
        assertEquals(JaErrorCode.INVALID_ARGUMENT, tooLow.errorCode());
        JaException tooHigh = assertThrows(JaException.class, () -> OutputContracts.json(
                "high_attempts", objectSchema(), OutputStrategyMode.AUTO, 6));
        assertEquals(JaErrorCode.INVALID_ARGUMENT, tooHigh.errorCode());

        OutputContract<JsonObject> contract = OutputContracts.json("wither_bounds", objectSchema());
        assertThrows(JaException.class, () -> contract.withMaxCorrectionAttempts(-1));
        assertThrows(JaException.class, () -> contract.withMaxCorrectionAttempts(6));
        assertThrows(JaException.class, () -> contract.withStrategy(null));
    }

    /** Verifies nested external references are rejected while local JSON pointers remain valid. */
    @Test
    void rejectsExternalRefsRecursivelyAndAllowsLocalPointers() {
        for (String external : List.of(
                "https://evil.example/schema.json",
                "http://evil.example/schema.json",
                "file:///etc/passwd",
                "other.json#/$defs/item",
                "#defs/item",
                "#")) {
            JaException error = assertThrows(
                    JaException.class,
                    () -> OutputContracts.json("nested_ref", schemaWithNestedRef(external)));
            assertEquals(JaErrorCode.INVALID_ARGUMENT, error.errorCode());
            assertTrue(error.getMessage().contains("$ref"));
        }

        JsonObject localRef = JsonObject.builder()
                .put("$ref", "#/$defs/item")
                .build();
        JsonObject localSchema = JsonObject.builder()
                .put("type", "object")
                .put("$defs", JsonObject.builder()
                        .put("item", JsonObject.builder().put("type", "string").build())
                        .build())
                .put("properties", JsonObject.builder().put("item", localRef).build())
                .build();
        OutputContract<JsonObject> accepted = OutputContracts.json("local_ref", localSchema);
        assertEquals("local_ref", accepted.id());

        JsonObject arrayRefSchema = JsonObject.builder()
                .put("type", "object")
                .put("allOf", JsonArray.of(JsonObject.builder()
                        .put("$ref", "https://evil.example/schema.json")
                        .build()))
                .build();
        assertThrows(JaException.class, () -> OutputContracts.json("array_ref", arrayRefSchema));

        JsonObject nonStringRefSchema = JsonObject.builder()
                .put("type", "object")
                .put("properties", JsonObject.builder()
                        .put("item", JsonObject.builder().put("$ref", 42).build())
                        .build())
                .build();
        assertThrows(JaException.class, () -> OutputContracts.json("bad_ref_type", nonStringRefSchema));
    }

    /** Verifies fingerprints are deterministic, key-order independent, and follow the documented digest. */
    @Test
    void fingerprintIsDeterministicCanonicalAndSensitiveToShape() throws Exception {
        JsonObject schemaA = JsonObject.builder()
                .put("type", "object")
                .put("title", "demo")
                .build();
        JsonObject schemaB = JsonObject.builder()
                .put("title", "demo")
                .put("type", "object")
                .build();
        OutputContract<JsonObject> first = OutputContracts.of("demo", JsonObject.class, schemaA);
        OutputContract<JsonObject> reordered = OutputContracts.of("demo", JsonObject.class, schemaB);

        String fingerprint = first.fingerprint();
        assertTrue(fingerprint.matches("[0-9a-f]{64}"));
        assertEquals(fingerprint, reordered.fingerprint());
        assertEquals(fingerprint, first.withStrategy(OutputStrategyMode.NATIVE_JSON_SCHEMA).fingerprint());
        assertEquals(fingerprint, first.withMaxCorrectionAttempts(4).fingerprint());

        String expectedMaterial = "demo|io.github.kongweiguang.ja.ai.domain.json.JsonObject|"
                + "{\"title\":\"demo\",\"type\":\"object\"}";
        String expected = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(expectedMaterial.getBytes(StandardCharsets.UTF_8)));
        assertEquals(expected, fingerprint);

        OutputContract<JsonObject> differentId = OutputContracts.of("demo2", JsonObject.class, schemaA);
        assertNotEquals(fingerprint, differentId.fingerprint());
        OutputContract<String> differentType = OutputContracts.of("demo", String.class, schemaA);
        assertNotEquals(fingerprint, differentType.fingerprint());
        JsonObject otherSchema = JsonObject.builder()
                .put("type", "object")
                .put("title", "other")
                .build();
        OutputContract<JsonObject> differentSchema = OutputContracts.of("demo", JsonObject.class, otherSchema);
        assertNotEquals(fingerprint, differentSchema.fingerprint());
    }

    /** Verifies canonical JSON handles nested sorted keys, escapes, arrays, and normalized numbers. */
    @Test
    void fingerprintCanonicalizesNestedJsonValues() {
        JsonObject nestedA = JsonObject.builder()
                .put("type", "object")
                .put("properties", JsonObject.builder()
                        .put("z", JsonObject.builder()
                                .put("type", "number")
                                .put("default", 1.0)
                                .build())
                        .put("a", JsonObject.builder()
                                .put("type", "string")
                                .put("enum", JsonArray.of(new JsonString("line\nbreak")))
                                .build())
                        .build())
                .build();
        JsonObject nestedB = JsonObject.builder()
                .put("properties", JsonObject.builder()
                        .put("a", JsonObject.builder()
                                .put("enum", JsonArray.of(new JsonString("line\nbreak")))
                                .put("type", "string")
                                .build())
                        .put("z", JsonObject.builder()
                                .put("default", 1)
                                .put("type", "number")
                                .build())
                        .build())
                .put("type", "object")
                .build();
        assertEquals(
                OutputContracts.of("canonical", JsonObject.class, nestedA).fingerprint(),
                OutputContracts.of("canonical", JsonObject.class, nestedB).fingerprint());
    }

    /** Verifies completed runs require a value and strategy while failed/cancelled runs forbid values. */
    @Test
    void structuredResultEnforcesTerminalStateInvariants() {
        StructuredResult<String> completed = new StructuredResult<>(
                agentResult(RunState.COMPLETED, null),
                "ok",
                2,
                OutputStrategyMode.TOOL_FALLBACK);
        assertEquals("ok", completed.requireValue());

        assertThrows(JaException.class, () -> new StructuredResult<>(
                agentResult(RunState.COMPLETED, null),
                null,
                0,
                OutputStrategyMode.NATIVE_JSON_SCHEMA));
        assertThrows(JaException.class, () -> new StructuredResult<>(
                agentResult(RunState.COMPLETED, null),
                "ok",
                0,
                null));
        assertThrows(JaException.class, () -> new StructuredResult<>(
                agentResult(RunState.COMPLETED, null),
                "ok",
                -1,
                OutputStrategyMode.AUTO));
        assertThrows(JaException.class, () -> new StructuredResult<>(
                null,
                "ok",
                0,
                OutputStrategyMode.AUTO));

        assertThrows(JaException.class, () -> new StructuredResult<>(
                agentResult(RunState.FAILED, null),
                "not-allowed",
                0,
                null));
        assertThrows(JaException.class, () -> new StructuredResult<>(
                agentResult(RunState.CANCELLED, null),
                "not-allowed",
                0,
                null));

        StructuredResult<String> failed = new StructuredResult<>(
                agentResult(RunState.FAILED, "boom"),
                null,
                2,
                OutputStrategyMode.NATIVE_JSON_SCHEMA);
        JaException failedError = assertThrows(JaException.class, failed::requireValue);
        assertEquals(JaErrorCode.OUTPUT_VALIDATION_FAILED, failedError.errorCode());
        assertTrue(failedError.getMessage().contains("boom"));

        StructuredResult<String> cancelled = new StructuredResult<>(
                agentResult(RunState.CANCELLED, "user cancelled"),
                null,
                1,
                null);
        JaException cancelledError = assertThrows(JaException.class, cancelled::requireValue);
        assertEquals(JaErrorCode.CANCELLED, cancelledError.errorCode());
        assertTrue(cancelledError.getMessage().contains("user cancelled"));

        StructuredResult<String> cancelledWithoutReason = new StructuredResult<>(
                agentResult(RunState.CANCELLED, null),
                null,
                1,
                null);
        assertEquals(
                JaErrorCode.CANCELLED,
                assertThrows(JaException.class, cancelledWithoutReason::requireValue).errorCode());
    }

    /** Verifies violations validate fields, remove control characters, and bound long messages. */
    @Test
    void outputViolationValidatesAndBoundsMessage() {
        OutputViolation violation = new OutputViolation("$.items[0]", "SCHEMA", "line1\nline2");
        assertEquals("$.items[0]", violation.path());
        assertEquals("SCHEMA", violation.code());
        assertFalse(violation.message().contains("\n"));
        assertTrue(violation.message().startsWith("line1"));

        OutputViolation bounded = new OutputViolation("$", "TOO_LONG", "a".repeat(1000));
        assertTrue(bounded.message().length() <= 512);
        assertFalse(bounded.message().isBlank());

        assertThrows(JaException.class, () -> new OutputViolation(null, "CODE", "message"));
        assertThrows(JaException.class, () -> new OutputViolation("$", " ", "message"));
        assertThrows(JaException.class, () -> new OutputViolation("$", "CODE", " "));
        assertThrows(JaException.class, () -> new OutputViolation("$", "CODE", null));
    }

    /** Verifies attempts defensively copy prior violations and reject invalid indexes. */
    @Test
    void outputAttemptCopiesViolationsAndValidatesIndex() {
        List<OutputViolation> violations = new ArrayList<>();
        violations.add(new OutputViolation("$.a", "REQUIRED", "missing"));
        OutputAttempt attempt = new OutputAttempt(1, true, violations);
        violations.add(new OutputViolation("$.b", "REQUIRED", "missing-too"));

        assertEquals(1, attempt.correctionIndex());
        assertTrue(attempt.finalOnly());
        assertEquals(1, attempt.previousViolations().size());
        assertEquals("$.a", attempt.previousViolations().getFirst().path());

        assertThrows(JaException.class, () -> new OutputAttempt(-1, false, List.of()));
        assertThrows(JaException.class, () -> new OutputAttempt(0, false, null));
    }

    /** Verifies candidate variants enforce non-empty violations, non-null content, and immutable copies. */
    @Test
    void outputCandidateValidatesVariants() {
        OutputCandidate.Json json = new OutputCandidate.Json("{\"ok\":true}");
        assertEquals("{\"ok\":true}", json.content());
        assertThrows(JaException.class, () -> new OutputCandidate.Json(null));

        List<OutputViolation> violations = new ArrayList<>();
        violations.add(new OutputViolation("$.x", "SCHEMA", "invalid"));
        OutputCandidate.Invalid invalid = new OutputCandidate.Invalid(violations);
        violations.clear();
        assertEquals(1, invalid.violations().size());

        assertThrows(JaException.class, () -> new OutputCandidate.Invalid(List.of()));
        assertThrows(JaException.class, () -> new OutputCandidate.Invalid(null));
        assertThrows(JaException.class, () -> new OutputCandidate.BusinessTools(null));

        assertEquals(
                List.of("AUTO", "NATIVE_JSON_SCHEMA", "TOOL_FALLBACK"),
                java.util.Arrays.stream(OutputStrategyMode.values()).map(Enum::name).toList());
    }

    /** Builds a minimal valid object-root schema. */
    private static JsonObject objectSchema() {
        return JsonObject.builder()
                .put("type", "object")
                .put("properties", JsonObject.builder()
                        .put("name", JsonObject.builder().put("type", "string").build())
                        .build())
                .build();
    }

    /** Builds an object schema containing a nested reference for recursion checks. */
    private static JsonObject schemaWithNestedRef(String ref) {
        JsonObject nested = JsonObject.builder()
                .put("type", "object")
                .put("properties", JsonObject.builder()
                        .put("item", JsonObject.builder()
                                .put("$ref", ref)
                                .build())
                        .build())
                .build();
        return JsonObject.builder()
                .put("type", "object")
                .put("properties", JsonObject.builder().put("child", nested).build())
                .build();
    }

    /** Creates a terminal AgentResult fixture for structured result invariant tests. */
    private static AgentResult<String> agentResult(RunState state, String errorMessage) {
        return new AgentResult<>(
                RunKey.of(SessionKey.of("session-1"), "run-1"),
                state,
                null,
                null,
                Usage.ZERO,
                RunAccounting.ZERO,
                1,
                Duration.ofMillis(1),
                null,
                errorMessage);
    }
}
