/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application.output;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.application.OutputContracts;
import io.github.kongweiguang.ja.agent.domain.output.OutputAttempt;
import io.github.kongweiguang.ja.agent.domain.output.OutputCandidate;
import io.github.kongweiguang.ja.agent.domain.output.OutputContract;
import io.github.kongweiguang.ja.agent.domain.output.OutputStrategyMode;
import io.github.kongweiguang.ja.agent.domain.output.OutputViolation;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.AttachmentLimits;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.MediaModality;
import io.github.kongweiguang.ja.ai.domain.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.StopReason;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.ai.domain.model.ToolChoice;
import io.github.kongweiguang.ja.ai.domain.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Verifies native JSON Schema strategy capability checks, request preparation, and extraction.
 *
 * @author kongweiguang
 */
class NativeJsonSchemaStrategyTest {
    private final NativeJsonSchemaStrategy strategy = new NativeJsonSchemaStrategy();

    /** Verifies the declared mode and the capability matrix around business tools. */
    @Test
    void modeAndSupportsMatrix() {
        assertEquals(OutputStrategyMode.NATIVE_JSON_SCHEMA, strategy.mode());

        ModelCapabilities official = ModelCapabilities.openAiOfficialDefaults();
        assertTrue(strategy.supports(official, false));
        assertTrue(strategy.supports(official, true));

        ModelCapabilities nativeWithoutToolCoexistence = new ModelCapabilities(
                true,
                true,
                false,
                true,
                Set.of(MediaModality.TEXT),
                Set.of(),
                AttachmentLimits.none());
        assertTrue(strategy.supports(nativeWithoutToolCoexistence, false));
        assertFalse(strategy.supports(nativeWithoutToolCoexistence, true));

        ModelCapabilities noNative = ModelCapabilities.builderDefaults();
        assertFalse(strategy.supports(noNative, false));
        assertFalse(strategy.supports(noNative, true));
    }

    /** Verifies strict response format attachment, name sanitization, and immutability of the base request. */
    @Test
    void prepareAttachesStrictSanitizedResponseFormatAndPreservesRequest() {
        ToolDefinition search = new ToolDefinition("search", "Search orders", schemaWithTitle());
        CompletionRequest request = request(List.of(search));
        OutputContract<JsonObject> contract = OutputContracts.json("order.v1.report", schemaWithTitle());

        CompletionRequest prepared = strategy.prepare(
                request, contract, new OutputAttempt(0, false, List.of()));

        assertNotSame(request, prepared);
        assertNull(request.responseFormat());
        assertEquals("order_v1_report", prepared.responseFormat().name());
        assertTrue(prepared.responseFormat().strict());
        assertEquals(contract.schema(), prepared.responseFormat().schema());
        assertEquals(List.of(search), prepared.tools());
        assertEquals(ToolChoice.Auto.class, prepared.toolChoice().getClass());
        assertEquals(1, prepared.messages().size());
        assertEquals(1, request.messages().size());
        assertEquals(
                "original prompt",
                ((TextContent) ((UserMessage) prepared.messages().getFirst())
                        .content().getFirst()).text());
    }

    /** Verifies final-only preparation clears tools and appends only temporary bounded diagnostics. */
    @Test
    void finalOnlyClearsToolsAndAppendsBoundedCorrectionDiagnostics() {
        CompletionRequest request = request(List.of(
                new ToolDefinition("search", "Search orders", schemaWithTitle())));
        OutputContract<JsonObject> contract = OutputContracts.json("order.v1.report", schemaWithTitle());
        OutputViolation violation = new OutputViolation(
                "/title", "required", "Required property is missing.");
        OutputAttempt attempt = new OutputAttempt(1, true, List.of(violation));

        CompletionRequest prepared = strategy.prepare(request, contract, attempt);

        assertTrue(prepared.tools().isEmpty());
        assertInstanceOf(ToolChoice.None.class, prepared.toolChoice());
        assertEquals("order_v1_report", prepared.responseFormat().name());
        assertEquals(2, prepared.messages().size());
        UserMessage diagnostic = (UserMessage) prepared.messages().get(1);
        String diagnosticText = ((TextContent) diagnostic.content().getFirst()).text();
        assertTrue(diagnosticText.contains("\"error\":\"OUTPUT_SCHEMA_VIOLATION\""));
        assertTrue(diagnosticText.contains("\"path\":\"/title\""));
        assertTrue(diagnosticText.contains("\"code\":\"required\""));
        assertEquals(1, request.messages().size());
        assertEquals(1, request.tools().size());

        CompletionRequest noViolations = strategy.prepare(
                request, contract, new OutputAttempt(0, true, List.of()));
        assertTrue(noViolations.tools().isEmpty());
        assertInstanceOf(ToolChoice.None.class, noViolations.toolChoice());
        assertEquals(1, noViolations.messages().size());
    }

