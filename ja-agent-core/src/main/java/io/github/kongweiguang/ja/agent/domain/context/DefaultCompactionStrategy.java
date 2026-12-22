/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.context;

import io.github.kongweiguang.ja.agent.domain.session.CompactionDetails;
import io.github.kongweiguang.ja.agent.domain.session.CompactionPayload;
import io.github.kongweiguang.ja.agent.domain.session.EntryType;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionTree;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Policy-driven compaction orchestrating {@link CompactionPlanner}, {@link SummaryGenerator}, and
 * exact post-compaction token-gain validation.
 *
 * @author kongweiguang
 */
public final class DefaultCompactionStrategy implements CompactionStrategy {
    private final TokenEstimator tokenEstimator;
    private final SummaryGenerator summaryGenerator;
    private final ContextProjection contextProjection;
    private final CompactionPlanner planner;
    private final int maxSummaryInputTokens;

    /** Creates an offline deterministic strategy with Unicode-aware token estimation. */
    public DefaultCompactionStrategy() {
        this(new DefaultTokenEstimator(), SummaryGenerator.deterministic(), 0);
    }

    /** Creates a strategy with explicit estimation and summarization ports. */
    public DefaultCompactionStrategy(TokenEstimator tokenEstimator, SummaryGenerator summaryGenerator) {
        this(tokenEstimator, summaryGenerator, 0);
    }

    /**
     * Creates a strategy with an optional override for per-call summary input token budget.
     *
     * @param maxSummaryInputTokens explicit positive cap, or {@code 0} to derive from policy limits
     */
    public DefaultCompactionStrategy(
            TokenEstimator tokenEstimator, SummaryGenerator summaryGenerator, int maxSummaryInputTokens) {
        this.tokenEstimator = Objects.requireNonNull(tokenEstimator, "tokenEstimator");
        this.summaryGenerator = Objects.requireNonNull(summaryGenerator, "summaryGenerator");
        if (maxSummaryInputTokens < 0) {
            throw new IllegalArgumentException("maxSummaryInputTokens cannot be negative");
        }
        this.maxSummaryInputTokens = maxSummaryInputTokens;
        this.contextProjection = new ContextProjection();
        this.planner = new CompactionPlanner(contextProjection);
    }

    /** Compacts only at or above the policy threshold and only when the summary reduces tokens. */
    @Override
    public Optional<CompactionPayload> compact(SessionTree tree, ContextBudget budget) {
        return compact(tree, budget, CancellationToken.none());
    }

    /** Compacts below the automatic threshold when a safe cut yields a net token reduction. */
    @Override
    public Optional<CompactionPayload> compactNow(SessionTree tree, ContextBudget budget) {
        return compactNow(tree, budget, CancellationToken.none());
    }

    /** Compacts with an explicit cancellation token for model-backed summaries. */
    @Override
    public Optional<CompactionPayload> compact(
            SessionTree tree, ContextBudget budget, CancellationToken cancellation) {
        Objects.requireNonNull(tree, "tree");
        Objects.requireNonNull(budget, "budget");
        return unwrap(compact(
                tree,
                ContextPolicy.fromBudget(budget),
                CompactionRequest.threshold(),
                0L,
                estimateEffectiveTokens(tree),
                EstimateSource.HEURISTIC,
                cancellation));
    }

    /** Manually compacts with an explicit cancellation token for model-backed summaries. */
    @Override
    public Optional<CompactionPayload> compactNow(
            SessionTree tree, ContextBudget budget, CancellationToken cancellation) {
        Objects.requireNonNull(tree, "tree");
        Objects.requireNonNull(budget, "budget");
        return unwrap(compact(
                tree,
                ContextPolicy.fromBudget(budget),
                CompactionRequest.manual(),
                0L,
                estimateEffectiveTokens(tree),
                EstimateSource.HEURISTIC,
                cancellation));
    }

