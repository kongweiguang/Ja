/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.middleware;

/**
 * Explicit inner-loop continuation decision returned by after-turn middleware.
 *
 * @author kongweiguang
 */
public sealed interface TurnDecision permits TurnDecision.Continue, TurnDecision.Stop {
    /** Requests one context-only continuation when no tool or steering input requires another turn. */
    record Continue() implements TurnDecision {
    }

    /** Ends the current inner loop naturally. */
    record Stop() implements TurnDecision {
    }
}
