/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application.output;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.application.OutputContracts;
import io.github.kongweiguang.ja.agent.domain.output.OutputAttempt;
import io.github.kongweiguang.ja.agent.domain.output.OutputCandidate;
import io.github.kongweiguang.ja.agent.domain.output.OutputContract;
import io.github.kongweiguang.ja.agent.domain.output.OutputStrategyMode;
import io.github.kongweiguang.ja.agent.domain.output.OutputViolation;
import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonNumber;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.AttachmentLimits;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.ContentBlock;
import io.github.kongweiguang.ja.ai.domain.model.MediaModality;
import io.github.kongweiguang.ja.ai.domain.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.ResponseFormat;
import io.github.kongweiguang.ja.ai.domain.model.StopReason;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.ai.domain.model.ToolChoice;
import io.github.kongweiguang.ja.ai.domain.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Verifies synthetic-tool fallback preparation, tool choice rules, and extraction behavior.
 *
 * @author kongweiguang
 */
class ToolFallbackStrategyTest {
    private final ToolFallbackStrategy strategy = new ToolFallbackStrategy();
    private final OutputContract<JsonObject> contract =
            OutputContracts.json("order.v1.report", schemaWithTitle());

    /** Verifies mode, tool capability support, and the reserved synthetic tool name helpers. */
    @Test
    void modeSupportsAndSyntheticNameHelpers() {
        assertEquals(OutputStrategyMode.TOOL_FALLBACK, strategy.mode());
        assertEquals("ja_submit_output", ToolFallbackStrategy.STRUCTURED_OUTPUT_TOOL);
        assertTrue(ToolFallbackStrategy.isSyntheticTool("ja_submit_output"));
        assertFalse(ToolFallbackStrategy.isSyntheticTool("search"));
        assertFalse(ToolFallbackStrategy.isSyntheticTool(null));

        ModelCapabilities withTools = ModelCapabilities.builderDefaults();
        assertTrue(strategy.supports(withTools, false));
        assertTrue(strategy.supports(withTools, true));
        assertFalse(strategy.supports(ModelCapabilities.textOnly(), false));
        assertFalse(strategy.supports(ModelCapabilities.textOnly(), true));
    }

    /** Verifies business tools stay first with the synthetic tool appended under automatic choice. */
    @Test
    void prepareWithBusinessToolsAppendsSyntheticAndUsesAuto() {
        ToolDefinition search = new ToolDefinition("search", "Search orders", schemaWithTitle());
        CompletionRequest request = CompletionRequest.builder()
                .model(ModelRef.mock("mock-model"))
                .addMessage(UserMessage.text("find latest order"))
                .tools(List.of(search))
                .responseFormat(new ResponseFormat("previous", schemaWithTitle(), true))
                .build();

        CompletionRequest prepared = strategy.prepare(
                request, contract, new OutputAttempt(0, false, List.of()));

        assertNotSame(request, prepared);
        assertNull(prepared.responseFormat());
        assertEquals(2, prepared.tools().size());
        assertEquals(search, prepared.tools().get(0));
        ToolDefinition synthetic = prepared.tools().get(1);
        assertEquals(ToolFallbackStrategy.STRUCTURED_OUTPUT_TOOL, synthetic.name());
        assertEquals(
                "Submit the final structured answer matching the required JSON Schema.",
                synthetic.description());
        assertEquals(contract.schema(), synthetic.parameters());
        assertInstanceOf(ToolChoice.Auto.class, prepared.toolChoice());
        assertEquals(1, prepared.messages().size());
        assertEquals(1, request.tools().size());
        assertEquals(1, request.messages().size());
    }

    /** Verifies an empty business tool set forces the synthetic tool and named or required choice. */
    @Test
    void prepareWithoutBusinessToolsForcesNamedSynthetic() {
        CompletionRequest request = CompletionRequest.builder()
                .model(ModelRef.mock("mock-model"))
                .addMessage(UserMessage.text("answer directly"))
                .build();
        OutputAttempt attempt = new OutputAttempt(0, false, List.of());

        CompletionRequest prepared = strategy.prepare(request, contract, attempt);
        assertEquals(1, prepared.tools().size());
        assertEquals(ToolFallbackStrategy.STRUCTURED_OUTPUT_TOOL, prepared.tools().getFirst().name());
        ToolChoice.Named named = assertInstanceOf(ToolChoice.Named.class, prepared.toolChoice());
        assertEquals(ToolFallbackStrategy.STRUCTURED_OUTPUT_TOOL, named.name());

        ModelCapabilities noNamedChoice = new ModelCapabilities(
                true,
                false,
                false,
                false,
                Set.of(MediaModality.TEXT),
                Set.of(),
                AttachmentLimits.none());
        CompletionRequest required = strategy.prepare(request, contract, attempt, noNamedChoice);
        assertInstanceOf(ToolChoice.Required.class, required.toolChoice());
    }