    /**
     * Plans a safe cut, summarizes removed history and any split-turn prefix, verifies strict net
     * token reduction using exact rendered wrapper overhead, and emits versioned boundary metadata.
     */
    @Override
    public CompactionResult compact(
            SessionTree tree,
            ContextPolicy policy,
            CompactionRequest request,
            long fixedRequestTokens,
            long currentEffectiveTokens,
            EstimateSource estimateSource,
            CancellationToken cancellation) {
        Objects.requireNonNull(tree, "tree");
        Objects.requireNonNull(policy, "policy");
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(estimateSource, "estimateSource");
        Objects.requireNonNull(cancellation, "cancellation");
        cancellation.throwIfCancelled();

        long startNanos = System.nanoTime();
        CompactionPlanner.PlanOutcome outcome = planner.plan(
                tree,
                policy,
                tokenEstimator,
                request.trigger(),
                fixedRequestTokens,
                currentEffectiveTokens,
                estimateSource);
        if (outcome instanceof CompactionPlanner.PlanOutcome.NoPlan noPlan) {
            return new CompactionResult.Skipped(
                    noPlan.reason(),
                    measureUsage(tree, policy, fixedRequestTokens, currentEffectiveTokens, estimateSource));
        }

        CompactionPlanner.CompactionPlan plan = ((CompactionPlanner.PlanOutcome.Planned) outcome).plan();
        int summaryInputBudget = resolveSummaryInputBudget(policy);
        SummaryInput summaryInput = new SummaryInput(
                plan.previousSummary(),
                plan.removedMessages(),
                plan.turnPrefixMessages(),
                request.customInstructions(),
                policy.maxSummaryTokens(),
                summaryInputBudget,
                plan.splitTurn());

        SummaryOutput output = Objects.requireNonNull(
                summaryGenerator.summarize(summaryInput, cancellation), "summaryGenerator output");
        cancellation.throwIfCancelled();

        long tokensAfter = measureTokensAfter(output.summary(), plan.retainedEntries(), fixedRequestTokens);
        if (tokensAfter >= plan.tokensBefore()) {
            return new CompactionResult.Skipped(
                    CompactionResult.SkipReason.NO_TOKEN_GAIN,
                    measureUsage(tree, policy, fixedRequestTokens, currentEffectiveTokens, estimateSource));
        }

        long durationMillis = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
        CompactionDetails details = new CompactionDetails(
                CompactionDetails.CURRENT_VERSION,
                request.trigger().name(),
                output.strategy(),
                plan.previousCompactionId(),
                plan.splitTurn(),
                plan.removedMessageCount(),
                plan.retainedMessageCount(),
                estimateSource.name(),
                durationMillis,
                request.customInstructions(),
                output.usage());
        CompactionPayload payload = new CompactionPayload(
                plan.firstKeptEntryId(), output.summary(), plan.tokensBefore(), tokensAfter, details);
        return new CompactionResult.Applied(plan.firstKeptEntryId(), payload, request.trigger());
    }

    /** Derives the summary call input token budget, clamping cleanly for tiny test policies. */
    private int resolveSummaryInputBudget(ContextPolicy policy) {
        if (maxSummaryInputTokens > 0) {
            return maxSummaryInputTokens;
        }
        long derived = policy.inputLimitTokens() - policy.maxSummaryTokens();
        if (derived <= 0L) {
            derived = Math.max(1L, policy.inputLimitTokens());
        }
        return (int) Math.min(Integer.MAX_VALUE, derived);
    }

    /**
     * Computes exact post-compaction tokens using the canonical summary wrapper format plus
     * retained message and attachment metadata budgets.
     */
    private long measureTokensAfter(
            String summary, List<SessionEntry> retainedEntries, long fixedRequestTokens) {
        long summaryTokens = tokenEstimator.estimate(
                ContextProjection.formatSummaryMessage(summary, Instant.EPOCH));
        long retainedTokens = 0L;
        for (SessionEntry entry : retainedEntries) {
            if (entry.type() != EntryType.MESSAGE) {
                continue;
            }
            Message message = ContextProjection.decodePersistedMessage(entry.payload(), null, false);
            retainedTokens = Math.addExact(retainedTokens, tokenEstimator.estimate(message));
            retainedTokens = Math.addExact(
                    retainedTokens, ContextProjection.estimateAttachmentTokens(entry, tokenEstimator));
        }
        return Math.addExact(
                Math.addExact(Math.max(0L, fixedRequestTokens), summaryTokens), retainedTokens);
    }

