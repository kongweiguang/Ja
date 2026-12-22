/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.middleware;

import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import java.util.Objects;

/**
 * Sealed preflight decision evaluated before any tool side effect occurs.
 *
 * <p>Transformed arguments must re-enter Schema validation, and suspension decisions freeze the
 * enclosing tool batch under a unified {@code SuspensionBatch}.
 *
 * @author kongweiguang
 */
public sealed interface GuardrailDecision permits
        GuardrailDecision.Allow,
        GuardrailDecision.Deny,
        GuardrailDecision.Transform,
        GuardrailDecision.AskApproval,
        GuardrailDecision.AskInput {
    /** Permits evaluation to continue with the current immutable arguments. */
    record Allow() implements GuardrailDecision {
    }

    /** Rejects execution with a model-safe explanation. */
    record Deny(String reason) implements GuardrailDecision {
        /** Rejects a missing denial reason so callers always receive an actionable explanation. */
        public Deny {
            Objects.requireNonNull(reason, "reason");
        }
    }

    /** Replaces arguments and forces revalidation before any tool execution proceeds. */
    record Transform(JsonObject arguments) implements GuardrailDecision {
        /** Rejects null replacement arguments. */
        public Transform {
            Objects.requireNonNull(arguments, "arguments");
        }
    }

    /**
     * Suspends the tool batch for explicit human approval carrying a redacted argument summary so
     * reviewers never see raw secrets or unauthorized fields.
     */
    record AskApproval(String reason, JsonObject argumentSummary) implements GuardrailDecision {
        /** Validates that approval requests carry a non-blank reason and non-null summary. */
        public AskApproval {
            Objects.requireNonNull(reason, "reason");
            if (reason.isBlank()) {
                throw new IllegalArgumentException("reason cannot be blank");
            }
            Objects.requireNonNull(argumentSummary, "argumentSummary");
        }
    }

    /** Suspends the tool batch to collect structured user input validated against {@code schema}. */
    record AskInput(String title, String description, JsonObject schema) implements GuardrailDecision {
        /** Validates that interactive prompts carry a non-blank title, description, and schema. */
        public AskInput {
            Objects.requireNonNull(title, "title");
            if (title.isBlank()) {
                throw new IllegalArgumentException("title cannot be blank");
            }
            Objects.requireNonNull(description, "description");
            Objects.requireNonNull(schema, "schema");
        }
    }
}
