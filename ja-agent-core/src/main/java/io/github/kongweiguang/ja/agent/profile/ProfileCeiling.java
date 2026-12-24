/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.profile;

import io.github.kongweiguang.ja.agent.governance.RunBudget;
import io.github.kongweiguang.ja.agent.suspension.ApprovalConstraints;
import io.github.kongweiguang.ja.agent.tool.ToolOrigin;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Immutable upper bound applied to a requested run profile or child run.
 *
 * <p>Model predicates are composed with logical AND, while tool and MCP scopes retain explicit
 * deny-all semantics. This makes a ceiling safe to combine with caller requests without allowing
 * an empty collection or a revoked allowlist entry to widen access.
 *
 * @author kongweiguang
 */
public final class ProfileCeiling {
    private static final Predicate<ModelRef> ALLOW_ALL_MODELS = model -> true;
    private static final ProfileCeiling UNRESTRICTED = new ProfileCeiling(
            ALLOW_ALL_MODELS,
            AccessScope.all(),
            AccessScope.all(),
            RunBudget.unlimited(),
            null,
            ApprovalConstraints.none());

    private final Predicate<ModelRef> modelPolicy;
    private final AccessScope toolScope;
    private final AccessScope mcpServerScope;
    private final RunBudget budget;
    private final Integer maxTurns;
    private final ApprovalConstraints approvalConstraints;

    /**
     * Creates a ceiling after requiring all non-nullable ports and validating the optional turn cap.
     */
    private ProfileCeiling(
            Predicate<ModelRef> modelPolicy,
            AccessScope toolScope,
            AccessScope mcpServerScope,
            RunBudget budget,
            Integer maxTurns,
            ApprovalConstraints approvalConstraints) {
        this.modelPolicy = Objects.requireNonNull(modelPolicy, "modelPolicy");
        this.toolScope = Objects.requireNonNull(toolScope, "toolScope");
        this.mcpServerScope = Objects.requireNonNull(mcpServerScope, "mcpServerScope");
        this.budget = Objects.requireNonNull(budget, "budget");
        this.maxTurns = requireMaxTurns(maxTurns);
        this.approvalConstraints =
                Objects.requireNonNull(approvalConstraints, "approvalConstraints");
    }

    /** Returns a shared ceiling that imposes no additional restriction. */
    public static ProfileCeiling unrestricted() {
        return UNRESTRICTED;
    }

    /** Creates a builder initialized with unrestricted defaults. */
    public static Builder builder() {
        return new Builder();
    }

    /** Returns the composed model authorization predicate. */
    public Predicate<ModelRef> modelPolicy() {
        return modelPolicy;
    }

    /** Returns the explicit tool-name scope. */
    public AccessScope toolScope() {
        return toolScope;
    }

    /** Returns the explicit MCP-server scope. */
    public AccessScope mcpServerScope() {
        return mcpServerScope;
    }

    /** Returns the resource budget ceiling. */
    public RunBudget budget() {
        return budget;
    }

    /** Returns the optional positive turn ceiling. */
    public Integer maxTurns() {
        return maxTurns;
    }

    /** Returns the approval constraints imposed by this ceiling. */
    public ApprovalConstraints approvalConstraints() {
        return approvalConstraints;
    }

    /** Returns whether the model predicate accepts {@code model}. */
    public boolean permitsModel(ModelRef model) {
        Objects.requireNonNull(model, "model");
        return modelPolicy.test(model);
    }

    /**
     * Checks tool name and authoritative origin together.
     *
     * <p>Only MCP origins consult {@link #mcpServerScope()}; local and extension tools are not
     * accidentally denied by an MCP-specific revocation.
     */
    public boolean permits(String toolName, ToolOrigin origin) {
        Objects.requireNonNull(toolName, "toolName");
        Objects.requireNonNull(origin, "origin");
        if (!toolScope.permits(toolName)) {
            return false;
        }
        return !(origin instanceof ToolOrigin.Mcp mcp)
                || mcpServerScope.permits(mcp.serverId());
    }

