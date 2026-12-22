/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.run;

import io.github.kongweiguang.ja.agent.domain.governance.RunBudget;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.PromptCachePolicy;
import io.github.kongweiguang.ja.ai.domain.model.ThinkingLevel;
import java.util.Map;
import java.util.Set;

/**
 * Optional per-run narrowing overrides merged against the registered run profile at admission.
 *
 * <p>All components are nullable; {@code null} means inherit the profile default. Non-null
 * collections are copied defensively so admitted options remain immutable across turns.
 *
 * @author kongweiguang
 * @param model optional candidate model narrowing override
 * @param thinkingLevel optional reasoning depth override
 * @param temperature optional sampling temperature override
 * @param maxTokens optional maximum output token override
 * @param budget optional per-run budget narrowing override
 * @param toolAllowlist optional tool-name allowlist intersecting the profile ceiling
 * @param cachePolicy optional prompt caching policy override
 * @param metadata optional immutable request metadata entries
 */
public record RunOptions(
        ModelRef model,
        ThinkingLevel thinkingLevel,
        Double temperature,
        Integer maxTokens,
        RunBudget budget,
        Set<String> toolAllowlist,
        PromptCachePolicy cachePolicy,
        Map<String, String> metadata) {
    private static final RunOptions EMPTY =
            new RunOptions(null, null, null, null, null, null, null, null);

    /** Validates numeric bounds and freezes non-null collection snapshots. */
    public RunOptions {
        if (temperature != null && (!Double.isFinite(temperature) || temperature < 0.0)) {
            throw new IllegalArgumentException("temperature must be finite and non-negative");
        }
        if (maxTokens != null && maxTokens <= 0) {
            throw new IllegalArgumentException("maxTokens must be positive");
        }
        toolAllowlist = toolAllowlist == null ? null : Set.copyOf(toolAllowlist);
        metadata = metadata == null ? null : Map.copyOf(metadata);
    }

    /** Returns shared empty options that inherit all profile defaults. */
    public static RunOptions empty() {
        return EMPTY;
    }

    /** Returns a mutable builder for constructing immutable {@link RunOptions}. */
    public static Builder builder() {
        return new Builder();
    }

    /** Fluent builder for {@link RunOptions}. */
    public static final class Builder {
        private ModelRef model;
        private ThinkingLevel thinkingLevel;
        private Double temperature;
        private Integer maxTokens;
        private RunBudget budget;
        private Set<String> toolAllowlist;
        private PromptCachePolicy cachePolicy;
        private Map<String, String> metadata;

        private Builder() {
        }

        /** Sets the optional model override. */
        public Builder model(ModelRef model) {
            this.model = model;
            return this;
        }

        /** Sets the optional thinking level override. */
        public Builder thinkingLevel(ThinkingLevel thinkingLevel) {
            this.thinkingLevel = thinkingLevel;
            return this;
        }

        /** Sets the optional sampling temperature override. */
        public Builder temperature(Double temperature) {
            this.temperature = temperature;
            return this;
        }

        /** Sets the optional maximum output token override. */
        public Builder maxTokens(Integer maxTokens) {
            this.maxTokens = maxTokens;
            return this;
        }

        /** Sets the optional run budget override. */
        public Builder budget(RunBudget budget) {
            this.budget = budget;
            return this;
        }

        /** Sets the optional tool allowlist narrowing override. */
        public Builder toolAllowlist(Set<String> toolAllowlist) {
            this.toolAllowlist = toolAllowlist == null ? null : Set.copyOf(toolAllowlist);
            return this;
        }

        /** Sets the optional prompt cache policy override. */
        public Builder cachePolicy(PromptCachePolicy cachePolicy) {
            this.cachePolicy = cachePolicy;
            return this;
        }

        /** Sets the optional immutable metadata map. */
        public Builder metadata(Map<String, String> metadata) {
            this.metadata = metadata == null ? null : Map.copyOf(metadata);
            return this;
        }

        /** Builds an immutable {@link RunOptions} snapshot. */
        public RunOptions build() {
            return new RunOptions(
                    model,
                    thinkingLevel,
                    temperature,
                    maxTokens,
                    budget,
                    toolAllowlist,
                    cachePolicy,
                    metadata);
        }
    }
}