    /** Verifies final-only turns keep only the synthetic tool and append temporary correction diagnostics. */
    @Test
    void prepareFinalOnlyKeepsOnlySyntheticAndAppendsCorrection() {
        ToolDefinition search = new ToolDefinition("search", "Search orders", schemaWithTitle());
        CompletionRequest request = CompletionRequest.builder()
                .model(ModelRef.mock("mock-model"))
                .addMessage(UserMessage.text("find latest order"))
                .tools(List.of(search))
                .build();
        OutputViolation violation = new OutputViolation(
                "/title", "required", "Required property is missing.");
        OutputAttempt attempt = new OutputAttempt(1, true, List.of(violation));

        CompletionRequest prepared = strategy.prepare(request, contract, attempt);
        assertEquals(1, prepared.tools().size());
        assertEquals(ToolFallbackStrategy.STRUCTURED_OUTPUT_TOOL, prepared.tools().getFirst().name());
        assertEquals(
                ToolFallbackStrategy.STRUCTURED_OUTPUT_TOOL,
                assertInstanceOf(ToolChoice.Named.class, prepared.toolChoice()).name());
        assertEquals(2, prepared.messages().size());
        String diagnostic = ((TextContent) ((UserMessage) prepared.messages().get(1))
                .content().getFirst()).text();
        assertTrue(diagnostic.contains("\"error\":\"OUTPUT_SCHEMA_VIOLATION\""));
        assertTrue(diagnostic.contains("\"path\":\"/title\""));
        assertTrue(diagnostic.contains("\"code\":\"required\""));
        assertEquals(1, request.messages().size());
        assertEquals(1, request.tools().size());

        CompletionRequest noViolations = strategy.prepare(
                request, contract, new OutputAttempt(0, true, List.of()));
        assertEquals(1, noViolations.tools().size());
        assertEquals(1, noViolations.messages().size());
    }

    /** Verifies business tools using the reserved synthetic name are rejected before request construction. */
    @Test
    void prepareRejectsReservedBusinessToolName() {
        ToolDefinition reserved = new ToolDefinition(
                ToolFallbackStrategy.STRUCTURED_OUTPUT_TOOL, "conflict", schemaWithTitle());
        CompletionRequest request = CompletionRequest.builder()
                .model(ModelRef.mock("mock-model"))
                .addMessage(UserMessage.text("hello"))
                .tools(List.of(reserved))
                .build();

        JaException error = assertThrows(
                JaException.class,
                () -> strategy.prepare(request, contract, new OutputAttempt(0, false, List.of())));
        assertEquals(JaErrorCode.INVALID_ARGUMENT, error.errorCode());
        assertTrue(error.getMessage().contains(ToolFallbackStrategy.STRUCTURED_OUTPUT_TOOL));
    }

    /** Verifies business calls win over mixed batches while a lone submission becomes canonical JSON. */
    @Test
    void extractBusinessCallsCanonicalSubmissionAndViolations() {
        JsonObject unsorted = JsonObject.builder()
                .put("b", 1)
                .put("a", JsonObject.builder().put("d", 2).put("c", "x").build())
                .build();
        ToolCall businessCall = ToolCall.of("c1", "search", JsonObject.empty());
        ToolCall submission = ToolCall.of(
                "c2", ToolFallbackStrategy.STRUCTURED_OUTPUT_TOOL, unsorted);

        OutputCandidate mixed = strategy.extract(assistant(businessCall, submission), contract);
        assertInstanceOf(OutputCandidate.BusinessTools.class, mixed);

        OutputCandidate.Json json = assertInstanceOf(
                OutputCandidate.Json.class,
                strategy.extract(assistant(submission), contract));
        assertEquals("{\"a\":{\"c\":\"x\",\"d\":2},\"b\":1}", json.content());

        OutputCandidate.Invalid missing = assertInstanceOf(
                OutputCandidate.Invalid.class,
                strategy.extract(assistant(TextContent.of("{\"title\":\"ok\"}")), contract));
        assertEquals("missing_submission", missing.violations().getFirst().code());
        assertEquals(
                "Expected call to ja_submit_output tool",
                missing.violations().getFirst().message());

        OutputCandidate.Invalid multiple = assertInstanceOf(
                OutputCandidate.Invalid.class,
                strategy.extract(assistant(submission, submission), contract));
        assertEquals("multiple_submissions", multiple.violations().getFirst().code());
        assertEquals(
                "Multiple final output submissions in one turn",
                multiple.violations().getFirst().message());
    }

    /** Verifies malformed synthetic arguments produce a safe violation without echoing raw JSON. */
    @Test
    void extractMalformedSubmissionNeverEchoesArguments() {
        String rawLikeError = "{\"secret\":\"sk-live-raw-value\"}";
        ToolCall malformed = ToolCall.invalid(
                "c1", ToolFallbackStrategy.STRUCTURED_OUTPUT_TOOL, rawLikeError);

        OutputCandidate.Invalid invalid = assertInstanceOf(
                OutputCandidate.Invalid.class,
                strategy.extract(assistant(malformed), contract));
        OutputViolation violation = invalid.violations().getFirst();
        assertEquals("/", violation.path());
        assertEquals("invalid_arguments", violation.code());
        assertFalse(violation.message().contains("sk-live"));
        assertFalse(violation.message().contains("secret"));
        assertFalse(violation.message().contains("{"));
        assertTrue(violation.message().length() <= 256);
    }

