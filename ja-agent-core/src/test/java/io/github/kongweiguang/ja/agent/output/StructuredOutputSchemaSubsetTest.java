/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.output;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JsonArray;
import io.github.kongweiguang.ja.ai.json.JsonNumber;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.json.JsonString;
import io.github.kongweiguang.ja.ai.json.JsonValue;
import io.github.kongweiguang.ja.ai.model.AttachmentLimits;
import io.github.kongweiguang.ja.ai.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.model.MediaModality;
import io.github.kongweiguang.ja.ai.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.ToolChoice;
import io.github.kongweiguang.ja.ai.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.model.UserMessage;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Verifies strict provider schema subset rules and coordinator strategy selection/fallback behavior.
 *
 * @author kongweiguang
 */
class StructuredOutputSchemaSubsetTest {
    private final ProviderSchemaSubsetValidator subsetValidator =
            new ProviderSchemaSubsetValidator();
    private final StructuredOutputCoordinator coordinator = new StructuredOutputCoordinator();

    /** Verifies closed nested objects, arrays, enums, and local refs are accepted. */
    @Test
    void acceptsClosedNestedObjectsArraysEnumsAndLocalRefs() {
        JsonObject itemDefinition = closedWithRequired(
                JsonObject.builder()
                        .put("name", stringType())
                        .build(),
                JsonArray.of(new JsonString("name")));
        JsonObject schema = JsonObject.builder()
                .put("$schema", "https://json-schema.org/draft/2020-12/schema")
                .put("type", "object")
                .put("$defs", JsonObject.builder().put("item", itemDefinition).build())
                .put("properties", JsonObject.builder()
                        .put("child", closedWithRequired(
                                JsonObject.builder()
                                        .put("flag", JsonObject.builder().put("type", "boolean").build())
                                        .build(),
                                JsonArray.of(new JsonString("flag"))))
                        .put("items", JsonObject.builder()
                                .put("type", "array")
                                .put("items", JsonObject.builder()
                                        .put("$ref", "#/$defs/item")
                                        .build())
                                .build())
                        .put("status", JsonObject.builder()
                                .put("type", "string")
                                .put("enum", JsonArray.of(
                                        new JsonString("open"), new JsonString("closed")))
                                .build())
                        .put("direct", JsonObject.builder()
                                .put("$ref", "#/$defs/item")
                                .build())
                        .put("nullable", JsonObject.builder()
                                .put("type", JsonArray.of(
                                        new JsonString("string"), new JsonString("null")))
                                .build())
                        .build())
                .put("required", JsonArray.of(
                        new JsonString("child"),
                        new JsonString("items"),
                        new JsonString("status"),
                        new JsonString("direct"),
                        new JsonString("nullable")))
                .put("additionalProperties", false)
                .build();

        List<String> violations = subsetValidator.validate(schema);

        assertTrue(violations.isEmpty(), () -> "unexpected violations: " + violations);
        assertTrue(subsetValidator.isCompatible(schema));
    }

    /** Verifies closed object requirements apply to root and nested objects. */
    @Test
    void rejectsRootAndNestedClosedObjectViolations() {
        JsonObject missingAdditional = JsonObject.builder()
                .put("type", "object")
                .put("properties", JsonObject.builder().put("title", stringType()).build())
                .build();
        assertTrue(subsetValidator.validate(missingAdditional).stream()
                .anyMatch(message -> message.contains("$.additionalProperties")));

        JsonObject openRoot = JsonObject.builder()
                .put("type", "object")
                .put("properties", JsonObject.builder().put("title", stringType()).build())
                .put("additionalProperties", true)
                .build();
        assertFalse(subsetValidator.validate(openRoot).isEmpty());

        JsonObject nonObjectRoot = JsonObject.builder()
                .put("type", "string")
                .put("properties", JsonObject.builder().put("title", stringType()).build())
                .build();
        assertTrue(subsetValidator.validate(nonObjectRoot).stream()
                .anyMatch(message -> message.contains("root schema type must be object")));

        JsonObject missingProperties = JsonObject.builder()
                .put("type", "object")
                .put("additionalProperties", false)
                .build();
        assertTrue(subsetValidator.validate(missingProperties).stream()
                .anyMatch(message -> message.contains("$.properties: root schema must define properties")));

        JsonObject nestedOpen = closed(JsonObject.builder()
                .put("child", JsonObject.builder().put("type", "object").build())
                .build());
        List<String> nestedViolations = subsetValidator.validate(nestedOpen);
        assertTrue(nestedViolations.stream()
                .anyMatch(message -> message.contains("$.properties.child.additionalProperties")));
        assertTrue(nestedViolations.stream()
                .anyMatch(message -> message.contains("$.properties.child.properties")));

        JsonObject mapLikeChild = closed(JsonObject.builder()
                .put("child", JsonObject.builder()
                        .put("type", "object")
                        .put("properties", JsonObject.builder().build())
                        .put("additionalProperties", stringType())
                        .build())
                .build());
        assertTrue(subsetValidator.validate(mapLikeChild).stream()
                .anyMatch(message -> message.contains("$.properties.child.additionalProperties")));
    }

