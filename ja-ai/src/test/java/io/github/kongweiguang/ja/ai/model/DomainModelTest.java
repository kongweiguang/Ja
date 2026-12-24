/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.spi.Credentials;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * BCDE tests for immutable request models, usage, helper methods, profiles, and credentials.
 *
 * @author kongweiguang
 */
class DomainModelTest {
    /** Verifies usage addition and assistant content convenience methods. */
    @Test
    void addsUsageAndExposesAssistantHelpers() {
        Usage total = new Usage(1, 2, 0, 0, 1, 3).plus(new Usage(3, 4, 1, 1, 0, 7));
        ToolCall call = ToolCall.of("call-1", "weather", JsonObject.empty());
        AssistantMessage message = new AssistantMessage(
                List.of(TextContent.of("Hel"), ThinkingContent.of("Think"), TextContent.of("lo"), call),
                ModelApi.MOCK,
                "mock",
                "model",
                null,
                total,
                StopReason.TOOL_USE,
                null,
                Instant.now(),
                Duration.ZERO);

        assertEquals(new Usage(4, 6, 1, 1, 1, 10), total);
        assertEquals("Hello", message.text());
        assertEquals("Think", message.thinking());
        assertEquals(List.of(call), message.toolCalls());
        assertTrue(message.hasToolCalls());
    }

    /** Verifies effective prompt-token helpers account for Anthropic's separate cache counters. */
    @Test
    void computesPromptTokensByCacheAccountingConvention() {
        Usage usage = new Usage(10, 5, 2, 3, 0, 15);
        assertEquals(10, usage.promptTokens(true));
        assertEquals(15, usage.promptTokens(false));
        assertEquals(10, usage.promptTokensForApi(ModelApi.OPENAI_COMPLETIONS));
        assertEquals(10, usage.promptTokensForApi(ModelApi.OPENAI_RESPONSES));
        assertEquals(15, usage.promptTokensForApi(ModelApi.ANTHROPIC_MESSAGES));
    }

    /** Verifies invalid tool calls cannot retain arguments which appear valid. */
    @Test
    void invalidToolCallAlwaysClearsArguments() {
        ToolCall call = new ToolCall(
                "call-1",
                "weather",
                JsonObject.builder().put("city", "Paris").build(),
                "bad json");

        assertTrue(call.hasArgumentsError());
        assertEquals(0, call.arguments().size());
    }

    /**
     * Verifies P1-05: blank tool-call identities are rejected at the domain boundary so
     * provider correlation never silently breaks.
     */
    @Test
    void rejectsBlankToolCallIdentities() {
        assertThrows(IllegalArgumentException.class,
                () -> ToolCall.of("", "weather", JsonObject.empty()));
        assertThrows(IllegalArgumentException.class,
                () -> ToolCall.of("   ", "weather", JsonObject.empty()));
        assertThrows(IllegalArgumentException.class,
                () -> ToolCall.of("call-1", "", JsonObject.empty()));
        assertThrows(IllegalArgumentException.class,
                () -> ToolCall.of("call-1", "  ", JsonObject.empty()));
        assertThrows(IllegalArgumentException.class,
                () -> ToolCall.invalid("", "weather", "bad json"));
        assertThrows(IllegalArgumentException.class,
                () -> ToolCall.invalid("call-1", "", "bad json"));
        assertThrows(NullPointerException.class,
                () -> ToolCall.of(null, "weather", JsonObject.empty()));
        assertThrows(NullPointerException.class,
                () -> ToolCall.of("call-1", null, JsonObject.empty()));
    }

    /** Verifies request snapshots and provider-independent argument boundaries. */
    @Test
    void completionRequestIsDefensiveAndValidated() {
        List<Message> messages = new ArrayList<>();
        messages.add(UserMessage.text("Hello"));
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("X-Test", "before");
        CompletionRequest request = CompletionRequest.builder()
                .model(ModelRef.mock("model"))
                .messages(messages)
                .headers(headers)
                .build();
        messages.clear();
        headers.put("X-Test", "after");

        assertEquals(1, request.messages().size());
        assertEquals("before", request.headers().get("X-Test"));
        assertEquals(JaErrorCode.INVALID_ARGUMENT, assertThrows(
                JaException.class,
                () -> CompletionRequest.builder().model(ModelRef.mock("model")).temperature(-1.0).build())
                .errorCode());
        assertEquals(JaErrorCode.INVALID_ARGUMENT, assertThrows(
                JaException.class,
                () -> CompletionRequest.builder().model(ModelRef.mock("model")).maxTokens(0).build())
                .errorCode());
        assertThrows(JaException.class, () -> CompletionRequest.builder().build());
    }

    /** Verifies model factories contain credential ids rather than secrets and append endpoints safely. */
    @Test
    void modelRefsAndCompatibilityProfilesAreExplicit() {
        ModelRef openAi = ModelRef.openAi("gpt-test");
        ModelRef compatible = ModelRef.openAi(
                "model", "http://localhost:8080/v1/", "credential-id");

        assertEquals("OPENAI_API_KEY", openAi.credentialId());
        assertFalse(openAi.toString().contains("secret"));
        assertEquals("openai", compatible.provider());
        assertEquals(URI.create("http://localhost:8080/v1/chat/completions"), compatible.endpoint());
        assertEquals("credential-id", compatible.credentialId());
        assertEquals(CompatibilityProfile.conservative(), compatible.compatibility());
        assertEquals(ModelCapabilities.conservative(), compatible.capabilities());
        assertFalse(CompatibilityProfile.conservative().supportsStreamUsage());
        assertFalse(CompatibilityProfile.conservative().supportsReasoningEffort());
        assertEquals("reasoning_content", CompatibilityProfile.conservative().reasoningContentField());
        assertTrue(CompatibilityProfile.standard().supportsStreamUsage());
    }

    /** Verifies null prompt-section removal markers survive defensive copying. */
    @Test
    void systemSectionsSupportRemovalMarkers() {
        Map<String, String> sections = new LinkedHashMap<>();
        sections.put("remove", null);
        sections.put("keep", "value");
        SystemMessage message = new SystemMessage("base", sections, Instant.now());
        sections.put("keep", "changed");

        assertTrue(message.sections().containsKey("remove"));
        assertNull(message.sections().get("remove"));
        assertEquals("value", message.sections().get("keep"));
        assertThrows(UnsupportedOperationException.class, () -> message.sections().put("x", "y"));
    }

    /** Verifies map, fixed, and composite credential resolution priority. */
    @Test
    void resolvesCredentialsThroughComposableFactories() {
        Credentials first = Credentials.ofMap(Map.of("id", "first"));
        Credentials second = Credentials.fixed("id", "second");
        Credentials composite = Credentials.composite(first, second);

        assertEquals(Optional.of("first"), composite.resolve("id"));
        assertEquals(Optional.of("second"), Credentials.composite(
                Credentials.ofMap(Map.of()), second).resolve("id"));
        assertEquals(Optional.empty(), first.resolve("missing"));
        assertEquals(Optional.empty(), Credentials.fixed("secret").resolve(null));
    }
}
