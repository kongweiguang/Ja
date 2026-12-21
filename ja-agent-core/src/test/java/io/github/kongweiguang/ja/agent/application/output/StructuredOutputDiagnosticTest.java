/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application.output;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.application.OutputContracts;
import io.github.kongweiguang.ja.agent.domain.output.OutputContract;
import io.github.kongweiguang.ja.agent.domain.output.OutputStrategyMode;
import io.github.kongweiguang.ja.agent.domain.output.OutputViolation;
import io.github.kongweiguang.ja.agent.infrastructure.output.JacksonStructuredOutputDecoder;
import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.model.ModelCapabilities;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Verifies bounded correction diagnostics, secret redaction, and native-fallback eligibility.
 *
 * @author kongweiguang
 */
class StructuredOutputDiagnosticTest {
    private final JacksonStructuredOutputDecoder decoder = new JacksonStructuredOutputDecoder();
    private final StructuredOutputCoordinator coordinator = new StructuredOutputCoordinator();
    private final OutputContract<JsonObject> schemaContract =
            OutputContracts.json("report", strictSchema());

    /** Verifies correction payload shape and the eight-violation cap. */
    @Test
    void formatsCorrectionPromptWithCappedViolations() {
        List<OutputViolation> violations = new ArrayList<>();
        for (int index = 0; index < 12; index++) {
            violations.add(new OutputViolation(
                    "/p" + index, "required", "Required property is missing."));
        }

        String prompt = StructuredOutputDiagnostics.formatCorrectionPrompt(violations);
        JsonObject parsed = decoder.parseStrictObject(prompt);
        assertEquals("OUTPUT_SCHEMA_VIOLATION", parsed.getString("error"));
        JsonArray entries = parsed.getArray("violations");
        assertEquals(8, entries.size());
        JsonObject first = (JsonObject) entries.get(0);
        assertEquals("/p0", first.getString("path"));
        assertEquals("required", first.getString("code"));
        assertEquals("Required property is missing.", first.getString("message"));
        JsonObject last = (JsonObject) entries.get(7);
        assertEquals("/p7", last.getString("path"));

        assertEquals(prompt, coordinator.formatCorrectionPrompt(violations));
        JsonObject emptyPrompt = decoder.parseStrictObject(
                StructuredOutputDiagnostics.formatCorrectionPrompt(null));
        assertEquals(0, emptyPrompt.getArray("violations").size());
        assertEquals("OUTPUT_SCHEMA_VIOLATION", emptyPrompt.getString("error"));
    }

    /** Verifies secrets are redacted before truncation and every diagnostic message stays bounded. */
    @Test
    void sanitizeViolationsRedactsSecretsAndBoundsMessages() {
        String longMessage = "x".repeat(1000);
        List<OutputViolation> violations = List.of(
                new OutputViolation(
                        "/headers", "pattern", "Authorization: Bearer sk-live-secret-1234567890"),
                new OutputViolation(
                        "/config", "pattern", "api_key=\"sk-proj-abcdef123456\""),
                new OutputViolation("/password", "pattern", "password=hunter2"),
                new OutputViolation("/long", "pattern", longMessage));

        List<OutputViolation> sanitized =
                StructuredOutputDiagnostics.sanitizeViolations(violations);
        assertEquals(4, sanitized.size());
        for (OutputViolation violation : sanitized) {
            assertTrue(violation.message().length() <= 256);
            assertFalse(violation.message().contains("sk-live-secret"));
            assertFalse(violation.message().contains("sk-proj-abcdef"));
            assertFalse(violation.message().contains("hunter2"));
        }
        assertTrue(sanitized.get(0).message().contains("[redacted]"));
        assertTrue(sanitized.get(1).message().contains("[redacted]"));
        assertTrue(sanitized.get(2).message().contains("[redacted]"));
        assertTrue(sanitized.get(3).message().endsWith("..."));

        String prompt = StructuredOutputDiagnostics.formatCorrectionPrompt(violations);
        assertFalse(prompt.contains("sk-live-secret-1234567890"));
        assertFalse(prompt.contains("sk-proj-abcdef123456"));
        assertFalse(prompt.contains("hunter2"));
        assertFalse(prompt.contains("x".repeat(300)));
        assertTrue(prompt.length() < 2500);

        JsonObject parsed = decoder.parseStrictObject(prompt);
        JsonArray entries = parsed.getArray("violations");
        for (int index = 0; index < entries.size(); index++) {
            JsonObject entry = (JsonObject) entries.get(index);
            assertTrue(entry.getString("message").length() <= 256);
        }
    }

