/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store;

import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunState;
import java.util.Objects;

/**
 * Factual outcome returned by {@link RunExecutionStore#requestCancel(CancelRequest)} and child
 * cancellation APIs so callers distinguish accepted intent from confirmed termination.
 *
 * @author kongweiguang
 * @param runKey tenant-scoped target run identity
 * @param state durable run state observed after handling the request
 * @param newlyRequested {@code true} when this call persisted the first {@link CancellationIntent}
 * @param terminal {@code true} when the run is already in a terminal lifecycle state
 */
public record CancelResult(
        RunKey runKey,
        RunState state,
        boolean newlyRequested,
        boolean terminal) {

    /** Validates required run identity and observed lifecycle state. */
    public CancelResult {
        runKey = Objects.requireNonNull(runKey, "runKey");
        state = Objects.requireNonNull(state, "state");
    }
}
