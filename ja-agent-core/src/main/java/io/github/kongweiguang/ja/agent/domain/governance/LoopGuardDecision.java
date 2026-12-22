/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.governance;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import java.util.Objects;

/**
 * Escalation outcome produced by loop detection after inspecting recent tool activity.
 *
 * <p>Modelled as a closed hierarchy so callers handle progression, self-correction hints, and
 * bounded termination exhaustively.
 *
 * @author kongweiguang
 */
public sealed interface LoopGuardDecision
        permits LoopGuardDecision.Continue,
                LoopGuardDecision.WarnAndSelfCorrect,
                LoopGuardDecision.Terminate {
    /** Allows normal execution to proceed. */
    record Continue() implements LoopGuardDecision {
    }

    /**
     * Injects a self-correction hint before escalating to hard termination.
     *
     * @param reason diagnostic reason describing the detected loop pattern
     * @param hint actionable guidance passed back to the model
     */
    record WarnAndSelfCorrect(String reason, String hint) implements LoopGuardDecision {
        /** Rejects blank reason or hint text. */
        public WarnAndSelfCorrect {
            requireNonBlank(reason, "reason");
            requireNonBlank(hint, "hint");
        }
    }

    /**
     * Stops the run with a bounded termination reason after repeated loop detection.
     *
     * @param reason diagnostic reason explaining why the run was terminated
     */
    record Terminate(String reason) implements LoopGuardDecision {
        /** Rejects blank termination reasons. */
        public Terminate {
            requireNonBlank(reason, "reason");
        }
    }

    private static void requireNonBlank(String value, String fieldName) {
        Objects.requireNonNull(value, fieldName);
        if (value.isBlank()) {
            throw JaException.invalidArgument(fieldName + " cannot be blank");
        }
    }
}
