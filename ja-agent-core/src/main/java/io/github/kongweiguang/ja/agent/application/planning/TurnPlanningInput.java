/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application.planning;

import io.github.kongweiguang.ja.agent.domain.context.PromptSection;
import io.github.kongweiguang.ja.agent.domain.middleware.ContextContribution;
import io.github.kongweiguang.ja.agent.domain.profile.RunProfileSnapshot;
import io.github.kongweiguang.ja.agent.domain.run.TurnContext;
import io.github.kongweiguang.ja.agent.domain.session.SessionReadView;
import io.github.kongweiguang.ja.agent.domain.tool.ToolCatalog;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.model.ResponseFormat;
import io.github.kongweiguang.ja.ai.domain.model.ToolChoice;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import java.util.List;
import java.util.Objects;

/**
 * Immutable per-turn input supplied to {@link RequestPlanner#prepare(TurnPlanningInput)}.
 *
 * <p>Keeping {@code cachedContributions} nullable lets the planner distinguish an initial turn plan
 * (collect once from external contributors) from a compaction replan (reuse the exact cached list
 * without re-invoking contributors).
 *
 * @author kongweiguang
 * @param turnContext owning turn and run identity snapshot
 * @param profile frozen run profile snapshot enforcing monotonic permission ceilings
 * @param readView single-transaction active-path view with effective compaction boundary
 * @param toolCatalog live tool catalog snapshot available for intersection with profile and turn limits
 * @param baseSystemPrompt stable leading system prompt text; null normalizes to empty string
 * @param promptSections stable named prompt sections placed in the cached prefix
 * @param cachedContributions nullable cached contributions from earlier in the same turn; when
 *     non-null they are reused verbatim without invoking external contributors
 * @param responseFormat optional structured-output JSON Schema format
 * @param toolChoice optional tool selection mode; defaults to automatic when null
 * @param temperature optional sampling temperature
 * @param maxTokens optional explicit output token cap
 * @param outputSchemaTokens estimated tokens consumed by structured output schema constraints
 * @param cancellation cooperative cancellation token; null normalizes to {@link CancellationToken#none()}
 */
public record TurnPlanningInput(
        TurnContext turnContext,
        RunProfileSnapshot profile,
        SessionReadView readView,
        ToolCatalog toolCatalog,
        String baseSystemPrompt,
        List<PromptSection> promptSections,
        List<ContextContribution> cachedContributions,
        ResponseFormat responseFormat,
        ToolChoice toolChoice,
        Double temperature,
        Integer maxTokens,
        long outputSchemaTokens,
        CancellationToken cancellation) {
    /** Validates required references, numeric bounds, and freezes collection snapshots. */
    public TurnPlanningInput {
        Objects.requireNonNull(turnContext, "turnContext");
        Objects.requireNonNull(profile, "profile");
        Objects.requireNonNull(readView, "readView");
        Objects.requireNonNull(toolCatalog, "toolCatalog");
        baseSystemPrompt = baseSystemPrompt == null ? "" : baseSystemPrompt;
        promptSections = promptSections == null ? List.of() : List.copyOf(promptSections);
        cachedContributions = cachedContributions == null ? null : List.copyOf(cachedContributions);
        if (temperature != null && (!Double.isFinite(temperature) || temperature < 0.0)) {
            throw JaException.invalidArgument("temperature must be finite and non-negative");
        }
        if (maxTokens != null && maxTokens <= 0) {
            throw JaException.invalidArgument("maxTokens must be positive");
        }
        if (outputSchemaTokens < 0L) {
            throw new IllegalArgumentException("outputSchemaTokens cannot be negative");
        }
        cancellation = cancellation == null ? CancellationToken.none() : cancellation;
    }
}
