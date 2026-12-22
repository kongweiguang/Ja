/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.profile;

import io.github.kongweiguang.ja.agent.context.PromptSection;
import io.github.kongweiguang.ja.agent.governance.LoopGuardPolicy;
import io.github.kongweiguang.ja.agent.governance.RunBudget;
import io.github.kongweiguang.ja.agent.subrun.SubRunPolicy;
import io.github.kongweiguang.ja.agent.tool.AgentTool;
import io.github.kongweiguang.ja.agent.tool.ToolExecutionPolicy;
import io.github.kongweiguang.ja.agent.tool.ToolOrigin;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.PromptCachePolicy;
import io.github.kongweiguang.ja.ai.model.ThinkingLevel;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Server-registered immutable run profile defining model candidates, prompt framing, tool and MCP
 * ceilings, budget defaults, and governance policies for a class of agent runs.
 *
 * <p>Empty {@code allowedTools} means every tool permitted by the runtime catalog and tenant
 * scope is eligible; a non-empty set acts as an explicit allowlist. {@code candidateModels} always
 * contains {@code defaultModel}, prepended automatically when omitted so fallback and validation
 * logic share one invariant.
 *
 * @author kongweiguang
 * @param id non-blank stable profile identifier
 * @param displayName non-blank human-readable profile name
 * @param description optional profile description; normalized to {@code ""} when null
 * @param defaultModel default model reference used when no turn override selects another candidate
 * @param candidateModels immutable ordered list of allowed models, always containing {@code defaultModel}
 * @param systemPrompt base system prompt text; normalized to {@code ""} when null
 * @param promptSections immutable deterministically ordered prompt sections
 * @param allowedTools immutable tool allowlist; empty means all runtime-authorized tools
 * @param mcpServerIds immutable set of MCP server ids visible to runs using this profile
 * @param defaultBudget default run budget ceiling
 * @param toolExecutionPolicy default tool execution timeout, concurrency, and replay policy
 * @param loopGuardPolicy default loop-detection and recovery policy
 * @param cachePolicy default prompt-caching policy
 * @param thinkingLevel default provider-neutral reasoning effort
 * @param subRunPolicy default policy governing child runs
 * @param defaultOutputContractId optional default structured output contract id; blank normalizes to null
 */
