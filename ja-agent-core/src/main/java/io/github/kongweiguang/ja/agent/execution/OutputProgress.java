/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.execution;

import io.github.kongweiguang.ja.agent.output.OutputStrategyMode;

/**
 * Serializable structured-output contract tracking stored inside a run checkpoint.
 *
 * <p>Contract identity remains separate from executable Java types, while the selected strategy and
 * correction limit pin runtime decisions that a later process cannot safely infer from live config.
 *
 * @author kongweiguang
 * @param contractId registered output contract identifier, or {@code null} when unconstrained
 * @param contractFingerprint schema/contract fingerprint for drift checks, or {@code null}
 * @param correctionAttempts number of structured-output correction turns consumed so far
 * @param effectiveStrategy concrete strategy used by the committed response, or {@code null} for legacy/unselected state
 * @param maxCorrectionAttempts frozen correction limit, or {@code null} for legacy/unconstrained state
 */
public record OutputProgress(
        String contractId,
        String contractFingerprint,
        int correctionAttempts,
        OutputStrategyMode effectiveStrategy,
        Integer maxCorrectionAttempts) {
    /** Rejects invalid counts and prevents storing AUTO where recovery requires a concrete strategy. */
    public OutputProgress {
        if (correctionAttempts < 0) {
            throw new IllegalArgumentException("correctionAttempts must be >= 0");
        }
        if (maxCorrectionAttempts != null && maxCorrectionAttempts < 0) {
            throw new IllegalArgumentException("maxCorrectionAttempts must be >= 0");
        }
        if (effectiveStrategy == OutputStrategyMode.AUTO) {
            throw new IllegalArgumentException("effectiveStrategy must be a concrete strategy");
        }
        if (contractId != null && contractId.isBlank()) {
            throw new IllegalArgumentException("contractId must not be blank");
        }
        if (contractFingerprint != null && contractFingerprint.isBlank()) {
            throw new IllegalArgumentException("contractFingerprint must not be blank");
        }
    }

    /** Keeps existing callers source-compatible while leaving new policy metadata unpinned. */
    public OutputProgress(String contractId, String contractFingerprint, int correctionAttempts) {
        this(contractId, contractFingerprint, correctionAttempts, null, null);
    }

    /**
     * Returns an empty progress record for runs with no active structured-output contract.
     *
     * @return progress instance with null contract references and zero correction attempts
     */
    public static OutputProgress none() {
        return new OutputProgress(null, null, 0, null, null);
    }
}
