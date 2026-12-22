/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.execution;

import io.github.kongweiguang.ja.ai.model.ModelRef;
import java.util.Set;

/**
 * Serializable snapshot of the active turn's model attempt and recovery metadata.
 *
 * <p>{@code attemptId}, {@code model}, {@code requestFingerprint}, and {@code executableTools} are
 * nullable prior to {@link ExecutionPhase#CALL_MODEL} so a turn can be initialized before planning
 * completes. Persisting {@code executableTools} and {@code returnDirectRequested} guarantees crash
 * recovery enforces the exact frozen turn allowlist and direct-return semantics.
 *
 * @author kongweiguang
 * @param turnIndex zero-based turn ordinal within the run
 * @param attemptId identifier for the current model attempt, or {@code null} before dispatch
 * @param model selected model reference, or {@code null} before planning completes
 * @param requestFingerprint fingerprint of the planned request, or {@code null} before planning
 * @param visibleOutputEmitted whether any visible output delta was emitted for this attempt
 * @param overflowRecoveryAttempts number of overflow-compaction recovery attempts consumed in this turn
 * @param executableTools frozen turn-plan tool allowlist, or {@code null} when unrestricted
 * @param returnDirectRequested whether the committed tool batch requested direct return to the caller
 */
public record TurnSnapshot(
        int turnIndex,
        String attemptId,
        ModelRef model,
        String requestFingerprint,
        boolean visibleOutputEmitted,
        int overflowRecoveryAttempts,
        Set<String> executableTools,
        boolean returnDirectRequested) {
    /** Validates non-negative counters, rejects blank attempt ids, and defensively freezes tools. */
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
        executableTools = executableTools == null ? null : Set.copyOf(executableTools);
    }

    /**
     * Backward-compatible 6-arg constructor leaving {@code executableTools} unrestricted and
     * {@code returnDirectRequested} unset.
     */
    public TurnSnapshot(
            int turnIndex,
            String attemptId,
            ModelRef model,
            String requestFingerprint,
            boolean visibleOutputEmitted,
            int overflowRecoveryAttempts) {
        this(
                turnIndex,
                attemptId,
                model,
                requestFingerprint,
                visibleOutputEmitted,
                overflowRecoveryAttempts,
                null,
                false);
    }

    /**
     * Creates an initial snapshot for a turn before request planning or model dispatch.
     *
     * @param turnIndex zero-based turn ordinal
     * @return empty turn snapshot positioned at {@code turnIndex}
     */
    public static TurnSnapshot initial(int turnIndex) {
        return new TurnSnapshot(turnIndex, null, null, null, false, 0, null, false);
    }
}
