/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Aggregated operational counts and per-currency estimated spend across persisted runs.
 *
 * <p>Keeping estimated costs partitioned by normalized ISO currency code prevents mixed-currency
 * runs from being summed silently.
 *
 * @author kongweiguang
 * @param activeRuns count of non-terminal, non-blocked runs ({@code ACCEPTED}, {@code RUNNING},
 *     {@code CANCEL_REQUESTED})
 * @param waitingRuns count of runs parked in {@code SUSPENDED}
 * @param unknownOutcomeRuns count of runs parked in {@code OUTCOME_UNKNOWN}
 * @param estimatedCostByCurrency immutable sorted map of uppercase currency code to summed cost
 */
public record RunStateSummary(
        int activeRuns,
        int waitingRuns,
        int unknownOutcomeRuns,
        Map<String, BigDecimal> estimatedCostByCurrency) {
    /** Rejects negative counters, blank currency keys, and null amounts; normalizes keys to uppercase. */
    public RunStateSummary {
        if (activeRuns < 0) {
            throw new IllegalArgumentException("activeRuns cannot be negative");
        }
        if (waitingRuns < 0) {
            throw new IllegalArgumentException("waitingRuns cannot be negative");
        }
        if (unknownOutcomeRuns < 0) {
            throw new IllegalArgumentException("unknownOutcomeRuns cannot be negative");
        }
        if (estimatedCostByCurrency == null || estimatedCostByCurrency.isEmpty()) {
            estimatedCostByCurrency = Map.of();
        } else {
            TreeMap<String, BigDecimal> normalized = new TreeMap<>();
            for (Map.Entry<String, BigDecimal> entry : estimatedCostByCurrency.entrySet()) {
                String rawCurrency = entry.getKey();
                if (rawCurrency == null || rawCurrency.isBlank()) {
                    throw new IllegalArgumentException("currency key cannot be null or blank");
                }
                BigDecimal amount = entry.getValue();
                if (amount == null) {
                    throw new IllegalArgumentException(
                            "estimated cost amount cannot be null for currency " + rawCurrency);
                }
                String currency = rawCurrency.strip().toUpperCase(Locale.ROOT);
                normalized.merge(currency, amount, BigDecimal::add);
            }
            estimatedCostByCurrency = Collections.unmodifiableMap(normalized);
        }
    }

    /** Returns an immutable sorted copy of estimated spend partitioned by uppercase currency code. */
    @Override
    public Map<String, BigDecimal> estimatedCostByCurrency() {
        return estimatedCostByCurrency.isEmpty()
                ? Map.of()
                : Collections.unmodifiableMap(new TreeMap<>(estimatedCostByCurrency));
    }

    /**
     * Backward-compatible convenience constructor mapping a single non-zero USD total into
     * {@link #estimatedCostByCurrency()}.
     */
    public RunStateSummary(
            int activeRuns,
            int waitingRuns,
            int unknownOutcomeRuns,
            BigDecimal totalEstimatedCost) {
        this(
                activeRuns,
                waitingRuns,
                unknownOutcomeRuns,
                totalEstimatedCost == null || totalEstimatedCost.compareTo(BigDecimal.ZERO) == 0
                        ? Map.of()
                        : Map.of("USD", totalEstimatedCost));
    }

    /**
     * Returns {@link BigDecimal#ZERO} when no costs were recorded, the single currency sum when
     * only one currency is present, or {@code null} when multiple currencies exist so incompatible
     * amounts are never silently summed.
     */
    public BigDecimal totalEstimatedCost() {
        if (estimatedCostByCurrency.isEmpty()) {
            return BigDecimal.ZERO;
        }
        if (estimatedCostByCurrency.size() == 1) {
            return estimatedCostByCurrency.values().iterator().next();
        }
        return null;
    }
}
