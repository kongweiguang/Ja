/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.context;

import io.github.kongweiguang.ja.agent.profile.BudgetReserver;
import io.github.kongweiguang.ja.ai.model.Message;
import io.github.kongweiguang.ja.ai.model.Usage;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Open summarization strategy; implementations may call a model or remain deterministic and offline.
 *
 * @author kongweiguang
 */
@FunctionalInterface
public interface SummaryGenerator {
    /** Produces a concise replacement background for the removed message range. */
    String summarize(List<Message> messages);

    /** Summarizes with explicit cooperative cancellation; simple offline generators may ignore the token. */
    default String summarize(List<Message> messages, CancellationToken cancellation) {
        return summarize(messages);
    }

    /**
     * Summarizes a structured rolling or split-turn request with strategy metadata and usage.
     *
     * <p>Custom functional implementations automatically receive the concatenated history and turn
     * prefix while reporting zero provider usage.
     */
    default SummaryOutput summarize(SummaryInput input, CancellationToken cancellation) {
        Objects.requireNonNull(input, "input");
        Objects.requireNonNull(cancellation, "cancellation");
        cancellation.throwIfCancelled();
        List<Message> combined = new ArrayList<>(input.history().size() + input.turnPrefix().size());
        combined.addAll(input.history());
        combined.addAll(input.turnPrefix());
        String summary = Objects.requireNonNull(
                summarize(List.copyOf(combined), cancellation), "summaryGenerator result");
        return new SummaryOutput(summary, "custom", Usage.ZERO);
    }

    /**
     * Summarizes with optional model-aware preflight budget reservation.
     *
     * <p>Model-backed implementations reserve capacity before every outbound summary call using
     * {@code budgetReserver} and settle actual usage directly against their own {@code ModelRef}
     * when backed by a {@code BudgetTracker}; callers supplying a tracker must not re-charge the
     * returned usage against the primary conversation model.
     *
     * @param input structured rolling or split-turn summary request
     * @param budgetReserver optional budget reserver guarding outbound summary model calls
     * @param cancellation cooperative cancellation token
     * @return summary text, strategy metadata, and total reported provider usage
     */
    default SummaryOutput summarize(
            SummaryInput input, BudgetReserver budgetReserver, CancellationToken cancellation) {
        return summarize(input, cancellation);
    }

    /**
     * Summarizes with optional model-aware budget reservation, absolute request deadline, and
     * per-attempt time-to-first-token (TTFT) watchdog.
     *
     * <p>Defaults to {@link #summarize(SummaryInput, BudgetReserver, CancellationToken)} so custom
     * and offline summarizers stay compatible while model-backed implementations enforce deadline
     * and TTFT bounds on every outbound chunk call.
     *
     * @param input structured rolling or split-turn summary request
     * @param budgetReserver optional budget reserver guarding outbound summary model calls
     * @param deadline optional absolute run/request deadline instant
     * @param ttftTimeout optional positive TTFT ceiling per outbound summary attempt
     * @param cancellation cooperative cancellation token
     * @return summary text, strategy metadata, and total reported provider usage
     */
    default SummaryOutput summarize(
            SummaryInput input,
            BudgetReserver budgetReserver,
            Instant deadline,
            Duration ttftTimeout,
            CancellationToken cancellation) {
        return summarize(input, budgetReserver, cancellation);
    }

    /** Returns the deterministic offline fallback. */
    static SummaryGenerator deterministic() {
        return new DeterministicSummaryGenerator();
    }
}
