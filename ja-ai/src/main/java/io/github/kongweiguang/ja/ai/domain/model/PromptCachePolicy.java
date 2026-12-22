/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.model;

import java.util.Objects;

/**
 * Provider-neutral prompt caching intent carried on every {@link CompletionRequest}.
 *
 * <p>Adapters map the policy to their native protocol hints (for example, Anthropic cache
 * breakpoints or OpenAI cache keys and retention) while keeping tool permission boundaries strictly
 * ahead of cache hit optimization.
 *
 * @author kongweiguang
 * @param mode caching strategy mode
 * @param cacheKey optional caller-supplied routing key normalized to null when blank
 * @param retention optional retention window hint (such as {@code "5m"} or {@code "1h"})
 * @param cacheSystemPrompt whether the stable system prompt prefix should be cached
 * @param cacheTools whether the tool definition block should be cached
 * @param cacheHistoryBreakpoint whether a breakpoint should be placed on conversation history
 */
public record PromptCachePolicy(
        Mode mode,
        String cacheKey,
        String retention,
        boolean cacheSystemPrompt,
        boolean cacheTools,
        boolean cacheHistoryBreakpoint) {
    private static final PromptCachePolicy OFF =
            new PromptCachePolicy(Mode.OFF, null, null, false, false, false);

    /**
     * Validates non-null mode, normalizes blank string hints to null, and forces cache flags off
     * when {@link Mode#OFF} is selected so disabled policies remain semantically unambiguous.
     */
    public PromptCachePolicy {
        Objects.requireNonNull(mode, "mode");
        cacheKey = normalizeOptional(cacheKey);
        retention = normalizeOptional(retention);
        if (mode == Mode.OFF) {
            cacheSystemPrompt = false;
            cacheTools = false;
            cacheHistoryBreakpoint = false;
        }
    }

    /** Returns the shared disabled caching policy. */
    public static PromptCachePolicy off() {
        return OFF;
    }

    /**
     * Creates an automatic prefix caching policy suitable for providers supporting cache keys
     * without explicit content breakpoints.
     */
    public static PromptCachePolicy auto(String cacheKey) {
        return new PromptCachePolicy(Mode.AUTO, cacheKey, null, true, true, false);
    }

    /**
     * Creates a short-lived breakpoint caching policy for stable system prompts, tools, and
     * conversation history prefixes.
     */
    public static PromptCachePolicy ephemeral(String cacheKey) {
        return new PromptCachePolicy(Mode.EPHEMERAL, cacheKey, null, true, true, true);
    }

    /**
     * Creates an extended-retention breakpoint caching policy using the provider's retention window
     * hint.
     */
    public static PromptCachePolicy extended(String cacheKey, String retention) {
        return new PromptCachePolicy(Mode.EXTENDED, cacheKey, retention, true, true, true);
    }

    /** Returns whether any caching behavior is enabled for this request. */
    public boolean isEnabled() {
        return mode != Mode.OFF;
    }

    /** Trims optional policy hints and converts blank values to null. */
    private static String normalizeOptional(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.strip();
    }

    /**
     * Supported prompt-cache modes ordered from disabled to explicit extended retention.
     *
     * @author kongweiguang
     */
    public enum Mode {
        /** Disables prompt caching hints. */
        OFF,
        /** Uses provider-managed automatic prefix caching with an optional routing key. */
        AUTO,
        /** Emits ephemeral cache breakpoints for the current interaction window. */
        EPHEMERAL,
        /** Emits cache breakpoints with an extended retention window hint. */
        EXTENDED
    }
}
