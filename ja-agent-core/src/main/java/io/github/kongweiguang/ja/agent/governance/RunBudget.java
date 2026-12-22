/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.governance;

import io.github.kongweiguang.ja.ai.error.JaException;
import java.time.Duration;
import java.time.Instant;

/**
 * Per-run resource and cost limits enforced by the runtime governance loop.
 *
 * <p>Individual caps are nullable so callers constrain only the dimensions they care about without
 * relying on magic sentinel integers. Active duration excludes time spent suspended waiting on
 * approvals, user input, or child runs, whereas {@link #deadline()} bounds absolute wall-clock time.
 *
 * @author kongweiguang
 * @param maxModelCalls maximum model invocations, or {@code null} when uncapped
 * @param maxToolCalls maximum tool invocations, or {@code null} when uncapped
 * @param maxInputTokens maximum input tokens, or {@code null} when uncapped
 * @param maxOutputTokens maximum output tokens, or {@code null} when uncapped
 * @param maxTotalTokens maximum combined tokens, or {@code null} when uncapped
 * @param maxActiveDuration maximum active execution duration, or {@code null} when uncapped
 * @param deadline absolute wall-clock deadline, or {@code null} when uncapped
 * @param maxCost maximum estimated cost, or {@code null} when uncapped
 * @param costPolicy explicit pricing-strictness policy; defaults to {@link CostPolicy#TRACK_IF_AVAILABLE}
 */
