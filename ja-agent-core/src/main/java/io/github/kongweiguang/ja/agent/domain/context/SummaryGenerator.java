/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.context;

import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import java.util.List;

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

    /** Returns the deterministic offline fallback. */
    static SummaryGenerator deterministic() {
        return new DeterministicSummaryGenerator();
    }
}