    /** Verifies unsupported draft keywords that strict providers reject are reported by name. */
    @Test
    void rejectsUnsupportedStrictKeywords() {
        List<String> keywords = List.of(
                "patternProperties",
                "unevaluatedProperties",
                "dependentSchemas",
                "propertyNames",
                "if",
                "not",
                "discriminator",
                "prefixItems");
        for (String keyword : keywords) {
            JsonObject.Builder builder = JsonObject.builder();
            closed(JsonObject.builder().put("title", stringType()).build())
                    .fields()
                    .forEach(builder::put);
            builder.put(keyword, JsonObject.builder().build());
            List<String> violations = subsetValidator.validate(builder.build());
            assertTrue(
                    violations.stream().anyMatch(message -> message.contains("." + keyword)),
                    "expected " + keyword + " violation, got " + violations);
        }
    }

    /** Verifies array items, required declarations, enum values, and type names are checked. */
    @Test
    void validatesArraysRequiredEnumsAndTypes() {
        JsonObject missingItems = closed(JsonObject.builder()
                .put("list", JsonObject.builder().put("type", "array").build())
                .build());
        assertTrue(subsetValidator.validate(missingItems).stream()
                .anyMatch(message -> message.contains("$.properties.list.items")));

        JsonObject tupleItems = closed(JsonObject.builder()
                .put("list", JsonObject.builder()
                        .put("type", "array")
                        .put("items", JsonArray.of(stringType()))
                        .build())
                .build());
        assertTrue(subsetValidator.validate(tupleItems).stream()
                .anyMatch(message -> message.contains("items must be a single schema object")));

        JsonObject badRequired = closedWithRequired(JsonObject.builder()
                .put("title", stringType())
                .build(), new JsonString("title"));
        assertTrue(subsetValidator.validate(badRequired).stream()
                .anyMatch(message -> message.contains(".required: must be an array")));

        JsonObject duplicateRequired = closedWithRequired(JsonObject.builder()
                .put("title", stringType())
                .build(), JsonArray.of(
                new JsonString("title"),
                new JsonString("title"),
                new JsonString("missing")));
        List<String> requiredViolations = subsetValidator.validate(duplicateRequired);
        assertTrue(requiredViolations.stream()
                .anyMatch(message -> message.contains("duplicate property name 'title'")));
        assertTrue(requiredViolations.stream()
                .anyMatch(message -> message.contains("required property 'missing'")));

        JsonObject emptyEnum = closed(JsonObject.builder()
                .put("status", JsonObject.builder()
                        .put("type", "string")
                        .put("enum", JsonArray.of())
                        .build())
                .build());
        assertTrue(subsetValidator.validate(emptyEnum).stream()
                .anyMatch(message -> message.contains(".enum: enum must be a non-empty array")));

        JsonObject complexEnum = closed(JsonObject.builder()
                .put("status", JsonObject.builder()
                        .put("type", "string")
                        .put("enum", JsonArray.of(JsonObject.builder().build()))
                        .build())
                .build());
        assertTrue(subsetValidator.validate(complexEnum).stream()
                .anyMatch(message -> message.contains("enum entries must be primitive values")));

        JsonObject unknownType = closed(JsonObject.builder()
                .put("date", JsonObject.builder().put("type", "date").build())
                .build());
        assertTrue(subsetValidator.validate(unknownType).stream()
                .anyMatch(message -> message.contains("unsupported JSON Schema type 'date'")));
    }

