/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.profile;

import io.github.kongweiguang.ja.agent.governance.LoopGuardPolicy;
import io.github.kongweiguang.ja.agent.governance.RunBudget;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.subrun.SubRunPolicy;
import io.github.kongweiguang.ja.agent.tool.AgentTool;
import io.github.kongweiguang.ja.agent.tool.ToolExecutionPolicy;
import io.github.kongweiguang.ja.agent.tool.ToolOrigin;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.PromptCachePolicy;
import io.github.kongweiguang.ja.ai.model.ThinkingLevel;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Frozen, serializable effective profile captured at run admission so recovery and auditing
 * evaluate against the exact ceilings and identity active when the run started.
 *
 * <p>Only immutable value data is stored here; live providers, credentials, and executable tools
 * must never be attached to a snapshot.
 *
 * @author kongweiguang
 * @param profileId non-blank source profile identifier
 * @param version non-blank profile version marker for recovery compatibility checks
 * @param fingerprint non-blank deterministic content fingerprint of the frozen profile
 * @param sessionKey trusted tenant, user, and session identity bound to the run
 * @param defaultModel default model reference selected at admission
 * @param candidateModels immutable ordered list of allowed models, always containing {@code defaultModel}
 * @param allowedTools immutable tool allowlist; empty means all runtime-authorized tools
 * @param mcpServerIds immutable MCP server id allowlist
 * @param budget frozen effective run budget
 * @param toolExecutionPolicy frozen tool execution timeout, concurrency, and replay policy
 * @param loopGuardPolicy frozen loop-guard policy
 * @param cachePolicy frozen prompt-caching policy
 * @param thinkingLevel frozen default reasoning effort
 * @param subRunPolicy frozen child-run policy
 * @param outputContractId optional effective output contract id; blank normalizes to null
 * @param maxTokens optional effective maximum output token override; must be positive when set
 * @param temperature optional effective sampling temperature override; must be finite and non-negative when set
 */
