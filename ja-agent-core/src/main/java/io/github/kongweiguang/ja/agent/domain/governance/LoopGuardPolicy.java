/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.governance;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import java.util.Objects;
import java.util.Set;

/**
 * Configuration governing repeated-call and consecutive-failure loop detection.
 *
 * <p>Interactive wait tools such as {@code ask_user} and {@code wait_subtasks} are exempt by
 * default so legitimate human or child-run waits are never misclassified as stuck loops.
 *
 * @author kongweiguang
 * @param enabled whether loop detection is active
 * @param windowSize sliding window size of recent tool observations inspected for loops
 * @param repeatThreshold repeated identical call threshold before escalation
 * @param consecutiveFailureThreshold consecutive tool failure threshold before escalation
 * @param exemptTools immutable tool names excluded from loop detection
 */
public record LoopGuardPolicy(
        boolean enabled,
        int windowSize,
        int repeatThreshold,
        int consecutiveFailureThreshold,
        Set<String> exemptTools) {
    private static final Set<String> DEFAULT_EXEMPT_TOOLS = Set.of("ask_user", "wait_subtasks");
    private static final LoopGuardPolicy DEFAULTS =
            new LoopGuardPolicy(true, 8, 3, 3, DEFAULT_EXEMPT_TOOLS);
    private static final LoopGuardPolicy DISABLED =
            new LoopGuardPolicy(false, 0, 0, 0, Set.of());

    /** Validates thresholds (positive when enabled, non-negative otherwise) and copies exemptions. */
    public LoopGuardPolicy {
        Objects.requireNonNull(exemptTools, "exemptTools");
        exemptTools = Set.copyOf(exemptTools);
        validateThreshold(enabled, windowSize, "windowSize");
        validateThreshold(enabled, repeatThreshold, "repeatThreshold");
        validateThreshold(enabled, consecutiveFailureThreshold, "consecutiveFailureThreshold");
    }

    /** Returns the default loop guard policy with window 8, thresholds 3, and wait tools exempt. */
    public static LoopGuardPolicy defaults() {
        return DEFAULTS;
    }

    /** Returns a disabled loop guard policy. */
    public static LoopGuardPolicy disabled() {
        return DISABLED;
    }

    /** Returns whether the named tool is exempt from loop detection. */
    public boolean isExempt(String toolName) {
        Objects.requireNonNull(toolName, "toolName");
        return exemptTools.contains(toolName);
    }

    private static void validateThreshold(boolean enabled, int value, String fieldName) {
        if (enabled && value <= 0) {
            throw JaException.invalidArgument(fieldName + " must be positive when enabled");
        }
        if (value < 0) {
            throw JaException.invalidArgument(fieldName + " cannot be negative");
        }
    }
}
