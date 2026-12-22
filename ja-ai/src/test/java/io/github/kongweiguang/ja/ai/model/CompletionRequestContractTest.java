/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Contract tests for ResponseFormat, ToolChoice, and the Phase 8 CompletionRequest fields that
 * middleware must preserve when rebuilding requests.
 *
 * @author kongweiguang
 */
class CompletionRequestContractTest {
    /** Verifies default structured-output, dynamic-context, and prompt-cache fields. */
    @Test
    void builderAndCanonicalConstructorDefaultOptionalFields() {
        CompletionRequest built = CompletionRequest.builder()
                .model(ModelRef.mock("model"))
                .addMessage(UserMessage.text("hello"))
                .build();
        assertNull(built.dynamicContextPrompt());
        assertNull(built.responseFormat());
        assertEquals(ToolChoice.auto(), built.toolChoice());
        assertInstanceOf(ToolChoice.Auto.class, built.toolChoice());
        assertEquals(PromptCachePolicy.off(), built.cachePolicy());

        CompletionRequest nullDefaults = CompletionRequest.builder()
                .model(ModelRef.mock("model"))
                .addMessage(UserMessage.text("hello"))
                .responseFormat(null)
                .toolChoice(null)
                .cachePolicy(null)
                .build();
        assertNull(nullDefaults.responseFormat());
        assertEquals(ToolChoice.auto(), nullDefaults.toolChoice());
        assertEquals(PromptCachePolicy.off(), nullDefaults.cachePolicy());

        ResponseFormat format = new ResponseFormat(
                "answer",
                JsonObject.builder().put("type", "object").build(),
                true);
        CompletionRequest canonical = new CompletionRequest(
                ModelRef.mock("model"),
                "stable",
                "dynamic",
                List.<Message>of(UserMessage.text("hello")),
                List.of(),
                ThinkingLevel.LOW,
                0.2,
                128,
                Map.of(),
                Map.of(),
                format,
                null,
                null);
        assertEquals("stable", canonical.systemPrompt());
        assertEquals("dynamic", canonical.dynamicContextPrompt());
        assertEquals(format, canonical.responseFormat());
        assertEquals(ToolChoice.auto(), canonical.toolChoice());
        assertEquals(PromptCachePolicy.off(), canonical.cachePolicy());
    }

    /** Verifies Builder.from copies all thirteen fields and keeps the rebuilt request independent. */
    @Test
    void builderFromCopiesAllThirteenFields() {
        ModelRef model = ModelRef.anthropic("claude-test")
                .withCapabilities(new ModelCapabilities(
                        true,
                        true,
                        false,
                        true,
                        java.util.Set.of(MediaModality.TEXT, MediaModality.IMAGE),
                        java.util.Set.of("image/png"),
                        AttachmentLimits.defaults()));
        ToolDefinition tool = new ToolDefinition(
                "weather",
                "Gets weather",
                JsonObject.builder().put("type", "object").build());
        ResponseFormat format = new ResponseFormat(
                "answer_v1",
                JsonObject.builder()
                        .put("type", "object")
                        .put("additionalProperties", false)
                        .build(),
                true);
        List<Message> messages = List.of(
                UserMessage.text("first"),
                UserMessage.text("second"));
        Map<String, String> headers = Map.of("X-Header", "value");
        Map<String, Object> metadata = Map.of("tenant", "demo", "count", 2);
        PromptCachePolicy cachePolicy = PromptCachePolicy.extended("tenant:demo:run-1", "1h");

        CompletionRequest original = CompletionRequest.builder()
                .model(model)
                .systemPrompt("Be precise")
                .dynamicContextPrompt("Current date: 2026-12-22")
                .messages(messages)
                .tools(List.of(tool))
                .thinkingLevel(ThinkingLevel.HIGH)
                .temperature(0.3)
                .maxTokens(512)
                .headers(headers)
                .metadata(metadata)
                .responseFormat(format)
                .toolChoice(ToolChoice.named("weather"))
                .cachePolicy(cachePolicy)
                .build();

        CompletionRequest copy = CompletionRequest.Builder.from(original).build();

        assertEquals(original, copy);
        assertEquals(original.model(), copy.model());
        assertEquals(original.systemPrompt(), copy.systemPrompt());
        assertEquals(original.dynamicContextPrompt(), copy.dynamicContextPrompt());
        assertEquals(original.messages(), copy.messages());
        assertEquals(original.tools(), copy.tools());
        assertEquals(original.thinkingLevel(), copy.thinkingLevel());
        assertEquals(original.temperature(), copy.temperature());
        assertEquals(original.maxTokens(), copy.maxTokens());
        assertEquals(original.headers(), copy.headers());
        assertEquals(original.metadata(), copy.metadata());
        assertEquals(original.responseFormat(), copy.responseFormat());
        assertEquals(original.toolChoice(), copy.toolChoice());
        assertEquals(original.cachePolicy(), copy.cachePolicy());
        assertEquals(ToolChoice.named("weather"), copy.toolChoice());

        CompletionRequest withNullFormat = CompletionRequest.builder()
                .model(ModelRef.mock("model"))
                .addMessage(UserMessage.text("hello"))
                .build();
        CompletionRequest nullFormatCopy = CompletionRequest.Builder.from(withNullFormat).build();
        assertNull(nullFormatCopy.dynamicContextPrompt());
        assertNull(nullFormatCopy.responseFormat());
        assertEquals(ToolChoice.auto(), nullFormatCopy.toolChoice());
        assertEquals(PromptCachePolicy.off(), nullFormatCopy.cachePolicy());
        assertEquals(withNullFormat, nullFormatCopy);

        CompletionRequest extended = CompletionRequest.Builder.from(original)
                .addMessage(UserMessage.text("third"))
                .build();
        assertEquals(3, extended.messages().size());
        assertEquals(2, original.messages().size());
    }

