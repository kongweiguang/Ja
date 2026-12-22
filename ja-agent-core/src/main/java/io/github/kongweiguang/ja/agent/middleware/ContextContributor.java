/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.middleware;

import io.github.kongweiguang.ja.agent.run.TurnContext;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.util.List;
import java.util.concurrent.CompletionStage;

/**
 * Asynchronous SPI for supplying token-budgeted dynamic context to a turn without mutating
 * assembled provider requests directly.
 *
 * @author kongweiguang
 */
@FunctionalInterface
public interface ContextContributor {
    /**
     * Resolves dynamic context fragments for the given turn; implementations should honor the
     * supplied cancellation token and return an empty list when nothing is relevant.
     */
    CompletionStage<List<ContextContribution>> contribute(
            TurnContext context, CancellationToken cancellation);
}