public record RunProfileSnapshot(
        String profileId,
        String version,
        String fingerprint,
        SessionKey sessionKey,
        ModelRef defaultModel,
        List<ModelRef> candidateModels,
        Set<String> allowedTools,
        Set<String> mcpServerIds,
        RunBudget budget,
        ToolExecutionPolicy toolExecutionPolicy,
        LoopGuardPolicy loopGuardPolicy,
        PromptCachePolicy cachePolicy,
        ThinkingLevel thinkingLevel,
        SubRunPolicy subRunPolicy,
        String outputContractId,
        Integer maxTokens,
        Double temperature) {
    /**
     * Validates frozen identity, sampling bounds, and policy references, enforces defensive
     * immutability, and keeps {@code defaultModel} inside {@code candidateModels}.
     */
    public RunProfileSnapshot {
        profileId = RunProfile.requireNonBlank(profileId, "profileId");
        version = RunProfile.requireNonBlank(version, "version");
        fingerprint = RunProfile.requireNonBlank(fingerprint, "fingerprint");
        Objects.requireNonNull(sessionKey, "sessionKey");
        Objects.requireNonNull(defaultModel, "defaultModel");
        candidateModels = RunProfile.normalizeCandidateModels(defaultModel, candidateModels);
        allowedTools = RunProfile.copyNonBlankSet(allowedTools, "allowedTools");
        mcpServerIds = RunProfile.copyNonBlankSet(mcpServerIds, "mcpServerIds");
        Objects.requireNonNull(budget, "budget");
        Objects.requireNonNull(toolExecutionPolicy, "toolExecutionPolicy");
        Objects.requireNonNull(loopGuardPolicy, "loopGuardPolicy");
        Objects.requireNonNull(cachePolicy, "cachePolicy");
        Objects.requireNonNull(thinkingLevel, "thinkingLevel");
        Objects.requireNonNull(subRunPolicy, "subRunPolicy");
        outputContractId = RunProfile.normalizeOptional(outputContractId);
        if (maxTokens != null && maxTokens <= 0) {
            throw JaException.invalidArgument("maxTokens must be positive");
        }
        if (temperature != null && (!Double.isFinite(temperature) || temperature < 0.0)) {
            throw JaException.invalidArgument("temperature must be finite and non-negative");
        }
    }

    /**
     * Backward-compatible constructor delegating {@code maxTokens} and {@code temperature} as
     * {@code null} for callers that do not capture per-run sampling overrides yet.
     */
    public RunProfileSnapshot(
            String profileId,
            String version,
            String fingerprint,
            SessionKey sessionKey,
            ModelRef defaultModel,
            List<ModelRef> candidateModels,
            Set<String> allowedTools,
            Set<String> mcpServerIds,
            RunBudget budget,
            ToolExecutionPolicy toolExecutionPolicy,
            LoopGuardPolicy loopGuardPolicy,
            PromptCachePolicy cachePolicy,
            ThinkingLevel thinkingLevel,
            SubRunPolicy subRunPolicy,
            String outputContractId) {
        this(
                profileId,
                version,
                fingerprint,
                sessionKey,
                defaultModel,
                candidateModels,
                allowedTools,
                mcpServerIds,
                budget,
                toolExecutionPolicy,
                loopGuardPolicy,
                cachePolicy,
                thinkingLevel,
                subRunPolicy,
                outputContractId,
                null,
                null);
    }

    /** Freezes a {@link RunProfile} directly for admission without per-run sampling overrides. */
    public static RunProfileSnapshot fromProfile(
            RunProfile profile, String version, String fingerprint, SessionKey sessionKey) {
        return fromProfile(profile, version, fingerprint, sessionKey, null, null);
    }

    /** Freezes a {@link RunProfile} along with effective per-run sampling overrides. */
    public static RunProfileSnapshot fromProfile(
            RunProfile profile,
            String version,
            String fingerprint,
            SessionKey sessionKey,
            Integer maxTokens,
            Double temperature) {
        Objects.requireNonNull(profile, "profile");
        return new RunProfileSnapshot(
                profile.id(),
                version,
                fingerprint,
                sessionKey,
                profile.defaultModel(),
                profile.candidateModels(),
                profile.allowedTools(),
                profile.mcpServerIds(),
                profile.defaultBudget(),
                profile.toolExecutionPolicy(),
                profile.loopGuardPolicy(),
                profile.cachePolicy(),
                profile.thinkingLevel(),
                profile.subRunPolicy(),
                profile.defaultOutputContractId(),
                maxTokens,
                temperature);
    }

    /** Returns whether the given model reference is allowed by this frozen snapshot. */
    public boolean isModelAllowed(ModelRef model) {
        Objects.requireNonNull(model, "model");
        return candidateModels.contains(model);
    }

    /**
     * Returns whether the named tool is permitted by this frozen snapshot's allowlist.
     *
     * <p>An empty allowlist defers authorization to runtime, tenant, and tool-catalog ceilings.
     */
    public boolean isToolAllowed(String toolName) {
        Objects.requireNonNull(toolName, "toolName");
        return allowedTools.isEmpty() || allowedTools.contains(toolName);
    }

    /**
     * Returns whether a tool with the given name and authoritative origin is permitted by this
     * snapshot's {@link #allowedTools()} and {@link #mcpServerIds()} ceilings.
     *
     * <p>Non-MCP origins are governed strictly by {@link #allowedTools()} and are never blocked by
     * {@link #mcpServerIds()}; MCP origins must match an allowed server id when non-empty.
     */
    public boolean permits(String toolName, ToolOrigin origin) {
        Objects.requireNonNull(toolName, "toolName");
        Objects.requireNonNull(origin, "origin");
        return isToolAllowed(toolName) && isOriginAllowed(mcpServerIds, origin);
    }

    /** Returns whether the given tool is permitted using its declared name and authoritative origin. */
    public boolean permits(AgentTool tool) {
        Objects.requireNonNull(tool, "tool");
        return permits(tool.definition().name(), tool.origin());
    }

    /** Shared origin-based MCP server enforcement reused by both {@link RunProfile} and snapshots. */
    static boolean isOriginAllowed(Set<String> mcpServerIds, ToolOrigin origin) {
        if (mcpServerIds.isEmpty()) {
            return true;
        }
        return switch (origin) {
            case ToolOrigin.Mcp mcp -> mcpServerIds.contains(mcp.serverId());
            case ToolOrigin.Local ignored -> true;
            case ToolOrigin.Extension ignored -> true;
        };
    }

    /**
     * Returns whether a tool following standard MCP naming conventions ({@code mcp_<serverId>_*}
     * or {@code mcp.<serverId>.*}) is permitted by {@link #mcpServerIds()}.
     *
     * <p>An empty {@code mcpServerIds} set imposes no server-level restriction. Non-MCP tools
     * return {@code true} and remain governed by {@link #isToolAllowed(String)}.
     *
     * @deprecated Authoritative authorization must use {@link #permits(String, ToolOrigin)} or
     *     {@link #permits(AgentTool)} so custom MCP tool names cannot bypass server ceilings.
     */
    @Deprecated(forRemoval = false)
    public boolean isMcpToolAllowed(String toolName) {
        return isMcpToolAllowed(mcpServerIds, toolName);
    }

    /** Shared MCP server-prefix enforcement reused by both {@link RunProfile} and snapshots. */
    static boolean isMcpToolAllowed(Set<String> mcpServerIds, String toolName) {
        Objects.requireNonNull(toolName, "toolName");
        if (mcpServerIds.isEmpty()) {
            return true;
        }
        if (toolName.startsWith("mcp.")) {
            int nextDot = toolName.indexOf('.', 4);
            if (nextDot > 4) {
                return mcpServerIds.contains(toolName.substring(4, nextDot));
            }
            return true;
        }
        if (toolName.startsWith("mcp_")) {
            for (String serverId : mcpServerIds) {
                if (toolName.startsWith("mcp_" + sanitizeMcpSegment(serverId) + "_")) {
                    return true;
                }
            }
            return false;
        }
        return true;
    }

    /** Mirrors {@code McpToolAdapter}'s conservative ASCII identifier sanitization. */
    private static String sanitizeMcpSegment(String value) {
        StringBuilder sanitized = new StringBuilder(value.length());
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            sanitized.append(Character.isLetterOrDigit(character) && character < 128 ? character : '_');
        }
        return sanitized.toString();
    }
}
