/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.spring.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.CompatibilityProfile;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.ModelApi;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.ResponseFormat;
import io.github.kongweiguang.ja.ai.domain.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.domain.model.ToolChoice;
import io.github.kongweiguang.ja.ai.domain.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.spring.properties.JaAgentProperties;
import java.net.URI;
import org.junit.jupiter.api.Test;

/**
 * Verifies the starter's sampling-default middleware preserves Phase 8 request extensions.
 *
 * @author kongweiguang
 */
class ModelRequestMiddlewareCopyTest {
    private static final ModelRef MODEL = new ModelRef(
            "mock",
            "test-model",
            ModelApi.MOCK,
            URI.create("http://localhost/mock"),
            "TEST_KEY",
            CompatibilityProfile.standard());

    /** Applies configured temperature and maxTokens without dropping structured request fields. */
    @Test
    void preservesResponseFormatAndToolChoiceWhenApplyingConfiguredDefaults() {
        JaAgentProperties.ModelProperties properties = new JaAgentProperties.ModelProperties();
        properties.setTemperature(0.2);
        properties.setMaxTokens(512);
        JsonObject schema = JsonObject.builder()
                .put("type", "object")
                .put("properties", JsonObject.empty())
                .build();
        ResponseFormat format = new ResponseFormat("incident_report", schema, true);
        CompletionRequest original = requestBuilder(0.9, 1000)
                .responseFormat(format)
                .toolChoice(ToolChoice.named("query_orders"))
                .build();

        CompletionRequest copied = new JaAgentAutoConfiguration.ModelRequestMiddleware(properties)
                .prepareRequest(null, original);

        assertThat(copied.temperature()).isEqualTo(0.2);
        assertThat(copied.maxTokens()).isEqualTo(512);
        assertThat(copied.responseFormat()).isEqualTo(format);
        assertThat(copied.toolChoice()).isEqualTo(new ToolChoice.Named("query_orders"));
        assertPreserved(original, copied);
    }

    /** Leaves request sampling and structured fields intact when no defaults are configured. */
    @Test
    void preservesAllRequestFieldsWhenSamplingDefaultsAreUnset() {
        JaAgentProperties.ModelProperties properties = new JaAgentProperties.ModelProperties();
        JsonObject schema = JsonObject.builder()
                .put("type", "object")
                .put("properties", JsonObject.empty())
                .build();
        ResponseFormat format = new ResponseFormat("summary", schema, false);
        CompletionRequest original = requestBuilder(0.7, 321)
                .responseFormat(format)
                .toolChoice(ToolChoice.required())
                .build();

        CompletionRequest copied = new JaAgentAutoConfiguration.ModelRequestMiddleware(properties)
                .prepareRequest(null, original);

        assertThat(copied.temperature()).isEqualTo(0.7);
        assertThat(copied.maxTokens()).isEqualTo(321);
        assertThat(copied.responseFormat()).isEqualTo(format);
        assertThat(copied.toolChoice()).isEqualTo(new ToolChoice.Required());
        assertPreserved(original, copied);
    }

    /** Asserts every copied request field matches the original immutable request. */
    private static void assertPreserved(CompletionRequest original, CompletionRequest copied) {
        assertThat(copied.model()).isEqualTo(original.model());
        assertThat(copied.systemPrompt()).isEqualTo(original.systemPrompt());
        assertThat(copied.messages()).isEqualTo(original.messages());
        assertThat(copied.tools()).isEqualTo(original.tools());
        assertThat(copied.thinkingLevel()).isEqualTo(original.thinkingLevel());
        assertThat(copied.headers()).isEqualTo(original.headers());
        assertThat(copied.metadata()).isEqualTo(original.metadata());
    }

    /** Builds a rich plain request builder whose fields must survive middleware reconstruction. */
    private static CompletionRequest.Builder requestBuilder(double temperature, int maxTokens) {
        return CompletionRequest.builder()
                .model(MODEL)
                .systemPrompt("system instructions")
                .addMessage(UserMessage.text("hello"))
                .addTool(new ToolDefinition(
                        "query_orders",
                        "Query orders",
                        JsonObject.builder().put("type", "object").build()))
                .thinkingLevel(ThinkingLevel.HIGH)
                .temperature(temperature)
                .maxTokens(maxTokens)
                .header("x-trace", "trace-1")
                .header("x-api-key", "must-stay-in-request-only")
                .metadata("tenant", "alpha");
    }
}
