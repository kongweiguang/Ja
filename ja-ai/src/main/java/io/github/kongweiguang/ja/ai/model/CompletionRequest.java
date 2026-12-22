/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.model;

import io.github.kongweiguang.ja.ai.error.JaException;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable provider-neutral completion request with protocol extensions isolated in metadata maps.
 *
 * <p>Stable {@code systemPrompt} prefixes are separated from nullable {@code dynamicContextPrompt}
 * suffixes so providers can cache stable instructions without invalidating prefixes on per-turn
 * volatile context. Callers that rebuild a request must use {@link Builder#from(CompletionRequest)}
 * rather than copying fields by hand.
 *
 * @author kongweiguang
 * @param model model reference
 * @param systemPrompt optional leading stable system prompt prefix
 * @param dynamicContextPrompt optional volatile suffix appended after {@code systemPrompt}
 * @param messages conversation messages
 * @param tools available tool schemas
 * @param thinkingLevel requested reasoning effort
 * @param temperature optional sampling temperature
 * @param maxTokens optional output token bound
 * @param headers additional transport headers
 * @param metadata application metadata not automatically sent upstream
 * @param responseFormat optional structured-output JSON Schema format
 * @param toolChoice tool selection mode, defaulting to {@link ToolChoice.Auto}
 * @param cachePolicy prompt caching policy, defaulting to {@link PromptCachePolicy#off()}
 */
public record CompletionRequest(
        ModelRef model,
        String systemPrompt,
        String dynamicContextPrompt,
        List<Message> messages,
        List<ToolDefinition> tools,
        ThinkingLevel thinkingLevel,
        Double temperature,
        Integer maxTokens,
        Map<String, String> headers,
        Map<String, Object> metadata,
        ResponseFormat responseFormat,
        ToolChoice toolChoice,
        PromptCachePolicy cachePolicy) {
    /** Metadata key carrying the optional absolute request deadline as an ISO-8601 instant string. */
    public static final String DEADLINE_METADATA_KEY = "ja.deadline";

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
        if (toolChoice == null) {
            toolChoice = ToolChoice.auto();
        }
        if (cachePolicy == null) {
            cachePolicy = PromptCachePolicy.off();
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
     * Parses the optional absolute deadline from {@link #DEADLINE_METADATA_KEY}.
     *
     * <p>Accepts {@link Instant}, ISO-8601 {@link String}, or finite epoch-millisecond {@link Number}
     * values so metadata survives serialization boundaries; returns {@code null} when absent or
     * unparseable rather than failing request inspection.
     *
     * @return parsed deadline instant, or {@code null} when absent or invalid
     */
    public Instant deadline() {
        Object raw = metadata.get(DEADLINE_METADATA_KEY);
        if (raw == null) {
            return null;
        }
        if (raw instanceof Instant instant) {
            return instant;
        }
        if (raw instanceof String text) {
            String trimmed = text.trim();
            if (trimmed.isEmpty()) {
                return null;
            }
            try {
                return Instant.parse(trimmed);
            } catch (DateTimeException ignored) {
                return null;
            }
        }
        if (raw instanceof Number number) {
            double value = number.doubleValue();
            if (!Double.isFinite(value)) {
                return null;
            }
            try {
                return Instant.ofEpochMilli(number.longValue());
            } catch (DateTimeException ignored) {
                return null;
            }
        }
        return null;
    }

    /**
     * Builder for completion requests.
     *
     * @author kongweiguang
     */
    public static final class Builder {
        private ModelRef model;
        private String systemPrompt;
        private String dynamicContextPrompt;
        private final List<Message> messages = new ArrayList<>();
        private final List<ToolDefinition> tools = new ArrayList<>();
        private ThinkingLevel thinkingLevel = ThinkingLevel.OFF;
        private Double temperature;
        private Integer maxTokens;
        private final LinkedHashMap<String, String> headers = new LinkedHashMap<>();
        private final LinkedHashMap<String, Object> metadata = new LinkedHashMap<>();
        private ResponseFormat responseFormat;
        private ToolChoice toolChoice = ToolChoice.auto();
        private PromptCachePolicy cachePolicy = PromptCachePolicy.off();

        /** Creates an empty builder. */
        public Builder() {
        }

        /**
         * Creates a builder populated with every field of an existing request.
         *
         * <p>Middleware and planners must use this factory so dynamic context, caching policy,
         * response format, and tool choice survive reconstruction unchanged.
         */
        public static Builder from(CompletionRequest request) {
            Objects.requireNonNull(request, "request");
            Builder builder = new Builder();
            builder.model(request.model());
            builder.systemPrompt(request.systemPrompt());
            builder.dynamicContextPrompt(request.dynamicContextPrompt());
            builder.messages(request.messages());
            builder.tools(request.tools());
            builder.thinkingLevel(request.thinkingLevel());
            builder.temperature(request.temperature());
            builder.maxTokens(request.maxTokens());
            builder.headers(request.headers());
            builder.metadata(request.metadata());
            builder.responseFormat(request.responseFormat());
            builder.toolChoice(request.toolChoice());
            builder.cachePolicy(request.cachePolicy());
            return builder;
        }

        /** Sets the target model. */
        public Builder model(ModelRef value) {
            model = value;
            return this;
        }

        /** Sets the optional leading stable system prompt prefix. */
        public Builder systemPrompt(String value) {
            systemPrompt = value;
            return this;
        }

        /** Sets the optional volatile suffix appended after the stable system prompt prefix. */
        public Builder dynamicContextPrompt(String value) {
            dynamicContextPrompt = value;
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

        /**
         * Stores or clears the optional absolute request deadline in {@link #DEADLINE_METADATA_KEY}.
         *
         * <p>Encoded as an ISO-8601 string so the metadata map remains JSON-serializable without
         * changing the canonical 13-argument record signature.
         *
         * @param deadline absolute deadline instant, or {@code null} to clear any existing deadline
         * @return this builder
         */
        public Builder deadline(Instant deadline) {
            if (deadline == null) {
                metadata.remove(DEADLINE_METADATA_KEY);
            } else {
                metadata.put(DEADLINE_METADATA_KEY, deadline.toString());
            }
            return this;
        }

        /** Sets the optional structured-output JSON Schema format; null selects plain text. */
        public Builder responseFormat(ResponseFormat value) {
            responseFormat = value;
            return this;
        }

        /** Sets the tool selection mode; null is normalized to automatic selection on build. */
        public Builder toolChoice(ToolChoice value) {
            toolChoice = value;
            return this;
        }

        /** Sets the prompt caching policy; null is normalized to {@link PromptCachePolicy#off()}. */
        public Builder cachePolicy(PromptCachePolicy value) {
            cachePolicy = value;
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
                    dynamicContextPrompt,
                    messages,
                    tools,
                    thinkingLevel,
                    temperature,
                    maxTokens,
                    headers,
                    metadata,
                    responseFormat,
                    toolChoice,
                    cachePolicy);
        }
    }
}
