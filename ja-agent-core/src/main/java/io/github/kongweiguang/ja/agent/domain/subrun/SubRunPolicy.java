/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.subrun;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable limits and tool permissions applied when spawning child runs.
 *
 * <p>An empty {@code allowedTools} set means the child inherits the parent tool set minus any
 * explicitly restricted tools; a non-empty set is an explicit allowlist.
 *
 * @author kongweiguang
 * @param maxDepth maximum child depth allowed, where zero disables child runs entirely
 * @param maxConcurrentChildren maximum active child runs per parent run
 * @param inheritAttachments whether child runs may inherit authorized parent attachments
 * @param allowedTools immutable tool allowlist; empty means inherit parent tools
 */
public record SubRunPolicy(
        int maxDepth,
        int maxConcurrentChildren,
        boolean inheritAttachments,
        Set<String> allowedTools) {
    /** Validates depth and concurrency bounds and defensively copies the tool allowlist. */
    public SubRunPolicy {
        if (maxDepth < 0) {
            throw JaException.invalidArgument("maxDepth cannot be negative");
        }
        if (maxConcurrentChildren < 0) {
            throw JaException.invalidArgument("maxConcurrentChildren cannot be negative");
        }
        if (maxDepth > 0 && maxConcurrentChildren < 1) {
            throw JaException.invalidArgument(
                    "maxConcurrentChildren must be at least 1 when maxDepth is positive");
        }
        Objects.requireNonNull(allowedTools, "allowedTools");
        allowedTools = Set.copyOf(allowedTools);
    }

    /** Returns the default policy: depth two, four concurrent children, no attachment inheritance. */
    public static SubRunPolicy defaults() {
        return new SubRunPolicy(2, 4, false, Set.of());
    }

    /** Returns the policy which rejects every child run attempt. */
    public static SubRunPolicy disabled() {
        return new SubRunPolicy(0, 0, false, Set.of());
    }

    /** Returns whether the named tool is permitted by this policy. */
    public boolean isToolAllowed(String toolName) {
        Objects.requireNonNull(toolName, "toolName");
        return allowedTools.isEmpty() || allowedTools.contains(toolName);
    }

    /**
     * Validates a proposed spawn against depth and concurrency limits before creating any child
     * state.
     *
     * @param nextDepth depth the child would occupy, starting at one for direct children
     * @param activeChildren number of currently active children for the same parent
     */
    public void validateSpawn(int nextDepth, int activeChildren) {
        if (nextDepth < 1) {
            throw JaException.invalidArgument("nextDepth must be at least 1");
        }
        if (activeChildren < 0) {
            throw JaException.invalidArgument("activeChildren cannot be negative");
        }
        if (nextDepth > maxDepth) {
            throw JaException.invalidArgument(
                    "Sub-run depth " + nextDepth + " exceeds maxDepth " + maxDepth);
        }
        if (activeChildren >= maxConcurrentChildren) {
            throw JaException.invalidArgument(
                    "Active child runs " + activeChildren
                            + " reached maxConcurrentChildren " + maxConcurrentChildren);
        }
    }
}
