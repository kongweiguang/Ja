/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.middleware;

import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import java.util.Objects;

/**
 * Sealed preflight decision; transformed arguments must re-enter Schema validation.
 *
 * @author kongweiguang
 */
public sealed interface GuardrailDecision permits
        GuardrailDecision.Allow, GuardrailDecision.Deny, GuardrailDecision.Transform {
    /** Permits evaluation to continue with the current arguments. */
    record Allow() implements GuardrailDecision {
    }

    /** Rejects execution with a model-safe reason and optional batch termination. */
    record Deny(String reason, boolean terminate) implements GuardrailDecision {
        public Deny {
            Objects.requireNonNull(reason, "reason");
        }
    }

    /** Replaces arguments and requires immediate revalidation before any execution. */
    record Transform(JsonObject updatedArguments) implements GuardrailDecision {
        public Transform {
            Objects.requireNonNull(updatedArguments, "updatedArguments");
        }
    }
}
