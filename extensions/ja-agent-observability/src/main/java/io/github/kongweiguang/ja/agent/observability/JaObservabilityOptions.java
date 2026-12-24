/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.observability;

import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Configuration for the optional Ja observability integration.
 *
 * <p>All allowlists are defensively copied, trimmed, lowercased, and immutable so the options
 * instance can be safely shared between virtual threads and runtime generations.
 *
 * @author kongweiguang
 * @param metricsEnabled whether Micrometer meters are registered and updated
 * @param tracingEnabled whether Micrometer Observation spans are started
 * @param histogramEnabled whether exported timers publish percentile histograms
 * @param allowedProviders allowed provider tag values; everything else maps to {@code other}
 * @param allowedModels allowed model identifiers in observation key-values; everything else maps
 *     to {@code other}
 * @param allowedToolNames allowed tool tag values; everything else maps to {@code other}
 */
public record JaObservabilityOptions(
        boolean metricsEnabled,
        boolean tracingEnabled,
        boolean histogramEnabled,
        Set<String> allowedProviders,
        Set<String> allowedModels,
        Set<String> allowedToolNames) {

    /** Built-in provider allowlist used by {@link #defaults()}. */
    public static final Set<String> DEFAULT_ALLOWED_PROVIDERS =
            Set.of("openai", "anthropic", "google", "mock");

    /** Normalizes the option sets into immutable lowercase snapshots. */
    public JaObservabilityOptions {
        allowedProviders = normalizeSet(allowedProviders);
        allowedModels = normalizeSet(allowedModels);
        allowedToolNames = normalizeSet(allowedToolNames);
    }

    /** Returns the secure, low-overhead defaults used by the one-argument factory methods. */
    public static JaObservabilityOptions defaults() {
        return new JaObservabilityOptions(
                true,
                false,
                false,
                DEFAULT_ALLOWED_PROVIDERS,
                Set.of(),
                Set.of());
    }

    /** Creates a builder initialized with the same values as {@link #defaults()}. */
    public static Builder builder() {
        return new Builder();
    }

    /** Returns a builder initialized from this immutable options snapshot. */
    public Builder toBuilder() {
        return new Builder()
                .metricsEnabled(metricsEnabled)
                .tracingEnabled(tracingEnabled)
                .histogramEnabled(histogramEnabled)
                .allowedProviders(allowedProviders)
                .allowedModels(allowedModels)
                .allowedToolNames(allowedToolNames);
    }

    /** Copies, trims, lowercases, and freezes one allowlist without allowing null elements. */
    private static Set<String> normalizeSet(Collection<String> values) {
        if (values == null || values.isEmpty()) {
            return Set.of();
        }
        LinkedHashSet<String> normalized = new LinkedHashSet<>();
        for (String value : values) {
            if (value == null) {
                continue;
            }
            String cleaned = value.trim().toLowerCase(Locale.ROOT);
            if (!cleaned.isEmpty()) {
                normalized.add(cleaned);
            }
        }
        return Set.copyOf(normalized);
    }

    /**
     * Ergonomic builder for {@link JaObservabilityOptions}.
     *
     * @author kongweiguang
     */
    public static final class Builder {
        private boolean metricsEnabled = true;
        private boolean tracingEnabled;
        private boolean histogramEnabled;
        private Set<String> allowedProviders = DEFAULT_ALLOWED_PROVIDERS;
        private Set<String> allowedModels = Set.of();
        private Set<String> allowedToolNames = Set.of();

        /** Creates a builder with defaults matching {@link JaObservabilityOptions#defaults()}. */
        public Builder() {
        }

        /** Toggles Micrometer metric collection. */
        public Builder metricsEnabled(boolean value) {
            this.metricsEnabled = value;
            return this;
        }

        /** Toggles Micrometer Observation tracing. */
        public Builder tracingEnabled(boolean value) {
            this.tracingEnabled = value;
            return this;
        }

        /** Toggles percentile histogram publishing for all timers. */
        public Builder histogramEnabled(boolean value) {
            this.histogramEnabled = value;
            return this;
        }

        /** Replaces the provider allowlist, tolerating duplicates and null elements. */
        public Builder allowedProviders(Collection<String> values) {
            this.allowedProviders = copyInput(values);
            return this;
        }

        /** Replaces the provider allowlist with varargs values. */
        public Builder allowedProviders(String... values) {
            this.allowedProviders = values == null
                    ? Set.of()
                    : copyInput(new LinkedHashSet<>(Arrays.asList(values)));
            return this;
        }

        /** Replaces the model allowlist used by low-cardinality observation key-values. */
        public Builder allowedModels(Collection<String> values) {
            this.allowedModels = copyInput(values);
            return this;
        }

        /** Replaces the model allowlist with varargs values. */
        public Builder allowedModels(String... values) {
            this.allowedModels = values == null
                    ? Set.of()
                    : copyInput(new LinkedHashSet<>(Arrays.asList(values)));
            return this;
        }

        /** Replaces the tool allowlist used by low-cardinality metric tags. */
        public Builder allowedToolNames(Collection<String> values) {
            this.allowedToolNames = copyInput(values);
            return this;
        }

        /** Replaces the tool allowlist with varargs values. */
        public Builder allowedToolNames(String... values) {
            this.allowedToolNames = values == null
                    ? Set.of()
                    : copyInput(new LinkedHashSet<>(Arrays.asList(values)));
            return this;
        }

        /** Copies builder input without failing on duplicates or null entries. */
        private static Set<String> copyInput(Collection<String> values) {
            if (values == null) {
                return Set.of();
            }
            return new LinkedHashSet<>(values);
        }

        /** Builds the immutable normalized options snapshot. */
        public JaObservabilityOptions build() {
            return new JaObservabilityOptions(
                    metricsEnabled,
                    tracingEnabled,
                    histogramEnabled,
                    allowedProviders,
                    allowedModels,
                    allowedToolNames);
        }
    }
}
