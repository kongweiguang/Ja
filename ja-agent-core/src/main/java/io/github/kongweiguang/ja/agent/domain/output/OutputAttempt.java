/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.output;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import java.util.List;

/**
 * Immutable description of the structured-output attempt currently being prepared or extracted.
 *
 * @author kongweiguang
 * @param correctionIndex zero-based correction attempt index
 * @param finalOnly whether only the final structured answer may be emitted
 * @param previousViolations validation failures from earlier attempts
 */
public record OutputAttempt(
        int correctionIndex,
        boolean finalOnly,
        List<OutputViolation> previousViolations) {
    /** Defensively copies prior violations and rejects negative attempt indexes. */
    public OutputAttempt {
        if (correctionIndex < 0) {
            throw JaException.invalidArgument("correctionIndex must not be negative");
        }
        if (previousViolations == null) {
            throw JaException.invalidArgument("previousViolations is required");
        }
        previousViolations = List.copyOf(previousViolations);
    }
}