    /** Validates the optional turn cap using the profile module's exception convention. */
    private static Integer requireMaxTurns(Integer maxTurns) {
        if (maxTurns != null && maxTurns <= 0) {
            throw JaException.invalidArgument("maxTurns must be positive");
        }
        return maxTurns;
    }

    /** Copies a string allowlist while rejecting null and blank entries. */
    private static Set<String> copyStrings(Set<String> values, String name) {
        Objects.requireNonNull(values, name);
        Set<String> copy = new LinkedHashSet<>();
        for (String value : values) {
            copy.add(RunProfile.requireNonBlank(value, name + " element"));
        }
        return Set.copyOf(copy);
    }

    /**
     * Fluent ceiling builder; every model restriction is AND-composed rather than replaced.
     *
     * @author kongweiguang
     */
    public static final class Builder {
        private Predicate<ModelRef> modelPolicy = ALLOW_ALL_MODELS;
        private AccessScope toolScope = AccessScope.all();
        private AccessScope mcpServerScope = AccessScope.all();
        private RunBudget budget = RunBudget.unlimited();
        private Integer maxTurns;
        private ApprovalConstraints approvalConstraints = ApprovalConstraints.none();

        private Builder() {
        }

        /** Adds a model predicate to the existing AND-composed policy. */
        public Builder modelPolicy(Predicate<ModelRef> modelPolicy) {
            Objects.requireNonNull(modelPolicy, "modelPolicy");
            this.modelPolicy = this.modelPolicy.and(modelPolicy);
            return this;
        }

        /**
         * Restricts models by the string protocol identifier in {@link ModelRef#api()}.
         * An explicitly empty set denies every model.
         */
        public Builder allowedApis(Set<String> apis) {
            AccessScope scope = AccessScope.only(copyStrings(apis, "apis"));
            return modelPolicy(model -> scope.permits(model.api()));
        }

        /** Restricts models by provider identifier; an explicitly empty set denies every model. */
        public Builder allowedProviders(Set<String> providers) {
            AccessScope scope = AccessScope.only(copyStrings(providers, "providers"));
            return modelPolicy(model -> scope.permits(model.provider()));
        }

        /** Restricts models by exact {@link ModelRef} equality; an empty set denies every model. */
        public Builder allowedModels(Set<ModelRef> models) {
            Objects.requireNonNull(models, "models");
            Set<ModelRef> copy = new LinkedHashSet<>();
            for (ModelRef model : models) {
                copy.add(Objects.requireNonNull(model, "models element"));
            }
            Set<ModelRef> allowed = Set.copyOf(copy);
            return modelPolicy(allowed::contains);
        }

        /** Sets the explicit tool-name scope. */
        public Builder toolScope(AccessScope toolScope) {
            this.toolScope = Objects.requireNonNull(toolScope, "toolScope");
            return this;
        }

        /** Sets the explicit MCP-server scope. */
        public Builder mcpServerScope(AccessScope mcpServerScope) {
            this.mcpServerScope = Objects.requireNonNull(mcpServerScope, "mcpServerScope");
            return this;
        }

        /** Sets the resource budget ceiling. */
        public Builder budget(RunBudget budget) {
            this.budget = Objects.requireNonNull(budget, "budget");
            return this;
        }

        /** Sets or clears the optional positive turn ceiling. */
        public Builder maxTurns(Integer maxTurns) {
            this.maxTurns = requireMaxTurns(maxTurns);
            return this;
        }

        /** Sets the approval constraints imposed by this ceiling. */
        public Builder approvalConstraints(ApprovalConstraints approvalConstraints) {
            this.approvalConstraints =
                    Objects.requireNonNull(approvalConstraints, "approvalConstraints");
            return this;
        }

        /** Builds an immutable ceiling with all composed restrictions intact. */
        public ProfileCeiling build() {
            return new ProfileCeiling(
                    modelPolicy,
                    toolScope,
                    mcpServerScope,
                    budget,
                    maxTurns,
                    approvalConstraints);
        }
    }
}
