/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.suspension;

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
 * Immutable, nullable approval tightening constraints supplied by a profile or parent run.
 *
 * <p>Null timeouts mean "add no constraint" rather than "remove an existing timeout". Merging
 * therefore takes the shortest effective timeout on each layer, including default timeouts that
 * apply through {@link #timeoutFor(String)} instead of only comparing raw override maps.
 *
 * @author kongweiguang
 * @param timeout optional default approval timeout; strictly positive when present
 * @param toolTimeouts immutable per-tool timeout overrides
 * @param requiredTools immutable tools that always require approval
 * @param revision optional caller revision; blank values normalize to null
 */
public record ApprovalConstraints(
        Duration timeout,
        Map<String, Duration> toolTimeouts,
        Set<String> requiredTools,
        String revision) {
    private static final ApprovalConstraints NONE =
            new ApprovalConstraints(null, Map.of(), Set.of(), null);

    /** Validates durations and tool fields and freezes deterministic collection snapshots. */
    public ApprovalConstraints {
        if (timeout != null) {
            timeout = requirePositive(timeout, "timeout");
        }
        TreeMap<String, Duration> sortedTimeouts = new TreeMap<>();
        if (toolTimeouts != null) {
            toolTimeouts.forEach((toolName, toolTimeout) -> {
                String validatedName =
                        SuspensionValidation.requireToolField(toolName, "toolTimeouts key");
                sortedTimeouts.put(
                        validatedName,
                        requirePositive(toolTimeout, "toolTimeouts[" + validatedName + "]"));
            });
        }
        toolTimeouts = Collections.unmodifiableMap(new LinkedHashMap<>(sortedTimeouts));

        TreeSet<String> sortedTools = new TreeSet<>();
        if (requiredTools != null) {
            for (String toolName : requiredTools) {
                sortedTools.add(
                        SuspensionValidation.requireToolField(toolName, "requiredTools entry"));
            }
        }
        requiredTools = Collections.unmodifiableSet(new LinkedHashSet<>(sortedTools));
        revision = revision == null || revision.isBlank()
                ? null
                : SuspensionValidation.requireId(revision, "revision");
    }

    /** Returns the shared empty constraints instance. */
    public static ApprovalConstraints none() {
        return NONE;
    }

    /** Returns whether this instance adds no timeout, tool, or revision constraint. */
    public boolean isEmpty() {
        return timeout == null
                && toolTimeouts.isEmpty()
                && requiredTools.isEmpty()
                && revision == null;
    }

    /** Returns the tool override when present, otherwise the nullable default timeout. */
    public Duration timeoutFor(String toolName) {
        Objects.requireNonNull(toolName, "toolName");
        Duration override = toolTimeouts.get(toolName);
        return override != null ? override : timeout;
    }

    /**
     * Merges two constraint layers without allowing either layer to widen the other.
     *
     * <p>Null and empty layers are identities. For non-empty layers, every effective tool timeout
     * is resolved before taking the minimum, and the revision is a canonical SHA-256 digest of
     * both source revisions plus the merged effective fields. The digest is always 71 characters,
     * within the suspension identity limit, and is independent of map/set iteration order.
     */
    public static ApprovalConstraints merge(ApprovalConstraints a, ApprovalConstraints b) {
        ApprovalConstraints left = a == null ? NONE : a;
        ApprovalConstraints right = b == null ? NONE : b;
        if (left.isEmpty() && right.isEmpty()) {
            return NONE;
        }
        if (left.isEmpty()) {
            return right;
        }
        if (right.isEmpty()) {
            return left;
        }

        Duration timeout = min(left.timeout, right.timeout);
        TreeSet<String> toolNames = new TreeSet<>();
        toolNames.addAll(left.toolTimeouts.keySet());
        toolNames.addAll(right.toolTimeouts.keySet());
        TreeMap<String, Duration> mergedTimeouts = new TreeMap<>();
        for (String toolName : toolNames) {
            Duration leftTimeout = left.timeoutFor(toolName);
            Duration rightTimeout = right.timeoutFor(toolName);
            Duration merged = min(leftTimeout, rightTimeout);
            if (merged != null) {
                mergedTimeouts.put(toolName, merged);
            }
        }
        TreeSet<String> requiredTools = new TreeSet<>(left.requiredTools);
        requiredTools.addAll(right.requiredTools);
        String revision = revisionDigest(
                left.revision,
                right.revision,
                timeout,
                mergedTimeouts,
                requiredTools);
        return new ApprovalConstraints(timeout, mergedTimeouts, requiredTools, revision);
    }

    /** Creates a fluent builder for optional approval constraints. */
    public static Builder builder() {
        return new Builder();
    }

    /** Returns the shorter non-null duration, or null when both layers are unconstrained. */
    private static Duration min(Duration left, Duration right) {
        if (left == null) {
            return right;
        }
        if (right == null) {
            return left;
        }
        return right.compareTo(left) < 0 ? right : left;
    }

    /** Rejects null, zero, and negative durations at the value-object boundary. */
    private static Duration requirePositive(Duration value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException(name + " must be positive");
        }
        return value;
    }

    /** Digests fixed-order, length-prefixed fields so revisions cannot collide via delimiters. */
    private static String revisionDigest(
            String leftRevision,
            String rightRevision,
            Duration timeout,
            Map<String, Duration> toolTimeouts,
            Set<String> requiredTools) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            writeString(digest, "ja-approval-constraints:merge:v1");
            String firstRevision = leftRevision;
            String secondRevision = rightRevision;
            if (firstRevision != null
                    && (secondRevision == null || firstRevision.compareTo(secondRevision) > 0)) {
                firstRevision = rightRevision;
                secondRevision = leftRevision;
            }
            writeString(digest, firstRevision);
            writeString(digest, secondRevision);
            writeString(digest, timeout == null ? null : timeout.toString());
            writeInt(digest, toolTimeouts.size());
            for (Map.Entry<String, Duration> entry : new TreeMap<>(toolTimeouts).entrySet()) {
                writeString(digest, entry.getKey());
                writeString(digest, entry.getValue().toString());
            }
            writeInt(digest, requiredTools.size());
            for (String toolName : new TreeSet<>(requiredTools)) {
                writeString(digest, toolName);
            }
            return "sha256:" + HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is unavailable", error);
        }
    }

    /** Writes one nullable UTF-8 string with an explicit presence marker and byte length. */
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

    /** Writes a fixed-width integer used for collection framing. */
    private static void writeInt(MessageDigest digest, int value) {
        digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(value).array());
    }

    /**
     * Mutable builder whose validation is centralized in {@link ApprovalConstraints} at build time.
     *
     * @author kongweiguang
     */
    public static final class Builder {
        private Duration timeout;
        private final Map<String, Duration> toolTimeouts = new LinkedHashMap<>();
        private final Set<String> requiredTools = new LinkedHashSet<>();
        private String revision;

        private Builder() {
        }

        /** Sets the optional default timeout; null leaves the layer unconstrained. */
        public Builder timeout(Duration timeout) {
            this.timeout = timeout;
            return this;
        }

        /** Replaces all per-tool overrides; null clears the overrides. */
        public Builder toolTimeouts(Map<String, Duration> toolTimeouts) {
            this.toolTimeouts.clear();
            if (toolTimeouts != null) {
                this.toolTimeouts.putAll(toolTimeouts);
            }
            return this;
        }

        /** Adds or replaces one per-tool override. */
        public Builder toolTimeout(String toolName, Duration timeout) {
            this.toolTimeouts.put(toolName, timeout);
            return this;
        }

        /** Replaces the required-tool set; null clears it. */
        public Builder requiredTools(Set<String> requiredTools) {
            this.requiredTools.clear();
            if (requiredTools != null) {
                this.requiredTools.addAll(requiredTools);
            }
            return this;
        }

        /** Adds one tool that must require approval. */
        public Builder requireTool(String toolName) {
            this.requiredTools.add(toolName);
            return this;
        }

        /** Sets an optional caller revision; blank values normalize to null when built. */
        public Builder revision(String revision) {
            this.revision = revision;
            return this;
        }

        /** Builds an immutable validated constraints snapshot. */
        public ApprovalConstraints build() {
            return new ApprovalConstraints(timeout, toolTimeouts, requiredTools, revision);
        }
    }
}
