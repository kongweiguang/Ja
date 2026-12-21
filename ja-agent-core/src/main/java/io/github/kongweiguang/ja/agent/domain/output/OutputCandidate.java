/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.output;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import java.util.List;

/**
 * Extracted outcome of one model turn for structured-output evaluation.
 *
 * @author kongweiguang
 */
public sealed interface OutputCandidate
        permits OutputCandidate.BusinessTools, OutputCandidate.Json, OutputCandidate.Invalid {
    /**
     * Assistant turn that still contains business tool calls and must continue the normal loop.
     *
     * @param assistant assistant message carrying business tool calls
     * @author kongweiguang
     */
    record BusinessTools(AssistantMessage assistant) implements OutputCandidate {
        /** Rejects a missing assistant message. */
        public BusinessTools {
            if (assistant == null) {
                throw JaException.invalidArgument("output candidate assistant is required");
            }
        }
    }

    /**
     * Candidate JSON payload extracted from the final assistant text.
     *
     * @param content raw JSON text to validate and decode
     * @author kongweiguang
     */
    record Json(String content) implements OutputCandidate {
        /** Rejects missing content so validators can report malformed JSON explicitly. */
        public Json {
            if (content == null) {
                throw JaException.invalidArgument("output candidate content is required");
            }
        }
    }

    /**
     * Invalid candidate carrying structured violations for correction or terminal failure.
     *
     * @param violations non-empty validation failures
     * @author kongweiguang
     */
    record Invalid(List<OutputViolation> violations) implements OutputCandidate {
        /** Copies violations and requires at least one concrete failure. */
        public Invalid {
            if (violations == null || violations.isEmpty()) {
                throw JaException.invalidArgument("output candidate violations must not be empty");
            }
            violations = List.copyOf(violations);
        }
    }
}
