/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.middleware;

import io.github.kongweiguang.ja.agent.profile.RunProfileSnapshot;
import io.github.kongweiguang.ja.agent.profile.TurnPlan;
import io.github.kongweiguang.ja.agent.run.TurnContext;

/**
 * Policy hook that derives a per-turn plan constrained by the run's frozen profile snapshot.
 *
 * <p>Returned plans can only narrow the model candidates and tools authorized by {@code profile},
 * replacing ad-hoc post-assembly request rewriting.
 *
 * @author kongweiguang
 */
@FunctionalInterface
public interface TurnPlanner {
    /** Computes the model, narrowed tool set, reasoning level, and cache plan for one turn. */
    TurnPlan plan(TurnContext context, RunProfileSnapshot profile);
}
