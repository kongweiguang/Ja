/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store;

import io.github.kongweiguang.ja.agent.run.ExecutionFence;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunState;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;

/**
 * Lightweight durable run status projection omitting frozen profile snapshots and terminal payloads.
 *
 * <p>Used by batch reconciliation ({@link RunExecutionStore#findRunStatuses}) to converge remote
 * run state without transferring large JSON columns.
 *
 * @author kongweiguang
 * @param runKey full tenant-scoped run identity
 * @param state current durable run lifecycle state
 * @param revision monotonically increasing compare-and-set revision
 * @param fence current lease owner and fencing generation, or {@code null} when unowned
 * @param cancellation persisted cancellation intent, or {@code null} when none has been requested
 * @param updatedAt last update timestamp truncated to milliseconds
 * @param completedAt terminal completion timestamp truncated to milliseconds, or {@code null}
 */
public record RunStatus(
        RunKey runKey,
        RunState state,
        long revision,
        ExecutionFence fence,
        CancellationIntent cancellation,
        Instant updatedAt,
        Instant completedAt) {

    /** Validates required identity/state invariants and normalizes timestamps to milliseconds. */
    public RunStatus {
        runKey = Objects.requireNonNull(runKey, "runKey");
        state = Objects.requireNonNull(state, "state");
        if (revision < 0L) {
            throw new IllegalArgumentException("revision cannot be negative");
        }
        updatedAt = Objects.requireNonNull(updatedAt, "updatedAt").truncatedTo(ChronoUnit.MILLIS);
        if (completedAt != null) {
            completedAt = completedAt.truncatedTo(ChronoUnit.MILLIS);
        }
    }

    /** Projects a full {@link StoredRun} into its lightweight status view. */
    public static RunStatus of(StoredRun run) {
        Objects.requireNonNull(run, "run");
        return new RunStatus(
                run.key(),
                run.state(),
                run.revision(),
                run.fence(),
                run.cancellation(),
                run.updatedAt(),
                run.completedAt());
    }

    /** Returns {@code true} when a cancellation intent is persisted or the run is in {@code CANCEL_REQUESTED}. */
    public boolean isCancelRequested() {
        return cancellation != null || state == RunState.CANCEL_REQUESTED;
    }

    /** Returns {@code true} when the projected state is terminal. */
    public boolean isTerminal() {
        return state.isTerminal();
    }
}
