/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.profile;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Redacted, read-only diagnostic snapshot of a runtime instance, its registered profiles, tools,
 * extensions, store/model capabilities, and active resource counts.
 *
 * <p>Designed for safe exposure through diagnostic APIs and health views; credentials, secrets,
 * raw prompts, and live object handles are intentionally excluded.
 *
 * @author kongweiguang
 * @param instanceId non-blank runtime instance identifier
 * @param version non-blank runtime version string
 * @param profiles immutable list of redacted profile summaries
 * @param tools immutable list of redacted tool summaries
 * @param extensions immutable list of redacted extension summaries
 * @param storeCapabilities immutable set of declared store capability identifiers
 * @param modelCapabilities immutable map of model id to summarized capability description
 * @param activeSessions current number of active sessions ({@code >= 0})
 * @param activeRuns current number of active runs ({@code >= 0})
 */
public record RuntimeDescription(
        String instanceId,
        String version,
        List<ProfileSummary> profiles,
        List<ToolSummary> tools,
        List<ExtensionSummary> extensions,
        Set<String> storeCapabilities,
        Map<String, String> modelCapabilities,
        int activeSessions,
        int activeRuns) {
    /** Validates counts and required identity fields while enforcing immutable defensive copies. */
    public RuntimeDescription {
        instanceId = RunProfile.requireNonBlank(instanceId, "instanceId");
        version = RunProfile.requireNonBlank(version, "version");
        profiles = profiles == null ? List.of() : List.copyOf(profiles);
        tools = tools == null ? List.of() : List.copyOf(tools);
        extensions = extensions == null ? List.of() : List.copyOf(extensions);
        storeCapabilities = RunProfile.copyNonBlankSet(storeCapabilities, "storeCapabilities");
        modelCapabilities = modelCapabilities == null ? Map.of() : Map.copyOf(modelCapabilities);
        if (activeSessions < 0) {
            throw JaException.invalidArgument("activeSessions cannot be negative");
        }
        if (activeRuns < 0) {
            throw JaException.invalidArgument("activeRuns cannot be negative");
        }
    }

    /**
     * Redacted summary of a registered {@link RunProfile}.
     *
     * @author kongweiguang
     * @param id non-blank profile identifier
     * @param displayName non-blank display name
     * @param defaultProvider non-blank provider identifier of the default model
     * @param defaultModel non-blank upstream model identifier of the default model
     * @param candidateModels immutable list of candidate model identifiers
     * @param allowedTools immutable tool allowlist; empty means all authorized tools
     * @param mcpServerIds immutable MCP server id allowlist
     * @param hasOutputContract whether a default structured output contract is configured
     */
    public record ProfileSummary(
            String id,
            String displayName,
            String defaultProvider,
            String defaultModel,
            List<String> candidateModels,
            Set<String> allowedTools,
            Set<String> mcpServerIds,
            boolean hasOutputContract) {
        /** Validates required fields and makes immutable copies of collections. */
        public ProfileSummary {
            id = RunProfile.requireNonBlank(id, "id");
            displayName = RunProfile.requireNonBlank(displayName, "displayName");
            defaultProvider = RunProfile.requireNonBlank(defaultProvider, "defaultProvider");
            defaultModel = RunProfile.requireNonBlank(defaultModel, "defaultModel");
            candidateModels = candidateModels == null ? List.of() : List.copyOf(candidateModels);
            allowedTools = RunProfile.copyNonBlankSet(allowedTools, "allowedTools");
            mcpServerIds = RunProfile.copyNonBlankSet(mcpServerIds, "mcpServerIds");
        }
    }

    /**
     * Redacted summary of a registered tool.
     *
     * @author kongweiguang
     * @param name non-blank tool name
     * @param description tool description; normalized to {@code ""} when null
     * @param source non-blank registration source (for example {@code builtin}, {@code local}, or {@code mcp})
     * @param approvalRequired whether invoking this tool requires approval
     * @param readOnly whether the tool declares itself free of side effects
     */
    public record ToolSummary(
            String name,
            String description,
            String source,
            boolean approvalRequired,
            boolean readOnly) {
        /** Validates required tool metadata and normalizes optional description. */
        public ToolSummary {
            name = RunProfile.requireNonBlank(name, "name");
            description = description == null ? "" : description;
            source = RunProfile.requireNonBlank(source, "source");
        }
    }

    /**
     * Redacted summary of a loaded runtime extension or catalog snapshot.
     *
     * @author kongweiguang
     * @param id non-blank extension identifier
     * @param kind non-blank extension category
     * @param version non-blank version marker
     * @param ownership non-blank lifecycle ownership marker (for example {@code OWNED} or {@code BORROWED})
     * @param active whether the extension is currently active
     */
    public record ExtensionSummary(
            String id, String kind, String version, String ownership, boolean active) {
        /** Validates required extension summary metadata. */
        public ExtensionSummary {
            id = RunProfile.requireNonBlank(id, "id");
            kind = RunProfile.requireNonBlank(kind, "kind");
            version = RunProfile.requireNonBlank(version, "version");
            ownership = RunProfile.requireNonBlank(ownership, "ownership");
        }
    }
}