    /** Verifies validator diagnostics never echo candidate values or stack traces into correction prompts. */
    @Test
    void validatorViolationsNeverLeakRawCandidateValues() {
        StructuredOutputValidator validator = new StructuredOutputValidator();
        String raw = "{\"title\":\"MODEL_SECRET_VALUE\",\"count\":\"not-an-int-SECRET\","
                + "\"extra\":\"sk-live-extra-secret\"}";

        ValidationOutcome<JsonObject> outcome = validator.validate(schemaContract, raw);
        String prompt = StructuredOutputDiagnostics.formatCorrectionPrompt(
                invalidOutcome(outcome).violations());

        assertFalse(prompt.contains("MODEL_SECRET_VALUE"));
        assertFalse(prompt.contains("not-an-int-SECRET"));
        assertFalse(prompt.contains("sk-live-extra-secret"));
        assertFalse(prompt.contains("Exception"));
        assertFalse(prompt.contains("\tat "));
        assertTrue(prompt.contains("OUTPUT_SCHEMA_VIOLATION"));
        assertTrue(prompt.contains("additional_properties"));
        assertTrue(prompt.contains("type"));
    }

    /** Verifies the fallback eligibility matrix over error codes, explicit modes, and tool capability. */
    @Test
    void fallbackEligibilityMatrixCoversErrorCodesAndCapabilities() {
        ModelCapabilities withTools = ModelCapabilities.builderDefaults();
        ModelCapabilities withoutTools = ModelCapabilities.textOnly();
        OutputContract<JsonObject> auto = schemaContract;
        OutputContract<JsonObject> nativeOnly =
                schemaContract.withStrategy(OutputStrategyMode.NATIVE_JSON_SCHEMA);
        OutputContract<JsonObject> toolOnly =
                schemaContract.withStrategy(OutputStrategyMode.TOOL_FALLBACK);

        JaException unsupportedFormat = JaException.unsupportedResponseFormat(
                "provider rejected response_format json_schema");
        assertTrue(coordinator.canFallbackFromNative(auto, withTools, unsupportedFormat));
        assertEquals(
                JaErrorCode.UNSUPPORTED_RESPONSE_FORMAT, unsupportedFormat.errorCode());

        // Generic client/protocol errors carry no affirmative evidence of format rejection and
        // must never trigger fallback, along with auth, rate-limit, network, and attachment errors.
        List<JaException> nonFallback = List.of(
                JaException.clientError("generic HTTP 400", 400),
                JaException.protocolError("malformed upstream payload"),
                JaException.unauthorized("bad key"),
                JaException.rateLimited("slow down", 429, Duration.ofSeconds(1)),
                JaException.networkTimeout("timed out", new RuntimeException("socket")),
                JaException.cancelled("cancelled"),
                JaException.runOutcomeUnknown("outcome unknown"),
                JaException.invalidAttachment("bad attachment"),
                JaException.unsupportedMedia("bad media"),
                JaException.outputValidationFailed("invalid output"),
                JaException.invalidArgument("bad argument"),
                JaException.providerError("refused", false, 400, null));
        for (JaException error : nonFallback) {
            assertFalse(
                    coordinator.canFallbackFromNative(auto, withTools, error),
                    "must not fall back for " + error.errorCode());
        }

        assertFalse(coordinator.canFallbackFromNative(auto, withoutTools, unsupportedFormat));
        assertFalse(coordinator.canFallbackFromNative(nativeOnly, withTools, unsupportedFormat));
        assertFalse(coordinator.canFallbackFromNative(toolOnly, withTools, unsupportedFormat));
        assertFalse(coordinator.canFallbackFromNative(null, withTools, unsupportedFormat));
        assertFalse(coordinator.canFallbackFromNative(auto, null, unsupportedFormat));
        assertFalse(coordinator.canFallbackFromNative(auto, withTools, null));
    }

    /** Casts an outcome to its generic invalid branch after asserting the branch at runtime. */
    @SuppressWarnings("unchecked")
    private static <T> ValidationOutcome.Invalid<T> invalidOutcome(ValidationOutcome<T> outcome) {
        return (ValidationOutcome.Invalid<T>) assertInstanceOf(
                ValidationOutcome.Invalid.class, outcome);
    }

    /** Returns a closed object schema used for diagnostics tests. */
    private static JsonObject strictSchema() {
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
}
