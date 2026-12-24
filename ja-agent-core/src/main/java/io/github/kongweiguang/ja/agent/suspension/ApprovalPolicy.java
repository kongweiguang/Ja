/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.suspension;

import io.github.kongweiguang.ja.agent.tool.AgentTool;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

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

    /**
     * Returns a policy narrowed by {@code constraints}, or this exact instance for an empty layer.
     *
     * <p>The runtime argument projector is always retained as a non-negotiable floor. Effective
     * tool timeouts are resolved on both layers before taking the minimum, so a shorter default
     * cannot be bypassed by a longer per-tool override on the other layer. The new revision is a
     * deterministic SHA-256 digest of the base revision, constraint revision, raw and effective
     * timeouts/tool sets; even a constraint edit with a null caller revision changes identity.
     */
    public ApprovalPolicy tighten(ApprovalConstraints constraints) {
        if (constraints == null || constraints.isEmpty()) {
            return this;
        }

        Duration effectiveTimeout = min(timeout, constraints.timeout());
        TreeSet<String> toolNames = new TreeSet<>();
        toolNames.addAll(toolTimeouts.keySet());
        toolNames.addAll(constraints.toolTimeouts().keySet());
        TreeMap<String, Duration> effectiveToolTimeouts = new TreeMap<>();
        for (String toolName : toolNames) {
            Duration baseTimeout = timeoutFor(toolName);
            Duration constraintTimeout = constraints.timeoutFor(toolName);
            Duration effective = min(baseTimeout, constraintTimeout);
            if (effective != null) {
                effectiveToolTimeouts.put(toolName, effective);
            }
        }
        TreeSet<String> effectiveRequiredTools = new TreeSet<>(requiredTools);
        effectiveRequiredTools.addAll(constraints.requiredTools());
        String tightenedRevision = tightenedRevision(
                constraints, effectiveTimeout, effectiveToolTimeouts, effectiveRequiredTools);
        return new ApprovalPolicy(
                effectiveTimeout,
                argumentProjector,
                tightenedRevision,
                effectiveToolTimeouts,
                effectiveRequiredTools);
    }

    /** Returns the shorter non-null duration without treating null as an unlimited override. */
    private static Duration min(Duration left, Duration right) {
        if (left == null) {
            return right;
        }
        if (right == null) {
            return left;
        }
        return right.compareTo(left) < 0 ? right : left;
    }

    /** Builds a bounded canonical revision over normalized raw and effective policy fields. */
    private String tightenedRevision(
            ApprovalConstraints constraints,
            Duration effectiveTimeout,
            Map<String, Duration> effectiveToolTimeouts,
            Set<String> effectiveRequiredTools) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            writeString(digest, "ja-approval-policy:tighten:v1");
            writeString(digest, policyRevision);
            writeString(digest, constraints.revision());
            writeString(digest, timeout.toString());
            writeString(digest, constraints.timeout() == null ? null : constraints.timeout().toString());
            writeString(digest, effectiveTimeout == null ? null : effectiveTimeout.toString());
            writeDurationMap(digest, toolTimeouts);
            writeDurationMap(digest, constraints.toolTimeouts());
            writeDurationMap(digest, effectiveToolTimeouts);
            writeStrings(digest, requiredTools);
            writeStrings(digest, constraints.requiredTools());
            writeStrings(digest, effectiveRequiredTools);
            return "sha256:" + HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is unavailable", error);
        }
    }

    /** Writes a sorted duration map with explicit collection framing. */
    private static void writeDurationMap(MessageDigest digest, Map<String, Duration> values) {
        writeInt(digest, values.size());
        for (Map.Entry<String, Duration> entry : new TreeMap<>(values).entrySet()) {
            writeString(digest, entry.getKey());
            writeString(digest, entry.getValue().toString());
        }
    }

    /** Writes a sorted string set with explicit collection framing. */
    private static void writeStrings(MessageDigest digest, Set<String> values) {
        writeInt(digest, values.size());
        for (String value : new TreeSet<>(values)) {
            writeString(digest, value);
        }
    }

    /** Writes one nullable UTF-8 string using presence and byte-length framing. */
    private static void writeString(MessageDigest digest, String value) {
        if (value == null) {
            digest.update((byte) 0);
            return;
        }
        digest.update((byte) 1);
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
        digest.update(bytes);
    }

    /** Writes a fixed-width collection size. */
    private static void writeInt(MessageDigest digest, int value) {
        digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(value).array());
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
