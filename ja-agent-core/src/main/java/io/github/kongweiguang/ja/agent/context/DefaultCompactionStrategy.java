/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.context;

import io.github.kongweiguang.ja.agent.profile.BudgetReserver;
import io.github.kongweiguang.ja.agent.session.EntryType;
import io.github.kongweiguang.ja.agent.session.SessionConflictException;
import io.github.kongweiguang.ja.agent.session.SessionEntry;
import io.github.kongweiguang.ja.agent.session.SessionTree;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.model.Message;
import io.github.kongweiguang.ja.ai.model.Usage;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Policy-driven compaction orchestrating {@link CompactionPlanner}, {@link SummaryGenerator}, and
 * exact post-compaction token-gain validation.
 *
 * <p>All terminal paths return a {@link CompactionOutcome} carrying consumed summary usage and
 * elapsed duration so callers can settle budgets and close observations uniformly.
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

    /**
     * Returns the configured {@link SummaryGenerator} so startup validation can inspect any
     * model-backed summary route without reflection.
     *
     * @return configured summary generator
     */
    public SummaryGenerator summaryGenerator() {
        return summaryGenerator;
    }

    /**
     * Plans a safe cut, summarizes removed history and any split-turn prefix, verifies strict net
     * token reduction using exact rendered wrapper overhead, and emits versioned boundary metadata.
     */
    @Override
    public CompactionOutcome compact(
            SessionTree tree,
            ContextPolicy policy,
            CompactionRequest request,
            long fixedRequestTokens,
            long currentEffectiveTokens,
            EstimateSource estimateSource,
            CancellationToken cancellation) {
        return compact(
                tree,
                policy,
                request,
                fixedRequestTokens,
                currentEffectiveTokens,
                estimateSource,
                null,
                cancellation);
    }

    /**
     * Plans a safe cut, summarizes removed history and any split-turn prefix with optional
     * model-aware budget reservation, verifies strict net token reduction, and emits metadata.
     *
     * <p>Propagates {@link JaErrorCode#BUDGET_EXCEEDED} and {@link JaErrorCode#NETWORK_TIMEOUT}
     * directly so strict pricing, deadline, and TTFT bounds fail fast instead of degrading silently.
     */
    @Override
    public CompactionOutcome compact(
            SessionTree tree,
            ContextPolicy policy,
            CompactionRequest request,
            long fixedRequestTokens,
            long currentEffectiveTokens,
            EstimateSource estimateSource,
            BudgetReserver budgetReserver,
            CancellationToken cancellation) {
        return compact(
                tree,
                policy,
                request,
                fixedRequestTokens,
                currentEffectiveTokens,
                estimateSource,
                budgetReserver,
                null,
                null,
                cancellation);
    }

    /**
     * Plans a safe cut, forwards {@code budgetReserver}, {@code deadline}, and {@code ttftTimeout}
     * into {@link SummaryGenerator}, verifies strict net token reduction, and emits metadata.
     *
     * <p>Never swallows {@link JaErrorCode#BUDGET_EXCEEDED}, {@link JaErrorCode#NETWORK_TIMEOUT},
     * or {@link JaErrorCode#CANCELLED} into skipped/fallback outcomes so deadline expiration,
     * TTFT watchdogs, and cancellations terminate promptly with their authoritative status.
     */
    @Override
    public CompactionOutcome compact(
            SessionTree tree,
            ContextPolicy policy,
            CompactionRequest request,
            long fixedRequestTokens,
            long currentEffectiveTokens,
            EstimateSource estimateSource,
            BudgetReserver budgetReserver,
            Instant deadline,
            Duration ttftTimeout,
            CancellationToken cancellation) {
        Objects.requireNonNull(tree, "tree");
        Objects.requireNonNull(policy, "policy");
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(estimateSource, "estimateSource");
        Objects.requireNonNull(cancellation, "cancellation");

        long startNanos = System.nanoTime();
        if (cancellation.isCancelled()) {
            return CompactionOutcome.cancelled(
                    cancellation.reason(), Usage.ZERO, elapsedSince(startNanos));
        }

        CompactionPlanner.PlanOutcome planOutcome = planner.plan(
                tree,
                policy,
                tokenEstimator,
                request.trigger(),
                fixedRequestTokens,
                currentEffectiveTokens,
                estimateSource);
        if (planOutcome instanceof CompactionPlanner.PlanOutcome.NoPlan noPlan) {
            return CompactionOutcome.skipped(
                    noPlan.reason(), Usage.ZERO, elapsedSince(startNanos));
        }

        CompactionPlanner.CompactionPlan plan =
                ((CompactionPlanner.PlanOutcome.Planned) planOutcome).plan();
        int summaryInputBudget = resolveSummaryInputBudget(policy);
        SummaryInput summaryInput = new SummaryInput(
                plan.previousSummary(),
                plan.removedMessages(),
                plan.turnPrefixMessages(),
                request.customInstructions(),
                policy.maxSummaryTokens(),
                summaryInputBudget,
                plan.splitTurn());

        SummaryOutput output;
        try {
            output = Objects.requireNonNull(
                    summaryGenerator.summarize(
                            summaryInput, budgetReserver, deadline, ttftTimeout, cancellation),
                    "summaryGenerator output");
        } catch (SessionConflictException conflict) {
            throw conflict;
        } catch (JaException error) {
            Duration elapsed = elapsedSince(startNanos);
            if (error.errorCode() == JaErrorCode.CANCELLED) {
                return CompactionOutcome.cancelled(error.getMessage(), Usage.ZERO, elapsed);
            }
            if (error.errorCode() == JaErrorCode.BUDGET_EXCEEDED
                    || error.errorCode() == JaErrorCode.NETWORK_TIMEOUT) {
                throw error;
            }
            return CompactionOutcome.failed(error.getMessage(), Usage.ZERO, elapsed);
        } catch (RuntimeException error) {
            return CompactionOutcome.failed(
                    error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage(),
                    Usage.ZERO,
                    elapsedSince(startNanos));
        }

        if (cancellation.isCancelled()) {
            return CompactionOutcome.cancelled(
                    cancellation.reason(), output.usage(), elapsedSince(startNanos));
        }

        long tokensAfter = measureTokensAfter(output.summary(), plan.retainedEntries(), fixedRequestTokens);
        Duration elapsed = elapsedSince(startNanos);
        if (tokensAfter >= plan.tokensBefore()) {
            // Preserve summary token usage even when the resulting summary yields no context savings.
            return CompactionOutcome.skipped(
                    CompactionOutcome.SkipReason.NO_TOKEN_GAIN, output.usage(), elapsed);
        }

        CompactionDetails details = new CompactionDetails(
                CompactionDetails.CURRENT_VERSION,
                request.trigger().name(),
                output.strategy(),
                plan.previousCompactionId(),
                plan.splitTurn(),
                plan.removedMessageCount(),
                plan.retainedMessageCount(),
                estimateSource.name(),
                elapsed.toMillis(),
                request.customInstructions(),
                output.usage());
        CompactionPayload payload = new CompactionPayload(
                plan.firstKeptEntryId(), output.summary(), plan.tokensBefore(), tokensAfter, details);
        return CompactionOutcome.applied(payload, output.usage(), elapsed);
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

    /** Computes non-negative elapsed duration from a monotonic start timestamp. */
    private static Duration elapsedSince(long startNanos) {
        return Duration.ofNanos(Math.max(0L, System.nanoTime() - startNanos));
    }
}
