/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.governance;

import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.model.Usage;
import java.time.Duration;
import java.util.Objects;

/**
 * Immutable accounting snapshot tracking consumed, reserved, and unknown usage across a run.
 *
 * <p>{@code estimatedCost} remains {@code null} until a {@link CostEstimator} produces an actual
 * quote so the runtime never fabricates a default currency such as USD when pricing is absent.
 *
 * @author kongweiguang
 * @param modelCalls completed model invocations counted against the run
 * @param toolCalls completed tool invocations counted against the run
 * @param consumedUsage settled cumulative token usage
 * @param reservedUsage currently reserved in-flight token usage
 * @param unknownUsagePresent whether at least one invocation finished without verifiable usage
 * @param turnCount completed turns in this run
 * @param activeDuration cumulative active execution duration excluding suspension waits
 * @param estimatedCost cumulative estimated monetary cost, or {@code null} when pricing is absent
 */
public record RunAccounting(
        int modelCalls,
        int toolCalls,
        Usage consumedUsage,
        Usage reservedUsage,
        boolean unknownUsagePresent,
        int turnCount,
        Duration activeDuration,
        MoneyAmount estimatedCost) {
    /** Empty initial accounting state with no invented cost currency. */
    public static final RunAccounting ZERO =
            new RunAccounting(0, 0, Usage.ZERO, Usage.ZERO, false, 0, Duration.ZERO, null);

    /** Validates non-negative counters, non-null usage snapshots, and non-negative duration. */
    public RunAccounting {
        if (modelCalls < 0) {
            throw JaException.invalidArgument("modelCalls cannot be negative");
        }
        if (toolCalls < 0) {
            throw JaException.invalidArgument("toolCalls cannot be negative");
        }
        Objects.requireNonNull(consumedUsage, "consumedUsage");
        Objects.requireNonNull(reservedUsage, "reservedUsage");
        if (turnCount < 0) {
            throw JaException.invalidArgument("turnCount cannot be negative");
        }
        Objects.requireNonNull(activeDuration, "activeDuration");
        if (activeDuration.isNegative()) {
            throw JaException.invalidArgument("activeDuration cannot be negative");
        }
    }

    /**
     * Returns a copy whose tool-call count is at least {@code minimumToolCalls}.
     *
     * <p>Durable intent transitions can charge a tool before batch settlement; later aggregate
     * commits therefore preserve that monotonic count even when their in-memory snapshot is stale.
     *
     * @param minimumToolCalls lower bound for the durable tool-call count
     * @return accounting with the greater of the current count and the supplied lower bound
     */
    public RunAccounting withToolCallsAtLeast(int minimumToolCalls) {
        if (minimumToolCalls < 0) {
            throw JaException.invalidArgument("minimumToolCalls cannot be negative");
        }
        if (minimumToolCalls <= toolCalls) {
            return this;
        }
        return new RunAccounting(
                modelCalls,
                minimumToolCalls,
                consumedUsage,
                reservedUsage,
                unknownUsagePresent,
                turnCount,
                activeDuration,
                estimatedCost);
    }

    /**
     * Returns a copy with updated settled invocation counts and consumed token usage.
     *
     * @param nextModelCalls updated settled model invocation count
     * @param nextToolCalls updated settled tool invocation count
     * @param nextConsumedUsage updated settled token usage
     * @return updated accounting snapshot
     */
    public RunAccounting withConsumed(
            int nextModelCalls, int nextToolCalls, Usage nextConsumedUsage) {
        return new RunAccounting(
                nextModelCalls,
                nextToolCalls,
                nextConsumedUsage,
                reservedUsage,
                unknownUsagePresent,
                turnCount,
                activeDuration,
                estimatedCost);
    }

    /**
     * Returns a copy with updated in-flight reserved token usage.
     *
     * @param nextReservedUsage updated reserved token usage
     * @return updated accounting snapshot
     */
    public RunAccounting withReserved(Usage nextReservedUsage) {
        return new RunAccounting(
                modelCalls,
                toolCalls,
                consumedUsage,
                nextReservedUsage,
                unknownUsagePresent,
                turnCount,
                activeDuration,
                estimatedCost);
    }

    /** Returns a copy flagged as having at least one invocation with unknown usage. */
    public RunAccounting withUnknownUsage() {
        if (unknownUsagePresent) {
            return this;
        }
        return new RunAccounting(
                modelCalls,
                toolCalls,
                consumedUsage,
                reservedUsage,
                true,
                turnCount,
                activeDuration,
                estimatedCost);
    }

    /** Returns a copy with {@code turnCount} incremented by one with overflow detection. */
    public RunAccounting withTurnCompleted() {
        return new RunAccounting(
                modelCalls,
                toolCalls,
                consumedUsage,
                reservedUsage,
                unknownUsagePresent,
                Math.addExact(turnCount, 1),
                activeDuration,
                estimatedCost);
    }

    /**
     * Returns a copy with updated active execution duration.
     *
     * @param nextActiveDuration updated cumulative active duration
     * @return updated accounting snapshot
     */
    public RunAccounting withActiveDuration(Duration nextActiveDuration) {
        return new RunAccounting(
                modelCalls,
                toolCalls,
                consumedUsage,
                reservedUsage,
                unknownUsagePresent,
                turnCount,
                nextActiveDuration,
                estimatedCost);
    }

    /**
     * Returns a copy with updated estimated cost; {@code null} keeps pricing explicitly absent.
     *
     * @param nextEstimatedCost updated estimated cost, or {@code null}
     * @return updated accounting snapshot
     */
    public RunAccounting withCost(MoneyAmount nextEstimatedCost) {
        return new RunAccounting(
                modelCalls,
                toolCalls,
                consumedUsage,
                reservedUsage,
                unknownUsagePresent,
                turnCount,
                activeDuration,
                nextEstimatedCost);
    }
}