public record RunBudget(
        Integer maxModelCalls,
        Integer maxToolCalls,
        Long maxInputTokens,
        Long maxOutputTokens,
        Long maxTotalTokens,
        Duration maxActiveDuration,
        Instant deadline,
        MoneyAmount maxCost,
        CostPolicy costPolicy) {
    private static final RunBudget UNLIMITED =
            new RunBudget(
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    CostPolicy.TRACK_IF_AVAILABLE);

    /** Rejects non-positive limits while leaving any {@code null} cap unconstrained. */
    public RunBudget {
        requirePositive(maxModelCalls, "maxModelCalls");
        requirePositive(maxToolCalls, "maxToolCalls");
        requirePositive(maxInputTokens, "maxInputTokens");
        requirePositive(maxOutputTokens, "maxOutputTokens");
        requirePositive(maxTotalTokens, "maxTotalTokens");
        if (maxActiveDuration != null
                && (maxActiveDuration.isZero() || maxActiveDuration.isNegative())) {
            throw JaException.invalidArgument("maxActiveDuration must be positive");
        }
        if (maxCost != null && maxCost.amount().signum() <= 0) {
            throw JaException.invalidArgument("maxCost must be positive");
        }
        costPolicy = costPolicy == null ? CostPolicy.TRACK_IF_AVAILABLE : costPolicy;
    }

    /**
     * Backward-compatible constructor defaulting {@code costPolicy} to
     * {@link CostPolicy#TRACK_IF_AVAILABLE}; {@link #effectiveCostPolicy()} still requires pricing
     * whenever {@code maxCost} is configured.
     */
    public RunBudget(
            Integer maxModelCalls,
            Integer maxToolCalls,
            Long maxInputTokens,
            Long maxOutputTokens,
            Long maxTotalTokens,
            Duration maxActiveDuration,
            Instant deadline,
            MoneyAmount maxCost) {
        this(
                maxModelCalls,
                maxToolCalls,
                maxInputTokens,
                maxOutputTokens,
                maxTotalTokens,
                maxActiveDuration,
                deadline,
                maxCost,
                CostPolicy.TRACK_IF_AVAILABLE);
    }

    /**
     * Returns the effective pricing policy enforced at runtime.
     *
     * <p>Any configured {@link #maxCost()} cap automatically promotes the effective policy to
     * {@link CostPolicy#REQUIRE_PRICING} so cost ceilings can never be bypassed silently when
     * pricing data is missing.
     */
    public CostPolicy effectiveCostPolicy() {
        return maxCost != null ? CostPolicy.REQUIRE_PRICING : costPolicy;
    }

    /** Returns a budget with no configured limits. */
    public static RunBudget unlimited() {
        return UNLIMITED;
    }

    /**
     * Narrows {@code requested} against {@code ceiling}, keeping the stricter limit on each
     * dimension and rejecting currency mismatches when both budgets specify {@code maxCost}.
     *
     * <p>A {@code null} budget or {@code null} field imposes no restriction on that side, so
     * narrowing never drops an existing cap established by a profile or parent run.
     *
     * @param ceiling upper-bound budget from the profile or parent run
     * @param requested requested override or child budget
     * @return immutable narrowed budget satisfying both {@code ceiling} and {@code requested}
     */
    public static RunBudget narrow(RunBudget ceiling, RunBudget requested) {
        if (ceiling == null) {
            return requested == null ? UNLIMITED : requested;
        }
        if (requested == null) {
            return ceiling;
        }
        return new RunBudget(
                min(ceiling.maxModelCalls(), requested.maxModelCalls()),
                min(ceiling.maxToolCalls(), requested.maxToolCalls()),
                min(ceiling.maxInputTokens(), requested.maxInputTokens()),
                min(ceiling.maxOutputTokens(), requested.maxOutputTokens()),
                min(ceiling.maxTotalTokens(), requested.maxTotalTokens()),
                min(ceiling.maxActiveDuration(), requested.maxActiveDuration()),
                min(ceiling.deadline(), requested.deadline()),
                minCost(ceiling.maxCost(), requested.maxCost()),
                stricterCostPolicy(ceiling.costPolicy(), requested.costPolicy()));
    }

    private static CostPolicy stricterCostPolicy(CostPolicy ceiling, CostPolicy requested) {
        if (ceiling == CostPolicy.REQUIRE_PRICING || requested == CostPolicy.REQUIRE_PRICING) {
            return CostPolicy.REQUIRE_PRICING;
        }
        return CostPolicy.TRACK_IF_AVAILABLE;
    }

    private static Integer min(Integer ceiling, Integer requested) {
        if (ceiling == null) {
            return requested;
        }
        if (requested == null) {
            return ceiling;
        }
        return Math.min(ceiling, requested);
    }

    private static Long min(Long ceiling, Long requested) {
        if (ceiling == null) {
            return requested;
        }
        if (requested == null) {
            return ceiling;
        }
        return Math.min(ceiling, requested);
    }

    private static Duration min(Duration ceiling, Duration requested) {
        if (ceiling == null) {
            return requested;
        }
        if (requested == null) {
            return ceiling;
        }
        return requested.compareTo(ceiling) < 0 ? requested : ceiling;
    }

    private static Instant min(Instant ceiling, Instant requested) {
        if (ceiling == null) {
            return requested;
        }
        if (requested == null) {
            return ceiling;
        }
        return requested.isBefore(ceiling) ? requested : ceiling;
    }

    private static MoneyAmount minCost(MoneyAmount ceiling, MoneyAmount requested) {
        if (ceiling == null) {
            return requested;
        }
        if (requested == null) {
            return ceiling;
        }
        return requested.isGreaterThan(ceiling) ? ceiling : requested;
    }

    /** Creates a fluent builder for constructing partial run budgets. */
    public static Builder builder() {
        return new Builder();
    }

    private static void requirePositive(Integer value, String fieldName) {
        if (value != null && value <= 0) {
            throw JaException.invalidArgument(fieldName + " must be positive");
        }
    }

    private static void requirePositive(Long value, String fieldName) {
        if (value != null && value <= 0L) {
            throw JaException.invalidArgument(fieldName + " must be positive");
        }
    }

    /**
     * Mutable builder producing immutable {@link RunBudget} instances.
     *
     * @author kongweiguang
     */
    public static final class Builder {
        private Integer maxModelCalls;
        private Integer maxToolCalls;
        private Long maxInputTokens;
        private Long maxOutputTokens;
        private Long maxTotalTokens;
        private Duration maxActiveDuration;
        private Instant deadline;
        private MoneyAmount maxCost;
        private CostPolicy costPolicy = CostPolicy.TRACK_IF_AVAILABLE;

        private Builder() {
        }

        /** Sets the maximum number of model calls. */
        public Builder maxModelCalls(Integer maxModelCalls) {
            this.maxModelCalls = maxModelCalls;
            return this;
        }

        /** Sets the maximum number of tool calls. */
        public Builder maxToolCalls(Integer maxToolCalls) {
            this.maxToolCalls = maxToolCalls;
            return this;
        }

        /** Sets the maximum cumulative input tokens. */
        public Builder maxInputTokens(Long maxInputTokens) {
            this.maxInputTokens = maxInputTokens;
            return this;
        }

        /** Sets the maximum cumulative output tokens. */
        public Builder maxOutputTokens(Long maxOutputTokens) {
            this.maxOutputTokens = maxOutputTokens;
            return this;
        }

        /** Sets the maximum cumulative total tokens. */
        public Builder maxTotalTokens(Long maxTotalTokens) {
            this.maxTotalTokens = maxTotalTokens;
            return this;
        }

        /** Sets the maximum active execution duration excluding suspension waits. */
        public Builder maxActiveDuration(Duration maxActiveDuration) {
            this.maxActiveDuration = maxActiveDuration;
            return this;
        }

        /** Sets the absolute wall-clock deadline. */
        public Builder deadline(Instant deadline) {
            this.deadline = deadline;
            return this;
        }

        /** Sets the maximum estimated monetary cost. */
        public Builder maxCost(MoneyAmount maxCost) {
            this.maxCost = maxCost;
            return this;
        }

        /** Sets the explicit pricing-strictness policy. */
        public Builder costPolicy(CostPolicy costPolicy) {
            this.costPolicy = costPolicy == null ? CostPolicy.TRACK_IF_AVAILABLE : costPolicy;
            return this;
        }

        /** Builds and validates the immutable budget snapshot. */
        public RunBudget build() {
            return new RunBudget(
                    maxModelCalls,
                    maxToolCalls,
                    maxInputTokens,
                    maxOutputTokens,
                    maxTotalTokens,
                    maxActiveDuration,
                    deadline,
                    maxCost,
                    costPolicy);
        }
    }
}