    /** Verifies ResponseFormat name and object-root schema validation boundaries. */
    @Test
    void responseFormatValidatesNameAndObjectSchema() {
        JsonObject objectSchema = JsonObject.builder()
                .put("type", "object")
                .put("properties", JsonObject.empty())
                .build();
        ResponseFormat format = new ResponseFormat("valid-name_1", objectSchema, true);
        assertEquals("valid-name_1", format.name());
        assertEquals(objectSchema, format.schema());
        assertTrue(format.strict());

        String sixtyFour = "a".repeat(64);
        assertEquals(64, new ResponseFormat(sixtyFour, objectSchema, false).name().length());

        List<String> invalidNames = List.of("", " ", "has space", "dot.name", "slash/name", "a".repeat(65));
        for (String name : invalidNames) {
            assertInvalidArgument(() -> new ResponseFormat(name, objectSchema, true));
        }
        assertInvalidArgument(() -> new ResponseFormat(null, objectSchema, true));
        assertInvalidArgument(() -> new ResponseFormat("valid", null, true));
        assertInvalidArgument(() -> new ResponseFormat(
                "valid", JsonObject.builder().put("properties", JsonObject.empty()).build(), true));
        assertInvalidArgument(() -> new ResponseFormat(
                "valid", JsonObject.builder().put("type", "array").build(), true));
        assertInvalidArgument(() -> new ResponseFormat(
                "valid", JsonObject.builder().put("type", 1).build(), true));
    }

    /** Verifies sealed ToolChoice helpers and the named tool non-blank invariant. */
    @Test
    void toolChoiceHelpersAndNamedValidation() {
        assertEquals(new ToolChoice.Auto(), ToolChoice.auto());
        assertEquals(new ToolChoice.None(), ToolChoice.none());
        assertEquals(new ToolChoice.Required(), ToolChoice.required());
        assertEquals(new ToolChoice.Named("weather"), ToolChoice.named("weather"));
        assertInstanceOf(ToolChoice.Named.class, ToolChoice.named("weather"));
        assertEquals("weather", ((ToolChoice.Named) ToolChoice.named("weather")).name());

        assertInvalidArgument(() -> ToolChoice.named(null));
        assertInvalidArgument(() -> ToolChoice.named(""));
        assertInvalidArgument(() -> ToolChoice.named("   "));
        assertInvalidArgument(() -> new ToolChoice.Named("\t"));
    }

    /** Verifies deadline metadata round-trips across Instant, ISO-8601 String, Number, and invalid inputs. */
    @Test
    void deadlineMetadataParsesSupportedFormsAndClearsOnNull() {
        Instant deadline = Instant.parse("2026-12-22T12:34:56.789Z");

        CompletionRequest absent = CompletionRequest.of(ModelRef.mock("model"), "hi");
        assertNull(absent.deadline());

        CompletionRequest fromBuilder = CompletionRequest.builder()
                .model(ModelRef.mock("model"))
                .addMessage(UserMessage.text("hi"))
                .deadline(deadline)
                .build();
        assertEquals(deadline.toString(), fromBuilder.metadata().get(CompletionRequest.DEADLINE_METADATA_KEY));
        assertEquals(deadline, fromBuilder.deadline());
        assertEquals(deadline, CompletionRequest.Builder.from(fromBuilder).build().deadline());

        CompletionRequest cleared = CompletionRequest.Builder.from(fromBuilder)
                .deadline(null)
                .build();
        assertNull(cleared.deadline());
        assertTrue(!cleared.metadata().containsKey(CompletionRequest.DEADLINE_METADATA_KEY));

        CompletionRequest fromInstant = CompletionRequest.builder()
                .model(ModelRef.mock("model"))
                .addMessage(UserMessage.text("hi"))
                .metadata(CompletionRequest.DEADLINE_METADATA_KEY, deadline)
                .build();
        assertEquals(deadline, fromInstant.deadline());

        CompletionRequest fromMillis = CompletionRequest.builder()
                .model(ModelRef.mock("model"))
                .addMessage(UserMessage.text("hi"))
                .metadata(CompletionRequest.DEADLINE_METADATA_KEY, deadline.toEpochMilli())
                .build();
        assertEquals(deadline, fromMillis.deadline());

        CompletionRequest unparseable = CompletionRequest.builder()
                .model(ModelRef.mock("model"))
                .addMessage(UserMessage.text("hi"))
                .metadata(CompletionRequest.DEADLINE_METADATA_KEY, "not-an-instant")
                .build();
        assertNull(unparseable.deadline());

        CompletionRequest blank = CompletionRequest.builder()
                .model(ModelRef.mock("model"))
                .addMessage(UserMessage.text("hi"))
                .metadata(CompletionRequest.DEADLINE_METADATA_KEY, "   ")
                .build();
        assertNull(blank.deadline());

        CompletionRequest nonFinite = CompletionRequest.builder()
                .model(ModelRef.mock("model"))
                .addMessage(UserMessage.text("hi"))
                .metadata(CompletionRequest.DEADLINE_METADATA_KEY, Double.NaN)
                .build();
        assertNull(nonFinite.deadline());
    }

    /** Asserts a validation failure uses the stable invalid-argument error category. */
    private static void assertInvalidArgument(org.junit.jupiter.api.function.Executable executable) {
        JaException error = assertThrows(JaException.class, executable);
        assertEquals(JaErrorCode.INVALID_ARGUMENT, error.errorCode());
    }
}