    /**
     * Verifies duplicate-key and trailing-token parse failures surface as clean invalid_arguments
     * violations without crashing or leaking raw payloads, matching the strict raw-boundary parse.
     */
    @Test
    void extractDuplicateKeyAndTrailingTokenSubmissionsSurfaceStrictParseErrors() {
        ToolCall duplicateKeys = ToolCall.invalid(
                "c-dup",
                ToolFallbackStrategy.STRUCTURED_OUTPUT_TOOL,
                "Duplicate key 'title' at position 42");
        OutputCandidate.Invalid dupInvalid = assertInstanceOf(
                OutputCandidate.Invalid.class,
                strategy.extract(assistant(duplicateKeys), contract));
        OutputViolation dupViolation = dupInvalid.violations().getFirst();
        assertEquals("invalid_arguments", dupViolation.code());
        assertEquals("/", dupViolation.path());
        assertFalse(dupViolation.message().contains("Duplicate key"));
        assertTrue(dupViolation.message().length() <= 256);

        ToolCall trailingTokens = ToolCall.invalid(
                "c-trail",
                ToolFallbackStrategy.STRUCTURED_OUTPUT_TOOL,
                "Trailing tokens after JSON object at position 27");
        OutputCandidate.Invalid trailInvalid = assertInstanceOf(
                OutputCandidate.Invalid.class,
                strategy.extract(assistant(trailingTokens), contract));
        assertEquals(
                "invalid_arguments", trailInvalid.violations().getFirst().code());

        ToolCall malformedJson = ToolCall.invalid(
                "c-bad", ToolFallbackStrategy.STRUCTURED_OUTPUT_TOOL, "Unexpected character '{'");
        OutputCandidate.Invalid badInvalid = assertInstanceOf(
                OutputCandidate.Invalid.class,
                strategy.extract(assistant(malformedJson), contract));
        assertEquals(
                "invalid_arguments", badInvalid.violations().getFirst().code());
    }

    /**
     * Verifies canonical JSON serialization bounds BigDecimal expansion so hostile exponents like
     * 1e10000000 cannot force multi-gigabyte toPlainString() allocations.
     */
    @Test
    void canonicalJsonBoundsHugeExponentNumbers() {
        JsonObject hugeExponent = JsonObject.builder()
                .put("value", new JsonNumber(new BigDecimal("1e10000000")))
                .build();
        ToolCall submission = ToolCall.of(
                "c-huge", ToolFallbackStrategy.STRUCTURED_OUTPUT_TOOL, hugeExponent);

        OutputCandidate.Json json = assertInstanceOf(
                OutputCandidate.Json.class,
                strategy.extract(assistant(submission), contract));
        // The canonical form must stay compact (scientific notation) rather than expanding to
        // ten million digits; the exact representation depends on BigDecimal.toString().
        assertTrue(json.content().length() < 256, "huge exponent must not expand: " + json.content());
        assertTrue(json.content().contains("E+") || json.content().contains("e+"),
                "expected scientific notation for huge exponent");

        JsonObject hugeNegativeScale = JsonObject.builder()
                .put("value", new JsonNumber(new BigDecimal("1e-10000000")))
                .build();
        ToolCall tinySubmission = ToolCall.of(
                "c-tiny", ToolFallbackStrategy.STRUCTURED_OUTPUT_TOOL, hugeNegativeScale);
        OutputCandidate.Json tinyJson = assertInstanceOf(
                OutputCandidate.Json.class,
                strategy.extract(assistant(tinySubmission), contract));
        assertTrue(tinyJson.content().length() < 256,
                "huge negative scale must not expand: " + tinyJson.content());

        // Normal numbers within the safe budget still use plain decimal notation.
        JsonObject normal = JsonObject.builder()
                .put("value", new JsonNumber(new BigDecimal("123.456")))
                .build();
        ToolCall normalSubmission = ToolCall.of(
                "c-normal", ToolFallbackStrategy.STRUCTURED_OUTPUT_TOOL, normal);
        OutputCandidate.Json normalJson = assertInstanceOf(
                OutputCandidate.Json.class,
                strategy.extract(assistant(normalSubmission), contract));
        assertEquals("{\"value\":123.456}", normalJson.content());
    }

    /** Creates a minimal assistant response fixture. */
    private static AssistantMessage assistant(ContentBlock... content) {
        return new AssistantMessage(
                List.of(content),
                "mock",
                "mock",
                "mock-model",
                "response-1",
                Usage.ZERO,
                StopReason.STOP,
                null,
                Instant.EPOCH,
                Duration.ZERO);
    }

    /** Returns a minimal closed object schema with one string property. */
    private static JsonObject schemaWithTitle() {
        return JsonObject.builder()
                .put("type", "object")
                .put("properties", JsonObject.builder()
                        .put("title", JsonObject.builder().put("type", "string").build())
                        .build())
                .put("required", JsonArray.of(new JsonString("title")))
                .put("additionalProperties", false)
                .build();
    }
}