    /** Verifies extraction keeps business calls, exact JSON trimming without fence repair, and empty errors. */
    @Test
    void extractBusinessToolsExactJsonAndEmptyOutput() {
        OutputContract<JsonObject> contract = OutputContracts.json("order.v1.report", schemaWithTitle());
        ToolCall businessCall = ToolCall.of("call-1", "search", JsonObject.empty());
        AssistantMessage business = assistant(
                new TextContent("{\"title\":\"ignored\"}", null), businessCall);
        OutputCandidate businessCandidate = strategy.extract(business, contract);
        assertInstanceOf(OutputCandidate.BusinessTools.class, businessCandidate);

        AssistantMessage exactJson = assistant(new TextContent("  {\"title\":\"ok\"}  ", null));
        OutputCandidate.Json jsonCandidate =
                assertInstanceOf(OutputCandidate.Json.class, strategy.extract(exactJson, contract));
        assertEquals("{\"title\":\"ok\"}", jsonCandidate.content());

        AssistantMessage fenced = assistant(
                new TextContent("```json\n{\"title\":\"ok\"}\n```", null));
        OutputCandidate.Json fencedCandidate =
                assertInstanceOf(OutputCandidate.Json.class, strategy.extract(fenced, contract));
        assertEquals("```json\n{\"title\":\"ok\"}\n```", fencedCandidate.content());

        AssistantMessage splitText = assistant(
                new TextContent("{\"title\":", null), new TextContent("\"ok\"}", null));
        OutputCandidate.Json splitCandidate =
                assertInstanceOf(OutputCandidate.Json.class, strategy.extract(splitText, contract));
        assertEquals("{\"title\":\"ok\"}", splitCandidate.content());

        AssistantMessage blank = assistant(new TextContent("   \n\t ", null));
        OutputCandidate.Invalid invalid =
                assertInstanceOf(OutputCandidate.Invalid.class, strategy.extract(blank, contract));
        assertEquals("/", invalid.violations().getFirst().path());
        assertEquals("empty", invalid.violations().getFirst().code());
        assertEquals("Assistant returned empty structured output", invalid.violations().getFirst().message());
    }

    /** Verifies response-format name sanitization replaces dots, truncates, and keeps provider-safe chars. */
    @Test
    void sanitizeNameKeepsProviderSafeCharacters() {
        assertEquals("order_v1_report", NativeJsonSchemaStrategy.sanitizeName("order.v1.report"));
        assertEquals("safe_name-1", NativeJsonSchemaStrategy.sanitizeName("safe_name-1"));
        String sanitized = NativeJsonSchemaStrategy.sanitizeName("a.".repeat(80));
        assertEquals(64, sanitized.length());
        assertTrue(sanitized.matches("[a-zA-Z0-9_-]{1,64}"));
        assertEquals("output", NativeJsonSchemaStrategy.sanitizeName("   "));
    }

    /** Creates a base request with one user message and the supplied tools. */
    private static CompletionRequest request(List<ToolDefinition> tools) {
        return CompletionRequest.builder()
                .model(ModelRef.mock("mock-model"))
                .addMessage(UserMessage.text("original prompt"))
                .tools(tools)
                .build();
    }

    /** Creates a minimal assistant response fixture. */
    private static AssistantMessage assistant(
            io.github.kongweiguang.ja.ai.domain.model.ContentBlock... content) {
        return new AssistantMessage(
                List.of(content),
                "openai-completions",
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
                .put("required", io.github.kongweiguang.ja.ai.domain.json.JsonArray.of(
                        new io.github.kongweiguang.ja.ai.domain.json.JsonString("title")))
                .put("additionalProperties", false)
                .build();
    }
}