    /** Verifies external refs and missing local targets are incompatibilities while local refs pass. */
    @Test
    void rejectsExternalRefsAndMissingLocalTargets() {
        JsonObject externalRef = closed(JsonObject.builder()
                .put("item", JsonObject.builder()
                        .put("$ref", "https://evil.example/schema.json")
                        .build())
                .build());
        assertTrue(subsetValidator.validate(externalRef).stream()
                .anyMatch(message -> message.contains("external or non-local $ref")));

        JsonObject relativeRef = closed(JsonObject.builder()
                .put("item", JsonObject.builder()
                        .put("$ref", "other.json#/$defs/item")
                        .build())
                .build());
        assertTrue(subsetValidator.validate(relativeRef).stream()
                .anyMatch(message -> message.contains("external or non-local $ref")));

        JsonObject missingTarget = closed(JsonObject.builder()
                .put("item", JsonObject.builder()
                        .put("$ref", "#/$defs/missing")
                        .build())
                .build());
        assertTrue(subsetValidator.validate(missingTarget).stream()
                .anyMatch(message -> message.contains("local $ref target was not found")));

        JsonObject nonStringRef = closed(JsonObject.builder()
                .put("item", JsonObject.builder()
                        .put("$ref", new JsonNumber(42))
                        .build())
                .build());
        assertTrue(subsetValidator.validate(nonStringRef).stream()
                .anyMatch(message -> message.contains("$ref must be a string")));

        JsonObject localRef = JsonObject.builder()
                .put("type", "object")
                .put("$defs", JsonObject.builder()
                        .put("item", JsonObject.builder().put("type", "string").build())
                        .build())
                .put("properties", JsonObject.builder()
                        .put("item", JsonObject.builder()
                                .put("$ref", "#/$defs/item")
                                .build())
                        .build())
                .put("required", JsonArray.of(new JsonString("item")))
                .put("additionalProperties", false)
                .build();
        assertTrue(subsetValidator.validate(localRef).isEmpty());
    }

    /** Optional record fields fail strict required-completeness so AUTO selects TOOL_FALLBACK. */
    @Test
    void optionalRecordPropertyFallsBackInAutoAndRejectsExplicitNative() {
        OutputContract<IncidentReport> contract =
                OutputContracts.forRecord("incident", IncidentReport.class);
        List<String> violations = subsetValidator.validate(contract);
        assertFalse(violations.isEmpty());
        assertTrue(violations.stream().anyMatch(
                message -> message.contains(".required:") && message.contains("note")));

        ModelCapabilities nativeAndTools = ModelCapabilities.openAiOfficialDefaults();
        assertEquals(
                OutputStrategyMode.TOOL_FALLBACK,
                coordinator.selectStrategy(contract, nativeAndTools, false).mode());

        JaException rejected = assertThrows(
                JaException.class,
                () -> coordinator.selectStrategy(
                        contract.withStrategy(OutputStrategyMode.NATIVE_JSON_SCHEMA),
                        nativeAndTools,
                        false));
        assertEquals(JaErrorCode.INVALID_ARGUMENT, rejected.errorCode());
        assertTrue(rejected.getMessage().contains("note"));
    }

    /** Verifies generated strict contracts pass while map contracts fall back and explicit modes fail fast. */
    @Test
    void generatedContractsRespectSubsetAndCoordinatorSelection() {
        OutputContract<StructuredReport> generated =
                OutputContracts.forRecord("structured", StructuredReport.class);
        OutputContract<MapReport> mapContract =
                OutputContracts.forRecord("map-report", MapReport.class);

        assertTrue(subsetValidator.validate(generated).isEmpty());
        List<String> mapViolations = subsetValidator.validate(mapContract);
        assertFalse(mapViolations.isEmpty());
        assertTrue(mapViolations.stream().anyMatch(message -> message.contains("additionalProperties")));

        ModelCapabilities nativeAndTools = ModelCapabilities.openAiOfficialDefaults();
        ModelCapabilities toolsOnly = ModelCapabilities.builderDefaults();
        ModelCapabilities textOnly = ModelCapabilities.textOnly();
        ModelCapabilities nativeNoTools = new ModelCapabilities(
                false,
                true,
                true,
                false,
                Set.of(MediaModality.TEXT),
                Set.of(),
                AttachmentLimits.none());
        ModelCapabilities nativeWithoutToolCoexistence = new ModelCapabilities(
                true,
                true,
                false,
                true,
                Set.of(MediaModality.TEXT),
                Set.of(),
                AttachmentLimits.none());

        assertEquals(
                OutputStrategyMode.NATIVE_JSON_SCHEMA,
                coordinator.selectStrategy(generated, nativeAndTools, false).mode());
        assertEquals(
                OutputStrategyMode.NATIVE_JSON_SCHEMA,
                coordinator.select(generated, nativeAndTools, false).mode());
        assertEquals(
                OutputStrategyMode.TOOL_FALLBACK,
                coordinator.selectStrategy(mapContract, nativeAndTools, false).mode());
        assertEquals(
                OutputStrategyMode.TOOL_FALLBACK,
                coordinator.selectStrategy(generated, toolsOnly, false).mode());

        OutputContract<StructuredReport> explicitNative =
                generated.withStrategy(OutputStrategyMode.NATIVE_JSON_SCHEMA);
        JaException subsetError = assertThrows(
                JaException.class,
                () -> coordinator.selectStrategy(
                        mapContract.withStrategy(OutputStrategyMode.NATIVE_JSON_SCHEMA),
                        nativeAndTools,
                        false));
        assertEquals(JaErrorCode.INVALID_ARGUMENT, subsetError.errorCode());
        assertTrue(subsetError.getMessage().contains("strict native JSON Schema subset"));

        JaException unsupportedNative = assertThrows(
                JaException.class,
                () -> coordinator.selectStrategy(explicitNative, toolsOnly, false));
        assertEquals(JaErrorCode.INVALID_ARGUMENT, unsupportedNative.errorCode());
        assertTrue(unsupportedNative.getMessage().contains("Native JSON Schema"));

        JaException businessToolsConflict = assertThrows(
                JaException.class,
                () -> coordinator.selectStrategy(
                        explicitNative, nativeWithoutToolCoexistence, true));
        assertEquals(JaErrorCode.INVALID_ARGUMENT, businessToolsConflict.errorCode());
        assertTrue(businessToolsConflict.getMessage().contains("business tools"));

        JaException toolUnsupported = assertThrows(
                JaException.class,
                () -> coordinator.selectStrategy(
                        generated.withStrategy(OutputStrategyMode.TOOL_FALLBACK), textOnly, false));
        assertEquals(JaErrorCode.INVALID_ARGUMENT, toolUnsupported.errorCode());
        assertTrue(toolUnsupported.getMessage().contains("tool calling"));

        JaException noStrategy = assertThrows(
                JaException.class,
                () -> coordinator.selectStrategy(mapContract, nativeNoTools, false));
        assertEquals(JaErrorCode.CLIENT_ERROR, noStrategy.errorCode());
    }