    /** Estimates current effective history tokens including prior summary and attachment metadata. */
    private long estimateEffectiveTokens(SessionTree tree) {
        ContextProjection.EffectiveHistory effective = contextProjection.effectiveHistory(tree);
        long total = effective.latestCompaction() == null
                ? 0L
                : tokenEstimator.estimate(ContextProjection.formatSummaryMessage(
                        effective.latestPayload().summary(), effective.latestCompaction().createdAt()));
        for (SessionEntry entry : effective.effectiveEntries()) {
            if (entry.type() != EntryType.MESSAGE) {
                continue;
            }
            Message message = ContextProjection.decodePersistedMessage(entry.payload(), null, false);
            total = Math.addExact(total, tokenEstimator.estimate(message));
            total = Math.addExact(
                    total, ContextProjection.estimateAttachmentTokens(entry, tokenEstimator));
        }
        return total;
    }

    /** Builds a {@link ContextUsage} snapshot for skipped compaction diagnostics. */
    private ContextUsage measureUsage(
            SessionTree tree,
            ContextPolicy policy,
            long fixedRequestTokens,
            long currentEffectiveTokens,
            EstimateSource estimateSource) {
        ContextProjection.EffectiveHistory effective = contextProjection.effectiveHistory(tree);
        long conversationTokens = effective.latestCompaction() == null
                ? 0L
                : tokenEstimator.estimate(ContextProjection.formatSummaryMessage(
                        effective.latestPayload().summary(), effective.latestCompaction().createdAt()));
        long toolObservationTokens = 0L;
        long attachmentTokens = 0L;
        for (SessionEntry entry : effective.effectiveEntries()) {
            if (entry.type() != EntryType.MESSAGE) {
                continue;
            }
            Message message = ContextProjection.decodePersistedMessage(entry.payload(), null, false);
            long msgTokens = tokenEstimator.estimate(message);
            long attachTokens = ContextProjection.estimateAttachmentTokens(entry, tokenEstimator);
            attachmentTokens = Math.addExact(attachmentTokens, attachTokens);
            if (message instanceof ToolResultMessage) {
                toolObservationTokens = Math.addExact(toolObservationTokens, msgTokens);
            } else {
                conversationTokens = Math.addExact(conversationTokens, msgTokens);
            }
        }
        long fixed = Math.max(0L, fixedRequestTokens);
        long estimatedInput = Math.addExact(
                Math.addExact(fixed, conversationTokens),
                Math.addExact(toolObservationTokens, attachmentTokens));
        long compactionCount = tree.activePath().stream()
                .filter(entry -> entry.type() == EntryType.COMPACTION)
                .count();
        String latestId = effective.latestCompaction() == null
                ? null
                : effective.latestCompaction().id();
        return new ContextUsage(
                fixed,
                0L,
                0L,
                conversationTokens,
                toolObservationTokens,
                attachmentTokens,
                estimatedInput,
                Math.max(0L, currentEffectiveTokens),
                policy.inputLimitTokens(),
                policy.triggerTokens(),
                policy.targetTokens(),
                policy.budget().contextWindowTokens(),
                policy.budget().outputReserveTokens(),
                estimateSource,
                latestId,
                compactionCount);
    }

    /** Converts the rich outcome back to the legacy optional payload contract. */
    private static Optional<CompactionPayload> unwrap(CompactionResult result) {
        return result instanceof CompactionResult.Applied applied
                ? Optional.of(applied.payload())
                : Optional.empty();
    }
}
