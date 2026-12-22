/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.profile;

import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.PromptCachePolicy;
import io.github.kongweiguang.ja.ai.domain.model.ThinkingLevel;
import java.util.Objects;
import java.util.Set;

/**
 * Per-turn planning decision narrowing model selection, visible tools, instructions, reasoning
 * effort, and prompt-caching intent within the run's frozen {@link RunProfileSnapshot}.
 *
 * <p>Empty {@code visibleTools} means all tools already allowed by the profile and runtime
 * intersection remain visible for the turn.
 *
 * @author kongweiguang
 * @param selectedModel candidate model selected for this turn
 * @param visibleTools immutable narrowed tool allowlist; empty means all allowed tools
 * @param turnInstruction optional dynamic instruction appended to the turn suffix; blank normalizes to null
 * @param thinkingLevel reasoning effort requested for this turn
 * @param cachePolicy prompt-caching policy requested for this turn
 */
public record TurnPlan(
        ModelRef selectedModel,
        Set<String> visibleTools,
        String turnInstruction,
        ThinkingLevel thinkingLevel,
        PromptCachePolicy cachePolicy) {
    /** Validates required turn parameters and copies visible tool names defensively. */
    public TurnPlan {
        Objects.requireNonNull(selectedModel, "selectedModel");
        visibleTools = RunProfile.copyNonBlankSet(visibleTools, "visibleTools");
        turnInstruction = RunProfile.normalizeOptional(turnInstruction);
        Objects.requireNonNull(thinkingLevel, "thinkingLevel");
        Objects.requireNonNull(cachePolicy, "cachePolicy");
    }

    /** Returns whether the named tool remains visible under this turn plan. */
    public boolean isToolVisible(String toolName) {
        Objects.requireNonNull(toolName, "toolName");
        return visibleTools.isEmpty() || visibleTools.contains(toolName);
    }
}
