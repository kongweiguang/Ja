/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.model;

import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JsonNumber;
import io.github.kongweiguang.ja.ai.json.JsonValue;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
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
    /** Defensively copies headers and canonicalizes body extensions while allowing null body values. */
    public CompatibilityProfile {
        Objects.requireNonNull(extraHeaders, "extraHeaders");
        Objects.requireNonNull(extraBodyParams, "extraBodyParams");
        LinkedHashMap<String, String> headers = new LinkedHashMap<>();
        extraHeaders.forEach((key, value) -> headers.put(
                Objects.requireNonNull(key, "header name"), Objects.requireNonNull(value, "header value")));
        extraHeaders = Collections.unmodifiableMap(headers);
        extraBodyParams = Collections.unmodifiableMap(canonicalizeMap(extraBodyParams));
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

    /** Returns the conservative generic custom-origin preset. */
    public static CompatibilityProfile conservative() {
        return builder()
                .supportsStreamUsage(false)
                .supportsReasoningEffort(false)
                .reasoningContentField("reasoning_content")
                .build();
    }

    /**
     * Renders profile diagnostics without exposing raw extension header or body values.
     */
    @Override
    public String toString() {
        LinkedHashMap<String, String> redactedHeaders = new LinkedHashMap<>();
        extraHeaders.keySet().forEach(name -> redactedHeaders.put(name, "<redacted>"));
        return "CompatibilityProfile[useDeveloperRole=" + useDeveloperRole
                + ", supportsStreamUsage=" + supportsStreamUsage
                + ", supportsReasoningEffort=" + supportsReasoningEffort
                + ", reasoningContentField=" + reasoningContentField
                + ", extraHeaders=" + redactedHeaders
                + ", extraBodyParams=" + extraBodyParams.keySet()
                + "]";
    }

    /** Copies a map into an insertion-ordered map with canonicalized nested values. */
    private static LinkedHashMap<String, Object> canonicalizeMap(Map<?, ?> source) {
        LinkedHashMap<String, Object> copy = new LinkedHashMap<>();
        source.forEach((key, value) -> copy.put(
                String.valueOf(Objects.requireNonNull(key, "extraBody key")),
                canonicalizeValue(value)));
        return copy;
    }

    /**
     * Canonicalizes JSON-compatible values so equivalent in-memory and decoded durable graphs
     * compare equal across {@code equals} and {@code hashCode}.
     */
    private static Object canonicalizeValue(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof JsonValue jsonValue) {
            return jsonValue.toJava();
        }
        if (value instanceof Map<?, ?> map) {
            return Collections.unmodifiableMap(canonicalizeMap(map));
        }
        if (value instanceof Collection<?> collection) {
            List<Object> copy = new ArrayList<>(collection.size());
            for (Object item : collection) {
                copy.add(canonicalizeValue(item));
            }
            return Collections.unmodifiableList(copy);
        }
        if (value instanceof Number number) {
            return canonicalizeNumber(number);
        }
        return value;
    }

    /** Normalizes finite numeric values to canonical {@link BigDecimal} instances. */
    private static BigDecimal canonicalizeNumber(Number number) {
        BigDecimal decimal;
        if (number instanceof BigDecimal bigDecimal) {
            decimal = bigDecimal;
        } else if (number instanceof BigInteger bigInteger) {
            decimal = new BigDecimal(bigInteger);
        } else if (number instanceof Integer
                || number instanceof Long
                || number instanceof Short
                || number instanceof Byte) {
            decimal = BigDecimal.valueOf(number.longValue());
        } else if (number instanceof Double doubleValue) {
            if (!Double.isFinite(doubleValue)) {
                throw JaException.invalidArgument("extraBodyParams numeric value must be finite");
            }
            decimal = BigDecimal.valueOf(doubleValue);
        } else if (number instanceof Float floatValue) {
            if (!Float.isFinite(floatValue)) {
                throw JaException.invalidArgument("extraBodyParams numeric value must be finite");
            }
            decimal = new BigDecimal(Float.toString(floatValue));
        } else {
            try {
                decimal = new BigDecimal(number.toString());
            } catch (NumberFormatException error) {
                throw JaException.invalidArgument("extraBodyParams numeric value must be finite");
            }
        }
        return (BigDecimal) JsonNumber.of(decimal).toJava();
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
