/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.suspension;

import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable approval policy controlling default and per-tool request timeouts, tool approval
 * requirements, safe argument projection, and policy revision identity.
 *
 * @author kongweiguang
 * @param timeout default positive lifetime applied to newly created approval items
 * @param argumentProjector projector producing safe argument summaries
 * @param policyRevision persisted policy revision used to detect stale suspensions after policy updates
 * @param toolTimeouts immutable per-tool timeout overrides taking precedence over {@code timeout}
 * @param requiredTools immutable tool names that always require approval even if their tool flag is unset
 */
public record ApprovalPolicy(
        Duration timeout,
        ApprovalArgumentProjector argumentProjector,
        String policyRevision,
        Map<String, Duration> toolTimeouts,
        Set<String> requiredTools) {
    /** Validates positive timeouts, projector port, bounded revision identity, and defensive copies. */
    public ApprovalPolicy {
        timeout = requirePositive(timeout, "timeout");
        Objects.requireNonNull(argumentProjector, "argumentProjector");
        policyRevision = SuspensionValidation.requireId(policyRevision, "policyRevision");
        Objects.requireNonNull(toolTimeouts, "toolTimeouts");
        Objects.requireNonNull(requiredTools, "requiredTools");

        LinkedHashMap<String, Duration> timeoutCopy = new LinkedHashMap<>();
        toolTimeouts.forEach((toolName, toolTimeout) -> {
            String validatedName = SuspensionValidation.requireToolField(toolName, "toolTimeouts key");
            timeoutCopy.put(validatedName, requirePositive(toolTimeout, "toolTimeouts[" + validatedName + "]"));
        });
        toolTimeouts = Collections.unmodifiableMap(timeoutCopy);

        LinkedHashSet<String> requiredCopy = new LinkedHashSet<>();
        for (String toolName : requiredTools) {
            requiredCopy.add(SuspensionValidation.requireToolField(toolName, "requiredTools entry"));
        }
        requiredTools = Collections.unmodifiableSet(requiredCopy);
    }

    /** Creates a policy without per-tool timeout overrides or extra required-approval tool names. */
    public ApprovalPolicy(
            Duration timeout,
            ApprovalArgumentProjector argumentProjector,
            String policyRevision) {
        this(timeout, argumentProjector, policyRevision, Map.of(), Set.of());
    }

    /** Returns the default 24-hour policy using the strict metadata-only argument projector. */
    public static ApprovalPolicy defaults() {
        return new ApprovalPolicy(
                Duration.ofHours(24),
                DefaultApprovalArgumentProjector.strictDefault(),
                "v1",
                Map.of(),
                Set.of());
    }

    /** Returns the effective timeout for {@code toolName}, falling back to the policy default. */
    public Duration timeoutFor(String toolName) {
        Objects.requireNonNull(toolName, "toolName");
        Duration override = toolTimeouts.get(toolName);
        return override != null ? override : timeout;
    }

    /** Returns whether {@code toolName} is explicitly forced to require approval by this policy. */
    public boolean requiresApproval(String toolName) {
        Objects.requireNonNull(toolName, "toolName");
        return requiredTools.contains(toolName);
    }

    /** Returns whether {@code tool} requires approval via either its declared flags or this policy. */
    public boolean requiresApproval(AgentTool tool) {
        Objects.requireNonNull(tool, "tool");
        String toolName = Objects.requireNonNull(tool.definition(), "tool.definition").name();
        return tool.flags().requiresApproval() || requiredTools.contains(toolName);
    }

    /** Rejects null, zero, or negative durations so every approval deadline moves strictly forward. */
    private static Duration requirePositive(Duration value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException(name + " must be positive");
        }
        return value;
    }
}
