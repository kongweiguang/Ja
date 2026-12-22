/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.execution;

import io.github.kongweiguang.ja.ai.domain.model.ModelRef;

/**
 * Serializable snapshot of the active turn's model attempt and recovery metadata.
 *
 * <p>{@code attemptId}, {@code model}, and {@code requestFingerprint} are nullable prior to
 * {@link ExecutionPhase#CALL_MODEL} so a turn can be initialized before planning completes.
 *
 * @author kongweiguang
 * @param turnIndex zero-based turn ordinal within the run
 * @param attemptId identifier for the current model attempt, or {@code null} before dispatch
 * @param model selected model reference, or {@code null} before planning completes
 * @param requestFingerprint fingerprint of the planned request, or {@code null} before planning
 * @param visibleOutputEmitted whether any visible output delta was emitted for this attempt
 * @param overflowRecoveryAttempts number of overflow-compaction recovery attempts consumed in this turn
 */
public record TurnSnapshot(
        int turnIndex,
        String attemptId,
        ModelRef model,
        String requestFingerprint,
        boolean visibleOutputEmitted,
        int overflowRecoveryAttempts) {
    /** Validates non-negative counters and rejects blank non-null attempt identifiers. */
    public TurnSnapshot {
        if (turnIndex < 0) {
            throw new IllegalArgumentException("turnIndex must be >= 0");
        }
        if (overflowRecoveryAttempts < 0) {
            throw new IllegalArgumentException("overflowRecoveryAttempts must be >= 0");
        }
        if (attemptId != null && attemptId.isBlank()) {
            throw new IllegalArgumentException("attemptId must not be blank");
        }
    }

    /**
     * Creates an initial snapshot for a turn before request planning or model dispatch.
     *
     * @param turnIndex zero-based turn ordinal
     * @return empty turn snapshot positioned at {@code turnIndex}
     */
    public static TurnSnapshot initial(int turnIndex) {
        return new TurnSnapshot(turnIndex, null, null, null, false, 0);
    }
}