public record RunProfile(
        String id,
        String displayName,
        String description,
        ModelRef defaultModel,
        List<ModelRef> candidateModels,
        String systemPrompt,
        List<PromptSection> promptSections,
        Set<String> allowedTools,
        Set<String> mcpServerIds,
        RunBudget defaultBudget,
        ToolExecutionPolicy toolExecutionPolicy,
        LoopGuardPolicy loopGuardPolicy,
        PromptCachePolicy cachePolicy,
        ThinkingLevel thinkingLevel,
        SubRunPolicy subRunPolicy,
        String defaultOutputContractId) {
    private static final Comparator<PromptSection> PROMPT_SECTION_ORDER =
            Comparator.comparingInt(PromptSection::order).thenComparing(PromptSection::name);

    /**
     * Validates required fields, enforces defensive immutability, sorts prompt sections for
     * deterministic prompt-cache prefixes, and ensures {@code defaultModel} is always a candidate.
     */
    public RunProfile {
        id = requireNonBlank(id, "id");
        displayName = requireNonBlank(displayName, "displayName");
        description = description == null ? "" : description;
        Objects.requireNonNull(defaultModel, "defaultModel");
        candidateModels = normalizeCandidateModels(defaultModel, candidateModels);
        systemPrompt = systemPrompt == null ? "" : systemPrompt;
        promptSections = normalizePromptSections(promptSections);
        allowedTools = copyNonBlankSet(allowedTools, "allowedTools");
        mcpServerIds = copyNonBlankSet(mcpServerIds, "mcpServerIds");
        Objects.requireNonNull(defaultBudget, "defaultBudget");
        Objects.requireNonNull(toolExecutionPolicy, "toolExecutionPolicy");
        Objects.requireNonNull(loopGuardPolicy, "loopGuardPolicy");
        Objects.requireNonNull(cachePolicy, "cachePolicy");
        Objects.requireNonNull(thinkingLevel, "thinkingLevel");
        Objects.requireNonNull(subRunPolicy, "subRunPolicy");
        defaultOutputContractId = normalizeOptional(defaultOutputContractId);
    }

    /** Creates a profile populated with framework default budgets and policies. */
    public static RunProfile defaults(String id, ModelRef defaultModel) {
        return builder(id, defaultModel).build();
    }

    /** Creates a mutable builder initialized with required identity and model defaults. */
    public static Builder builder(String id, ModelRef defaultModel) {
        return new Builder(id, defaultModel);
    }

    /** Returns whether the given model reference is allowed by this profile's candidate list. */
    public boolean isModelAllowed(ModelRef model) {
        Objects.requireNonNull(model, "model");
        return candidateModels.contains(model);
    }

    /**
     * Returns whether the named tool is permitted by this profile's allowlist.
     *
     * <p>An empty allowlist defers authorization to runtime, tenant, and tool-catalog ceilings.
     */
    public boolean isToolAllowed(String toolName) {
        Objects.requireNonNull(toolName, "toolName");
        return allowedTools.isEmpty() || allowedTools.contains(toolName);
    }

    /**
     * Returns whether a tool with the given name and authoritative origin is permitted by this
     * profile's {@link #allowedTools()} and {@link #mcpServerIds()} ceilings.
     *
     * <p>Non-MCP origins are governed strictly by {@link #allowedTools()} and are never blocked by
     * {@link #mcpServerIds()}; MCP origins must match an allowed server id when non-empty.
     */
    public boolean permits(String toolName, ToolOrigin origin) {
        Objects.requireNonNull(toolName, "toolName");
        Objects.requireNonNull(origin, "origin");
        return isToolAllowed(toolName) && RunProfileSnapshot.isOriginAllowed(mcpServerIds, origin);
    }

    /** Returns whether the given tool is permitted using its declared name and authoritative origin. */
    public boolean permits(AgentTool tool) {
        Objects.requireNonNull(tool, "tool");
        return permits(tool.definition().name(), tool.origin());
    }

    /**
     * Returns whether a tool following standard MCP naming conventions is permitted by this
     * profile's {@link #mcpServerIds()} ceiling.
     *
     * @deprecated Authoritative authorization must use {@link #permits(String, ToolOrigin)} or
     *     {@link #permits(AgentTool)} so custom MCP tool names cannot bypass server ceilings.
     */
    @Deprecated(forRemoval = false)
    public boolean isMcpToolAllowed(String toolName) {
        return RunProfileSnapshot.isMcpToolAllowed(mcpServerIds, toolName);
    }

    /**
     * Ensures {@code defaultModel} is present in the immutable candidate list and removes
     * duplicate entries while preserving caller order.
     */
    static List<ModelRef> normalizeCandidateModels(
            ModelRef defaultModel, List<ModelRef> candidateModels) {
        List<ModelRef> normalized = new ArrayList<>();
        if (candidateModels != null) {
            for (ModelRef candidate : candidateModels) {
                Objects.requireNonNull(candidate, "candidateModels element");
                if (!normalized.contains(candidate)) {
                    normalized.add(candidate);
                }
            }
        }
        if (!normalized.contains(defaultModel)) {
            normalized.addFirst(defaultModel);
        }
        return List.copyOf(normalized);
    }

    /** Copies and deterministically orders prompt sections so stable prefixes stay cacheable. */
    private static List<PromptSection> normalizePromptSections(List<PromptSection> sections) {
        if (sections == null || sections.isEmpty()) {
            return List.of();
        }
        List<PromptSection> copy = new ArrayList<>(sections.size());
        for (PromptSection section : sections) {
            Objects.requireNonNull(section, "promptSections element");
            copy.add(section);
        }
        copy.sort(PROMPT_SECTION_ORDER);
        return List.copyOf(copy);
    }

    /** Copies an optional set into an immutable set while rejecting null or blank entries. */
    static Set<String> copyNonBlankSet(Set<String> values, String name) {
        if (values == null || values.isEmpty()) {
            return Set.of();
        }
        Set<String> copy = new LinkedHashSet<>(values.size());
        for (String value : values) {
            copy.add(requireNonBlank(value, name + " element"));
        }
        return Set.copyOf(copy);
    }

    /** Rejects null or blank strings with the module's invalid-argument exception. */
    static String requireNonBlank(String value, String name) {
        if (value == null || value.isBlank()) {
            throw JaException.invalidArgument(name + " cannot be blank");
        }
        return value;
    }

    /** Trims optional identifiers and normalizes blank values to null. */
    static String normalizeOptional(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.strip();
    }

    /**
     * Mutable builder for {@link RunProfile} with safe framework defaults for optional policies.
     *
     * @author kongweiguang
     */
    public static final class Builder {
        private final String id;
        private String displayName;
        private String description = "";
        private ModelRef defaultModel;
        private final List<ModelRef> candidateModels = new ArrayList<>();
        private String systemPrompt = "";
        private final List<PromptSection> promptSections = new ArrayList<>();
        private final Set<String> allowedTools = new LinkedHashSet<>();
        private final Set<String> mcpServerIds = new LinkedHashSet<>();
        private RunBudget defaultBudget = RunBudget.unlimited();
        private ToolExecutionPolicy toolExecutionPolicy = ToolExecutionPolicy.defaults();
        private LoopGuardPolicy loopGuardPolicy = LoopGuardPolicy.defaults();
        private PromptCachePolicy cachePolicy = PromptCachePolicy.off();
        private ThinkingLevel thinkingLevel = ThinkingLevel.OFF;
        private SubRunPolicy subRunPolicy = SubRunPolicy.defaults();
        private String defaultOutputContractId;

        /** Initializes a builder with required profile identity and default model. */
        private Builder(String id, ModelRef defaultModel) {
            this.id = requireNonBlank(id, "id");
            this.displayName = this.id;
            this.defaultModel = Objects.requireNonNull(defaultModel, "defaultModel");
        }

        /** Sets the human-readable profile name. */
        public Builder displayName(String displayName) {
            this.displayName = displayName;
            return this;
        }

        /** Sets the optional profile description. */
        public Builder description(String description) {
            this.description = description;
            return this;
        }

        /** Sets the default model reference. */
        public Builder defaultModel(ModelRef defaultModel) {
            this.defaultModel = Objects.requireNonNull(defaultModel, "defaultModel");
            return this;
        }

        /** Replaces the candidate model list. */
        public Builder candidateModels(List<ModelRef> candidateModels) {
            this.candidateModels.clear();
            if (candidateModels != null) {
                for (ModelRef candidate : candidateModels) {
                    this.candidateModels.add(Objects.requireNonNull(candidate, "candidateModels element"));
                }
            }
            return this;
        }

        /** Appends a single candidate model reference. */
        public Builder addCandidateModel(ModelRef candidateModel) {
            this.candidateModels.add(Objects.requireNonNull(candidateModel, "candidateModel"));
            return this;
        }

        /** Sets the base system prompt text. */
        public Builder systemPrompt(String systemPrompt) {
            this.systemPrompt = systemPrompt;
            return this;
        }

        /** Replaces the list of prompt sections. */
        public Builder promptSections(List<PromptSection> promptSections) {
            this.promptSections.clear();
            if (promptSections != null) {
                for (PromptSection section : promptSections) {
                    this.promptSections.add(Objects.requireNonNull(section, "promptSections element"));
                }
            }
            return this;
        }

        /** Appends a single prompt section. */
        public Builder addPromptSection(PromptSection section) {
            this.promptSections.add(Objects.requireNonNull(section, "section"));
            return this;
        }

        /** Replaces the allowed tool name set; empty allows all authorized tools. */
        public Builder allowedTools(Set<String> allowedTools) {
            this.allowedTools.clear();
            if (allowedTools != null) {
                this.allowedTools.addAll(allowedTools);
            }
            return this;
        }

        /** Replaces the allowed MCP server id set. */
        public Builder mcpServerIds(Set<String> mcpServerIds) {
            this.mcpServerIds.clear();
            if (mcpServerIds != null) {
                this.mcpServerIds.addAll(mcpServerIds);
            }
            return this;
        }

        /** Sets the default run budget. */
        public Builder defaultBudget(RunBudget defaultBudget) {
            this.defaultBudget = Objects.requireNonNull(defaultBudget, "defaultBudget");
            return this;
        }

        /** Sets the default tool execution policy. */
        public Builder toolExecutionPolicy(ToolExecutionPolicy toolExecutionPolicy) {
            this.toolExecutionPolicy =
                    Objects.requireNonNull(toolExecutionPolicy, "toolExecutionPolicy");
            return this;
        }

        /** Sets the default loop-guard policy. */
        public Builder loopGuardPolicy(LoopGuardPolicy loopGuardPolicy) {
            this.loopGuardPolicy = Objects.requireNonNull(loopGuardPolicy, "loopGuardPolicy");
            return this;
        }

        /** Sets the default prompt-caching policy. */
        public Builder cachePolicy(PromptCachePolicy cachePolicy) {
            this.cachePolicy = Objects.requireNonNull(cachePolicy, "cachePolicy");
            return this;
        }

        /** Sets the default reasoning effort level. */
        public Builder thinkingLevel(ThinkingLevel thinkingLevel) {
            this.thinkingLevel = Objects.requireNonNull(thinkingLevel, "thinkingLevel");
            return this;
        }

        /** Sets the default sub-run policy. */
        public Builder subRunPolicy(SubRunPolicy subRunPolicy) {
            this.subRunPolicy = Objects.requireNonNull(subRunPolicy, "subRunPolicy");
            return this;
        }

        /** Sets the optional default output contract identifier. */
        public Builder defaultOutputContractId(String defaultOutputContractId) {
            this.defaultOutputContractId = defaultOutputContractId;
            return this;
        }

        /** Builds an immutable validated {@link RunProfile}. */
        public RunProfile build() {
            return new RunProfile(
                    id,
                    displayName,
                    description,
                    defaultModel,
                    candidateModels,
                    systemPrompt,
                    promptSections,
                    allowedTools,
                    mcpServerIds,
                    defaultBudget,
                    toolExecutionPolicy,
                    loopGuardPolicy,
                    cachePolicy,
                    thinkingLevel,
                    subRunPolicy,
                    defaultOutputContractId);
        }
    }
}
