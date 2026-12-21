/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.tool;

import java.util.Objects;

/**
 * Immutable execution and context-management capabilities declared by a tool.
 *
 * @author kongweiguang
 * @param readOnly whether the tool only reads state
 * @param concurrencySafe whether independent calls may run concurrently
 * @param evictable whether old results may be evicted from context
 * @param prunable whether large output may be truncated for model consumption
 * @param requiresApproval whether an approval guardrail is required
 * @param returnDirect whether a completed batch may return directly to the caller
 * @param replayPolicy automatic replay safety policy
 */
public record ToolFlags(
        boolean readOnly,
        boolean concurrencySafe,
        boolean evictable,
        boolean prunable,
        boolean requiresApproval,
        boolean returnDirect,
        ReplayPolicy replayPolicy) {
    /** Rejects an incomplete policy declaration. */
    public ToolFlags {
        Objects.requireNonNull(replayPolicy, "replayPolicy");
    }

    /** Returns conservative defaults: parallel-safe and prunable, but not read-only or auto-approved. */
    public static ToolFlags defaults() {
        return new ToolFlags(false, true, true, true, false, false, ReplayPolicy.NEVER);
    }

    /** Creates a builder initialized with the default flags. */
    public static Builder builder() {
        return new Builder();
    }

    /** Creates a builder initialized from this immutable value. */
    public Builder toBuilder() {
        return new Builder()
                .readOnly(readOnly)
                .concurrencySafe(concurrencySafe)
                .evictable(evictable)
                .prunable(prunable)
                .requiresApproval(requiresApproval)
                .returnDirect(returnDirect)
                .replayPolicy(replayPolicy);
    }

    /**
     * Builder for tool capabilities.
     *
     * @author kongweiguang
     */
    public static final class Builder {
        private boolean readOnly;
        private boolean concurrencySafe = true;
        private boolean evictable = true;
        private boolean prunable = true;
        private boolean requiresApproval;
        private boolean returnDirect;
        private ReplayPolicy replayPolicy = ReplayPolicy.NEVER;

        /** Sets whether the tool only reads state. */
        public Builder readOnly(boolean value) {
            readOnly = value;
            return this;
        }

        /** Sets whether independent calls may run concurrently. */
        public Builder concurrencySafe(boolean value) {
            concurrencySafe = value;
            return this;
        }

        /** Sets whether old results may be evicted. */
        public Builder evictable(boolean value) {
            evictable = value;
            return this;
        }

        /** Sets whether large output may be pruned for the model. */
        public Builder prunable(boolean value) {
            prunable = value;
            return this;
        }

        /** Sets whether explicit approval is required. */
        public Builder requiresApproval(boolean value) {
            requiresApproval = value;
            return this;
        }

        /** Sets whether a complete batch may return directly. */
        public Builder returnDirect(boolean value) {
            returnDirect = value;
            return this;
        }

        /** Sets the automatic replay policy. */
        public Builder replayPolicy(ReplayPolicy value) {
            replayPolicy = value;
            return this;
        }

        /** Builds an immutable flags snapshot. */
        public ToolFlags build() {
            return new ToolFlags(
                    readOnly,
                    concurrencySafe,
                    evictable,
                    prunable,
                    requiresApproval,
                    returnDirect,
                    replayPolicy);
        }
    }
}
