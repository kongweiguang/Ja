/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.suspension;

import io.github.kongweiguang.ja.agent.domain.run.RunKey;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import java.util.Objects;

/**
 * Persisted outcome snapshot for one awaited child run captured inside a {@link ChildWaitResult}.
 *
 * @author kongweiguang
 * @param childKey identity of the child run
 * @param state observed state of the child run when the wait completed
 * @param summaryText optional human- or model-readable text summary
 * @param structuredValue optional structured output value when the child produced one
 * @param errorMessage optional sanitized failure message when the child failed or was cancelled
 */
public record ChildOutcomeSummary(
        RunKey childKey,
        RunState state,
        String summaryText,
        JsonObject structuredValue,
        String errorMessage) {
    /** Requires non-null child identity and observed run state. */
    public ChildOutcomeSummary {
        Objects.requireNonNull(childKey, "childKey");
        Objects.requireNonNull(state, "state");
    }
}
