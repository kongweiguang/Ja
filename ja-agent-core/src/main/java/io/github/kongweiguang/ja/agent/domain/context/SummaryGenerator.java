/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.context;

import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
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

    /** Returns the deterministic offline fallback. */
    static SummaryGenerator deterministic() {
        return new DeterministicSummaryGenerator();
    }
}