    /** Verifies coordinator prepare routes native and fallback requests through the selected strategy. */
    @Test
    void coordinatorPrepareAppliesSelectedStrategy() {
        OutputContract<StructuredReport> generated =
                OutputContracts.forRecord("structured.report", StructuredReport.class);
        OutputContract<MapReport> mapContract =
                OutputContracts.forRecord("map.report", MapReport.class);
        ToolDefinition search = new ToolDefinition("search", "Search", closed(JsonObject.builder()
                .put("query", stringType())
                .build()));
        CompletionRequest request = CompletionRequest.builder()
                .model(ModelRef.mock("mock-model"))
                .addMessage(UserMessage.text("find report"))
                .tools(List.of(search))
                .build();
        ModelCapabilities nativeAndTools = ModelCapabilities.openAiOfficialDefaults();

        CompletionRequest nativePrepared = coordinator.prepare(
                request, generated, new OutputAttempt(0, false, List.of()), nativeAndTools);
        assertEquals("structured_report", nativePrepared.responseFormat().name());
        assertEquals(1, nativePrepared.tools().size());
        assertFalse(ToolFallbackStrategy.isSyntheticTool(
                nativePrepared.tools().getFirst().name()));

        CompletionRequest fallbackPrepared = coordinator.prepare(
                request, mapContract, new OutputAttempt(0, false, List.of()), nativeAndTools);
        assertNull(fallbackPrepared.responseFormat());
        assertEquals(2, fallbackPrepared.tools().size());
        ToolDefinition synthetic = fallbackPrepared.tools().get(1);
        assertEquals(ToolFallbackStrategy.STRUCTURED_OUTPUT_TOOL, synthetic.name());
        assertInstanceOf(ToolChoice.Auto.class, fallbackPrepared.toolChoice());
        assertEquals(1, request.tools().size());
    }

    /** Builds a closed object schema around the supplied properties. */
    private static JsonObject closed(JsonObject properties) {
        return JsonObject.builder()
                .put("type", "object")
                .put("properties", properties)
                .put("additionalProperties", false)
                .build();
    }

    /** Builds a closed object schema with an explicit required value fixture. */
    private static JsonObject closedWithRequired(JsonObject properties, JsonValue required) {
        return JsonObject.builder()
                .put("type", "object")
                .put("properties", properties)
                .put("required", required)
                .put("additionalProperties", false)
                .build();
    }

    /** Returns a minimal string type schema. */
    private static JsonObject stringType() {
        return JsonObject.builder().put("type", "string").build();
    }

    /** Priority enum used to exercise inline generated enums. */
    enum Priority {
        LOW,
        HIGH
    }

    /** Nested line record used by generated strict schema tests. */
    record Line(String sku, int quantity) {
    }

    /** Record whose generated schema should satisfy the strict native subset. */
    record StructuredReport(String title, List<Line> lines, Priority priority) {
    }

    /** Record containing a map whose open additional-properties schema must fall back. */
    record MapReport(Map<String, String> attributes) {
    }

    /** Record containing an optional property incompatible with strict all-required schemas. */
    record IncidentReport(String title, Optional<String> note) {
    }
}
