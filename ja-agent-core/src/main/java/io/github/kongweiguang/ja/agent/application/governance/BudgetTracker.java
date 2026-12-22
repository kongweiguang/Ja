/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application.governance;

import io.github.kongweiguang.ja.agent.domain.governance.BudgetReservation;
import io.github.kongweiguang.ja.agent.domain.governance.CostEstimator;
import io.github.kongweiguang.ja.agent.domain.governance.MoneyAmount;
import io.github.kongweiguang.ja.agent.domain.governance.RunBudget;
import io.github.kongweiguang.ja.agent.domain.governance.RunAccounting;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Thread-safe per-run budget controller implementing {@code reserve -> execute -> settle / release
 * / markUnknown}.
 *
 * <p>All mutations and admission checks execute under a single monitor lock so concurrent tool or
 * model reservations cannot race past configured caps, and failed reservations leave accounting
 * untouched. Active duration is supplied explicitly by the run engine rather than inferred from
 * wall-clock time so time spent suspended waiting on approvals, user input, or child runs never
 * consumes {@link RunBudget#maxActiveDuration()}.
 *
 * @author kongweiguang
 */
public final class BudgetTracker {
    private final Object lock = new Object();
    private final RunBudget budget;
    private final CostEstimator costEstimator;
    private final Clock clock;
    private final Instant runStartedAt;
    private final Map<String, BudgetReservation> activeReservations = new LinkedHashMap<>();

    private int modelCalls;
    private int toolCalls;
    private Usage consumedUsage;
    private boolean unknownUsagePresent;
    private int turnCount;
    private Duration activeDuration;
    private MoneyAmount estimatedCost;

    /**
     * Creates a tracker initialized from persisted run accounting.
     *
     * <p>In-flight {@code initialAccounting.reservedUsage()} is intentionally not carried into the
     * active reservation map because recovered trackers start with no tracked in-memory flights;
     * new reservations recompute reserved usage strictly from live {@code reservationId} entries
     * so settlement and release cannot drift negative.
     *
     * @param budget configured limits, or {@code null} for {@link RunBudget#unlimited()}
     * @param initialAccounting baseline accounting snapshot, or {@code null} for {@link
     *     RunAccounting#ZERO}
     * @param costEstimator pricing estimator, or {@code null} for {@link CostEstimator#none()}
     * @param clock UTC wall-clock source for deadline checks, or {@code null} for system UTC
     * @param runStartedAt run start instant, or {@code null} to capture {@code clock.instant()}
     */
    public BudgetTracker(
            RunBudget budget,
            RunAccounting initialAccounting,
            CostEstimator costEstimator,
            Clock clock,
            Instant runStartedAt) {
        this.budget = budget == null ? RunBudget.unlimited() : budget;
        RunAccounting initial = initialAccounting == null ? RunAccounting.ZERO : initialAccounting;
        this.costEstimator = costEstimator == null ? CostEstimator.none() : costEstimator;
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.runStartedAt = runStartedAt == null ? this.clock.instant() : runStartedAt;
        this.modelCalls = initial.modelCalls();
        this.toolCalls = initial.toolCalls();
        this.consumedUsage = initial.consumedUsage();
        this.unknownUsagePresent = initial.unknownUsagePresent();
        this.turnCount = initial.turnCount();
        this.activeDuration = initial.activeDuration();
        this.estimatedCost = initial.estimatedCost();
    }

    /** Returns the immutable budget enforced by this tracker. */
    public RunBudget budget() {
        return budget;
    }

    /** Returns the recorded start instant for the tracked run. */
    public Instant runStartedAt() {
        return runStartedAt;
    }

    /**
     * Atomically reserves capacity for an upcoming model or tool flight without mutating state on
     * rejection.
     *
     * <p>When both {@link RunBudget#maxCost()} and cumulative {@code estimatedCost} are present,
     * currency mismatches fail fast via {@link MoneyAmount#isGreaterThan(MoneyAmount)} and an
     * exhausted cost ceiling rejects requests that ask for additional calls or tokens.
     *
     * @param estimatedInputTokens worst-case input tokens to reserve
     * @param estimatedOutputTokens worst-case output tokens to reserve
     * @param modelCalls model invocation count to reserve
     * @param toolCalls tool invocation count to reserve
     * @return immutable reservation handle tracked until settled, released, or marked unknown
     * @throws JaException with {@code BUDGET_EXCEEDED} if any limit would be violated
     */
    public BudgetReservation reserve(
            long estimatedInputTokens,
            long estimatedOutputTokens,
            int modelCalls,
            int toolCalls) {
        requireNonNegative(estimatedInputTokens, "estimatedInputTokens");
        requireNonNegative(estimatedOutputTokens, "estimatedOutputTokens");
        requireNonNegative(modelCalls, "modelCalls");
        requireNonNegative(toolCalls, "toolCalls");

        synchronized (lock) {
            checkDeadlineLocked(this.activeDuration);

            ReservedTotals reserved = computeReservedTotalsLocked();
            long requestedTotalTokens =
                    addTokensOrBudgetExceeded(
                            estimatedInputTokens, estimatedOutputTokens, "totalTokens");

            checkCallLimit(
                    this.modelCalls,
                    reserved.modelCalls(),
                    modelCalls,
                    budget.maxModelCalls(),
                    "maxModelCalls");
            checkCallLimit(
                    this.toolCalls,
                    reserved.toolCalls(),
                    toolCalls,
                    budget.maxToolCalls(),
                    "maxToolCalls");
            checkTokenLimit(
                    consumedUsage.inputTokens(),
                    reserved.inputTokens(),
                    estimatedInputTokens,
                    budget.maxInputTokens(),
                    "maxInputTokens");
            checkTokenLimit(
                    consumedUsage.outputTokens(),
                    reserved.outputTokens(),
                    estimatedOutputTokens,
                    budget.maxOutputTokens(),
                    "maxOutputTokens");

            long consumedTotal = effectiveTotalTokens(consumedUsage);
            checkTokenLimit(
                    consumedTotal,
                    reserved.totalTokens(),
                    requestedTotalTokens,
                    budget.maxTotalTokens(),
                    "maxTotalTokens");

            boolean requestsWork =
                    modelCalls > 0
                            || toolCalls > 0
                            || estimatedInputTokens > 0L
                            || estimatedOutputTokens > 0L;
            checkCostCeilingLocked(requestsWork);

            BudgetReservation reservation =
                    new BudgetReservation(
                            UUID.randomUUID().toString(),
                            estimatedInputTokens,
                            estimatedOutputTokens,
                            modelCalls,
                            toolCalls);
            activeReservations.put(reservation.reservationId(), reservation);
            return reservation;
        }
    }

    /**
     * Settles an invocation against the run budget and removes its reservation idempotently.
     *
     * <p>Missing {@code actualUsage} marks {@code unknownUsagePresent} instead of recording zero
     * consumption so unmeasured spend remains visible. Cost merges are computed before mutating
     * state so a currency mismatch never drops an active reservation.
     *
     * @param reservation reservation handle to close, or {@code null} for unreserved settlement
     * @param model concrete routed model used for cost estimation, or {@code null} when none
     * @param actualUsage reported token usage, or {@code null} when usage could not be verified
     * @param actualModelCalls actual completed model invocations to record
     * @param actualToolCalls actual completed tool invocations to record
     * @return updated accounting snapshot
     */
    public RunAccounting settle(
            BudgetReservation reservation,
            ModelRef model,
            Usage actualUsage,
            int actualModelCalls,
            int actualToolCalls) {
        requireNonNegative(actualModelCalls, "actualModelCalls");
        requireNonNegative(actualToolCalls, "actualToolCalls");

        synchronized (lock) {
            if (reservation != null && !activeReservations.containsKey(reservation.reservationId())) {
                return snapshotLocked(this.activeDuration);
            }

            MoneyAmount nextCost = this.estimatedCost;
            if (model != null && actualUsage != null) {
                Optional<MoneyAmount> delta = costEstimator.estimate(model, actualUsage);
                if (delta.isPresent()) {
                    nextCost =
                            this.estimatedCost == null
                                    ? delta.get()
                                    : this.estimatedCost.plus(delta.get());
                }
            }

            int nextModelCalls = Math.addExact(this.modelCalls, actualModelCalls);
            int nextToolCalls = Math.addExact(this.toolCalls, actualToolCalls);
            Usage nextConsumed =
                    actualUsage == null ? this.consumedUsage : this.consumedUsage.plus(actualUsage);
            boolean nextUnknown = this.unknownUsagePresent || actualUsage == null;

            if (reservation != null) {
                activeReservations.remove(reservation.reservationId());
            }
            this.modelCalls = nextModelCalls;
            this.toolCalls = nextToolCalls;
            this.consumedUsage = nextConsumed;
            this.unknownUsagePresent = nextUnknown;
            this.estimatedCost = nextCost;
            return snapshotLocked(this.activeDuration);
        }
    }

    /**
     * Releases a reservation without consuming quota. Calling more than once for the same handle
     * is an idempotent no-op.
     *
     * @param reservation reservation handle to release, or {@code null}
     * @return updated accounting snapshot
     */
    public RunAccounting release(BudgetReservation reservation) {
        synchronized (lock) {
            if (reservation != null) {
                activeReservations.remove(reservation.reservationId());
            }
            return snapshotLocked(this.activeDuration);
        }
    }

    /**
     * Closes a reservation whose actual usage could not be verified, flagging {@code
     * unknownUsagePresent} instead of treating consumption as zero.
     *
     * <p>Reconciling an already closed reservation is an idempotent no-op so each flight settles
     * exactly once.
     *
     * @param reservation reservation handle whose usage is unknown, or {@code null}
     * @return updated accounting snapshot
     */
    public RunAccounting markUnknown(BudgetReservation reservation) {
        synchronized (lock) {
            if (reservation != null) {
                if (activeReservations.remove(reservation.reservationId()) == null) {
                    return snapshotLocked(this.activeDuration);
                }
            }
            this.unknownUsagePresent = true;
            return snapshotLocked(this.activeDuration);
        }
    }

    /**
     * Records compaction summary model usage across all terminal compaction statuses ({@code
     * APPLIED}, {@code SKIPPED}, {@code FAILED}, {@code CANCELLED}).
     *
     * <p>Zero usage leaves invocation counts and currency untouched because no summary model tokens
     * were billed; non-zero usage increments {@code modelCalls} by one and estimates cost; {@code
     * null} usage flags {@code unknownUsagePresent}.
     *
     * @param model routed summary model, or {@code null} when unavailable
     * @param usage reported summary usage, or {@code null} when unverified
     * @return updated accounting snapshot
     */
    public RunAccounting recordCompactionUsage(ModelRef model, Usage usage) {
        if (usage != null && Usage.ZERO.equals(usage)) {
            return snapshot(null);
        }
        int calls = usage != null ? 1 : 0;
        return settle(null, model, usage, calls, 0);
    }

    /**
     * Increments the completed turn counter with overflow detection.
     *
     * @return updated accounting snapshot
     */
    public RunAccounting recordTurnCompleted() {
        synchronized (lock) {
            this.turnCount = Math.addExact(this.turnCount, 1);
            return snapshotLocked(this.activeDuration);
        }
    }

    /**
     * Verifies wall-clock {@link RunBudget#deadline()} and {@link RunBudget#maxActiveDuration()}
     * limits.
     *
     * <p>A strictly larger non-violating {@code activeDuration} advances the tracker's recorded
     * active duration so subsequent {@link #reserve(long, long, int, int)} calls enforce it;
     * violations throw without mutating state.
     *
     * @param activeDuration cumulative active execution duration excluding suspension waits, or
     *     {@code null} to reuse the currently recorded duration
     * @throws JaException with {@code BUDGET_EXCEEDED} if a time limit has been reached or passed
     */
    public void checkDeadline(Duration activeDuration) {
        validateActiveDuration(activeDuration);
        synchronized (lock) {
            Duration effective = activeDuration == null ? this.activeDuration : activeDuration;
            checkDeadlineLocked(effective);
            if (activeDuration != null && activeDuration.compareTo(this.activeDuration) > 0) {
                this.activeDuration = activeDuration;
            }
        }
    }

    /**
     * Returns an immutable point-in-time accounting snapshot using {@code activeDuration} when
     * supplied without mutating stored state.
     *
     * @param activeDuration active duration to reflect in the snapshot, or {@code null} to use the
     *     currently recorded duration
     * @return immutable accounting snapshot
     */
    public RunAccounting snapshot(Duration activeDuration) {
        validateActiveDuration(activeDuration);
        synchronized (lock) {
            Duration effective = activeDuration == null ? this.activeDuration : activeDuration;
            return snapshotLocked(effective);
        }
    }

    private RunAccounting snapshotLocked(Duration effectiveActiveDuration) {
        ReservedTotals reserved = computeReservedTotalsLocked();
        Usage reservedUsage =
                (reserved.inputTokens() == 0L && reserved.outputTokens() == 0L)
                        ? Usage.ZERO
                        : new Usage(
                                reserved.inputTokens(),
                                reserved.outputTokens(),
                                0L,
                                0L,
                                0L,
                                reserved.totalTokens());
        return new RunAccounting(
                modelCalls,
                toolCalls,
                consumedUsage,
                reservedUsage,
                unknownUsagePresent,
                turnCount,
                effectiveActiveDuration,
                estimatedCost);
    }

    private ReservedTotals computeReservedTotalsLocked() {
        int reservedModelCalls = 0;
        int reservedToolCalls = 0;
        long reservedInputTokens = 0L;
        long reservedOutputTokens = 0L;
        for (BudgetReservation entry : activeReservations.values()) {
            reservedModelCalls = Math.addExact(reservedModelCalls, entry.reservedModelCalls());
            reservedToolCalls = Math.addExact(reservedToolCalls, entry.reservedToolCalls());
            reservedInputTokens =
                    Math.addExact(reservedInputTokens, entry.reservedInputTokens());
            reservedOutputTokens =
                    Math.addExact(reservedOutputTokens, entry.reservedOutputTokens());
        }
        long reservedTotalTokens = Math.addExact(reservedInputTokens, reservedOutputTokens);
        return new ReservedTotals(
                reservedModelCalls,
                reservedToolCalls,
                reservedInputTokens,
                reservedOutputTokens,
                reservedTotalTokens);
    }

    private void checkDeadlineLocked(Duration effectiveActiveDuration) {
        Instant deadline = budget.deadline();
        if (deadline != null) {
            Instant now = clock.instant();
            // Matches repo-wide convention: instant equal to deadline is treated as expired.
            if (!now.isBefore(deadline)) {
                throw JaException.budgetExceeded(
                        "Run deadline exceeded: now=" + now + ", deadline=" + deadline);
            }
        }
        Duration maxActive = budget.maxActiveDuration();
        if (maxActive != null && effectiveActiveDuration.compareTo(maxActive) >= 0) {
            throw JaException.budgetExceeded(
                    "Run maxActiveDuration exceeded: active="
                            + effectiveActiveDuration
                            + ", limit="
                            + maxActive);
        }
    }

    private void checkCostCeilingLocked(boolean requestsWork) {
        MoneyAmount maxCost = budget.maxCost();
        if (estimatedCost == null || maxCost == null) {
            return;
        }
        if (estimatedCost.isGreaterThan(maxCost)
                || (requestsWork && !maxCost.isGreaterThan(estimatedCost))) {
            throw JaException.budgetExceeded(
                    "Run maxCost exceeded: estimated="
                            + estimatedCost.amount()
                            + " "
                            + estimatedCost.currency()
                            + ", limit="
                            + maxCost.amount()
                            + " "
                            + maxCost.currency());
        }
    }

    private static void checkCallLimit(
            int consumed, int reserved, int requested, Integer limit, String fieldName) {
        if (limit == null) {
            return;
        }
        long projected = addTokensOrBudgetExceeded(consumed, reserved, fieldName);
        projected = addTokensOrBudgetExceeded(projected, requested, fieldName);
        if (projected > limit) {
            throw JaException.budgetExceeded(
                    "Run " + fieldName + " exceeded: projected=" + projected + ", limit=" + limit);
        }
    }

    private static void checkTokenLimit(
            long consumed, long reserved, long requested, Long limit, String fieldName) {
        if (limit == null) {
            return;
        }
        long projected = addTokensOrBudgetExceeded(consumed, reserved, fieldName);
        projected = addTokensOrBudgetExceeded(projected, requested, fieldName);
        if (projected > limit) {
            throw JaException.budgetExceeded(
                    "Run " + fieldName + " exceeded: projected=" + projected + ", limit=" + limit);
        }
    }

    private static long effectiveTotalTokens(Usage usage) {
        long ioSum =
                addTokensOrBudgetExceeded(usage.inputTokens(), usage.outputTokens(), "totalTokens");
        return Math.max(usage.totalTokens(), ioSum);
    }

    private static long addTokensOrBudgetExceeded(long a, long b, String fieldName) {
        try {
            return Math.addExact(a, b);
        } catch (ArithmeticException overflow) {
            throw JaException.budgetExceeded("Run " + fieldName + " overflow exceeds budget");
        }
    }

    private static void requireNonNegative(long value, String fieldName) {
        if (value < 0L) {
            throw JaException.invalidArgument(fieldName + " cannot be negative");
        }
    }

    private static void requireNonNegative(int value, String fieldName) {
        if (value < 0) {
            throw JaException.invalidArgument(fieldName + " cannot be negative");
        }
    }

    private static void validateActiveDuration(Duration activeDuration) {
        if (activeDuration != null && activeDuration.isNegative()) {
            throw JaException.invalidArgument("activeDuration cannot be negative");
        }
    }

    private record ReservedTotals(
            int modelCalls,
            int toolCalls,
            long inputTokens,
            long outputTokens,
            long totalTokens) {
    }
}
