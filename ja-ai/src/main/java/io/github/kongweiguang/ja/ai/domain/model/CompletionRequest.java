/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.model;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable provider-neutral completion request with protocol extensions isolated in metadata maps.
 *
 * @author kongweiguang
 * @param model model reference
 * @param systemPrompt optional leading system prompt
 * @param messages conversation messages
 * @param tools available tool schemas
 * @param thinkingLevel requested reasoning effort
 * @param temperature optional sampling temperature
 * @param maxTokens optional output token bound
 * @param headers additional transport headers
 * @param metadata application metadata not automatically sent upstream
 */
public record CompletionRequest(
        ModelRef model,
        String systemPrompt,
        List<Message> messages,
        List<ToolDefinition> tools,
        ThinkingLevel thinkingLevel,
        Double temperature,
        Integer maxTokens,
        Map<String, String> headers,
        Map<String, Object> metadata) {
    /** Takes defensive snapshots and validates values whose invalidity is provider-independent. */
    public CompletionRequest {
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(messages, "messages");
        Objects.requireNonNull(tools, "tools");
        Objects.requireNonNull(thinkingLevel, "thinkingLevel");
        Objects.requireNonNull(headers, "headers");
        Objects.requireNonNull(metadata, "metadata");
        messages = List.copyOf(messages);
        tools = List.copyOf(tools);
        LinkedHashMap<String, String> headerCopy = new LinkedHashMap<>();
        headers.forEach((key, value) -> headerCopy.put(
                Objects.requireNonNull(key, "header name"),
                Objects.requireNonNull(value, "header value")));
        headers = Collections.unmodifiableMap(headerCopy);
        LinkedHashMap<String, Object> metadataCopy = new LinkedHashMap<>();
        metadata.forEach((key, value) -> metadataCopy.put(Objects.requireNonNull(key, "metadata name"), value));
        metadata = Collections.unmodifiableMap(metadataCopy);
        if (temperature != null && (!Double.isFinite(temperature) || temperature < 0)) {
            throw JaException.invalidArgument("temperature must be finite and non-negative");
        }
        if (maxTokens != null && maxTokens <= 0) {
            throw JaException.invalidArgument("maxTokens must be positive");
        }
    }

    /** Creates a request builder. */
    public static Builder builder() {
        return new Builder();
    }

    /** Creates a minimal one-user-message request. */
    public static CompletionRequest of(ModelRef model, String userText) {
        return builder().model(model).addMessage(UserMessage.text(userText)).build();
    }

    /**
     * Builder for completion requests.
     *
     * @author kongweiguang
     */
    public static final class Builder {
        private ModelRef model;
        private String systemPrompt;
        private final List<Message> messages = new ArrayList<>();
        private final List<ToolDefinition> tools = new ArrayList<>();
        private ThinkingLevel thinkingLevel = ThinkingLevel.OFF;
        private Double temperature;
        private Integer maxTokens;
        private final LinkedHashMap<String, String> headers = new LinkedHashMap<>();
        private final LinkedHashMap<String, Object> metadata = new LinkedHashMap<>();

        /** Sets the target model. */
        public Builder model(ModelRef value) {
            model = value;
            return this;
        }

        /** Sets the optional leading system prompt. */
        public Builder systemPrompt(String value) {
            systemPrompt = value;
            return this;
        }

        /** Replaces all conversation messages. */
        public Builder messages(List<? extends Message> values) {
            messages.clear();
            messages.addAll(values);
            return this;
        }

        /** Appends one conversation message. */
        public Builder addMessage(Message value) {
            messages.add(Objects.requireNonNull(value, "message"));
            return this;
        }

        /** Replaces all tool definitions. */
        public Builder tools(List<ToolDefinition> values) {
            tools.clear();
            tools.addAll(values);
            return this;
        }

        /** Appends one tool definition. */
        public Builder addTool(ToolDefinition value) {
            tools.add(Objects.requireNonNull(value, "tool"));
            return this;
        }

        /** Sets the requested reasoning effort. */
        public Builder thinkingLevel(ThinkingLevel value) {
            thinkingLevel = value;
            return this;
        }

        /** Sets an optional sampling temperature. */
        public Builder temperature(Double value) {
            temperature = value;
            return this;
        }

        /** Sets an optional output token bound. */
        public Builder maxTokens(Integer value) {
            maxTokens = value;
            return this;
        }

        /** Replaces all transport headers. */
        public Builder headers(Map<String, String> values) {
            headers.clear();
            headers.putAll(values);
            return this;
        }

        /** Adds or replaces a transport header. */
        public Builder header(String name, String value) {
            headers.put(name, value);
            return this;
        }

        /** Replaces all application metadata entries. */
        public Builder metadata(Map<String, Object> values) {
            metadata.clear();
            metadata.putAll(values);
            return this;
        }

        /** Adds application metadata which is not implicitly sent to a provider. */
        public Builder metadata(String name, Object value) {
            metadata.put(name, value);
            return this;
        }

        /** Validates and builds an immutable request. */
        public CompletionRequest build() {
            if (model == null) {
                throw JaException.invalidArgument("model is required");
            }
            return new CompletionRequest(
                    model,
                    systemPrompt,
                    messages,
                    tools,
                    thinkingLevel,
                    temperature,
                    maxTokens,
                    headers,
                    metadata);
        }
    }
}
