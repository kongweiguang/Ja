/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.execution;

/**
 * Serializable structured-output contract tracking stored inside a run checkpoint.
 *
 * <p>Replacing in-memory contract maps with contract identifiers and fingerprints allows recovery
 * validation to locate and verify the registered contract without serializing executable classes.
 *
 * @author kongweiguang
 * @param contractId registered output contract identifier, or {@code null} when unconstrained
 * @param contractFingerprint schema/contract fingerprint for drift checks, or {@code null}
 * @param correctionAttempts number of structured-output correction turns consumed so far
 */
public record OutputProgress(
        String contractId, String contractFingerprint, int correctionAttempts) {
    /** Rejects negative attempt counts and blank non-null contract identifiers or fingerprints. */
    public OutputProgress {
        if (correctionAttempts < 0) {
            throw new IllegalArgumentException("correctionAttempts must be >= 0");
        }
        if (contractId != null && contractId.isBlank()) {
            throw new IllegalArgumentException("contractId must not be blank");
        }
        if (contractFingerprint != null && contractFingerprint.isBlank()) {
            throw new IllegalArgumentException("contractFingerprint must not be blank");
        }
    }

    /**
     * Returns an empty progress record for runs with no active structured-output contract.
     *
     * @return progress instance with null contract references and zero correction attempts
     */
    public static OutputProgress none() {
        return new OutputProgress(null, null, 0);
    }
}
