/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.execution;

import java.util.Objects;

/**
 * Outcome of pre-claim recovery validation shared across all resume and scan entry points.
 *
 * <p>Modeling rejection explicitly with a {@code terminal} flag lets callers distinguish
 * recoverable transient mismatches from permanent drift that must stop automatic advancement.
 *
 * @author kongweiguang
 */
public sealed interface RecoveryValidationResult
        permits RecoveryValidationResult.Valid, RecoveryValidationResult.Rejected {
    /** Indicates the checkpoint, tree tip, profile, and contracts are consistent for recovery. */
    record Valid() implements RecoveryValidationResult {}

    /**
     * Indicates recovery was blocked before claiming execution ownership.
     *
     * @param code stable diagnostic code identifying the validation failure
     * @param reason safe human-readable explanation free of sensitive data
     * @param terminal whether the mismatch permanently forbids automatic recovery attempts
     */
    record Rejected(String code, String reason, boolean terminal)
            implements RecoveryValidationResult {
        /** Ensures diagnostic code and reason are always populated and non-blank. */
        public Rejected {
            Objects.requireNonNull(code, "code");
            if (code.isBlank()) {
                throw new IllegalArgumentException("code must not be blank");
            }
            Objects.requireNonNull(reason, "reason");
            if (reason.isBlank()) {
                throw new IllegalArgumentException("reason must not be blank");
            }
        }
    }
}
