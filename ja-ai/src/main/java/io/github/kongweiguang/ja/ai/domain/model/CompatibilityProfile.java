/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.model;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Describes OpenAI-compatible vendor differences without creating a provider enum or subclass per vendor.
 *
 * @author kongweiguang
 * @param useDeveloperRole whether system instructions use the developer role
 * @param supportsStreamUsage whether stream_options.include_usage is supported
 * @param supportsReasoningEffort whether reasoning_effort is supported
 * @param reasoningContentField upstream reasoning delta field, if any
 * @param extraHeaders additional deterministic request headers
 * @param extraBodyParams additional request body values, merged last
 */
public record CompatibilityProfile(
        boolean useDeveloperRole,
        boolean supportsStreamUsage,
        boolean supportsReasoningEffort,
        String reasoningContentField,
        Map<String, String> extraHeaders,
        Map<String, Object> extraBodyParams) {
    /** Defensively copies both extension maps while allowing null body values. */
    public CompatibilityProfile {
        Objects.requireNonNull(extraHeaders, "extraHeaders");
        Objects.requireNonNull(extraBodyParams, "extraBodyParams");
        LinkedHashMap<String, String> headers = new LinkedHashMap<>();
        extraHeaders.forEach((key, value) -> headers.put(
                Objects.requireNonNull(key, "header name"), Objects.requireNonNull(value, "header value")));
        extraHeaders = Collections.unmodifiableMap(headers);
        extraBodyParams = Collections.unmodifiableMap(new LinkedHashMap<>(extraBodyParams));
    }

    /** Creates a builder with conservative OpenAI-compatible defaults. */
    public static Builder builder() {
        return new Builder();
    }

    /** Returns the standard OpenAI preset. */
    public static CompatibilityProfile standard() {
        return builder()
                .supportsStreamUsage(true)
                .supportsReasoningEffort(true)
                .reasoningContentField("reasoning_content")
                .build();
    }

    /** Returns the DeepSeek preset with reasoning_content and no reasoning_effort assumption. */
    public static CompatibilityProfile deepSeek() {
        return builder()
                .supportsStreamUsage(true)
                .supportsReasoningEffort(false)
                .reasoningContentField("reasoning_content")
                .build();
    }

    /** Returns a conservative generic compatible-provider preset. */
    public static CompatibilityProfile openAiCompatible() {
        return builder()
                .supportsStreamUsage(false)
                .supportsReasoningEffort(false)
                .reasoningContentField("reasoning_content")
                .build();
    }

    /**
     * Mutable builder for a profile; built profiles are immutable snapshots.
     *
     * @author kongweiguang
     */
    public static final class Builder {
        private boolean useDeveloperRole;
        private boolean supportsStreamUsage = true;
        private boolean supportsReasoningEffort;
        private String reasoningContentField = "reasoning_content";
        private final LinkedHashMap<String, String> extraHeaders = new LinkedHashMap<>();
        private final LinkedHashMap<String, Object> extraBodyParams = new LinkedHashMap<>();

        /** Sets whether system messages use the developer role. */
        public Builder useDeveloperRole(boolean value) {
            useDeveloperRole = value;
            return this;
        }

        /** Sets whether streamed usage options are supported. */
        public Builder supportsStreamUsage(boolean value) {
            supportsStreamUsage = value;
            return this;
        }

        /** Sets whether reasoning effort can be sent. */
        public Builder supportsReasoningEffort(boolean value) {
            supportsReasoningEffort = value;
            return this;
        }

        /** Sets the vendor-specific reasoning delta field; null disables reasoning deltas. */
        public Builder reasoningContentField(String value) {
            reasoningContentField = value;
            return this;
        }

        /** Adds or replaces an extension header. */
        public Builder extraHeader(String name, String value) {
            extraHeaders.put(Objects.requireNonNull(name, "name"), Objects.requireNonNull(value, "value"));
            return this;
        }

        /** Adds or replaces an extension body value, merged after standard fields. */
        public Builder extraBodyParam(String name, Object value) {
            extraBodyParams.put(Objects.requireNonNull(name, "name"), value);
            return this;
        }

        /** Builds an immutable profile snapshot. */
        public CompatibilityProfile build() {
            return new CompatibilityProfile(
                    useDeveloperRole,
                    supportsStreamUsage,
                    supportsReasoningEffort,
                    reasoningContentField,
                    extraHeaders,
                    extraBodyParams);
        }
    }
}
