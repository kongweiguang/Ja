/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.context;

import io.github.kongweiguang.ja.ai.domain.model.Usage;
import java.util.Objects;

/**
 * Summarization result pairing replacement summary text with strategy metadata and token usage.
 *
 * @author kongweiguang
 * @param summary replacement background summary text
 * @param strategy identifier of the summarization strategy used
 * @param usage provider usage consumed while generating the summary, defaulting to {@link Usage#ZERO}
 */
public record SummaryOutput(String summary, String strategy, Usage usage) {
    /** Rejects missing summary/strategy values and defaults null usage to zero. */
    public SummaryOutput {
        Objects.requireNonNull(summary, "summary");
        Objects.requireNonNull(strategy, "strategy");
        if (strategy.isBlank()) {
            throw new IllegalArgumentException("strategy cannot be blank");
        }
        usage = usage == null ? Usage.ZERO : usage;
    }
}
