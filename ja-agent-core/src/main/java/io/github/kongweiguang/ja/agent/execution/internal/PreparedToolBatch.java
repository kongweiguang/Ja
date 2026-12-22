/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.execution.internal;

import io.github.kongweiguang.ja.agent.execution.intent.ToolIntent;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntentState;
import io.github.kongweiguang.ja.agent.suspension.SuspensionBatch;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Immutable output of side-effect-free full-batch preflight before any tool executes.
 *
 * <p>Carries both the frozen {@link ToolIntent} ledger rows in assistant call order (including
 * calls already closed as {@code REJECTED}, {@code FAILED}, or {@code CANCELLED}) and the optional
 * unified {@link SuspensionBatch} covering approvals, interactive user input, and child waits.
 *
 * @author kongweiguang
 * @param batchId identity shared by all intents and any suspension batch created in this pass
 * @param intents frozen tool intents in exact original assistant call order
 * @param suspensionBatch optional open suspension batch when at least one call must suspend
 * @param policyRevision approval policy revision captured during preflight
 */
public record PreparedToolBatch(
        String batchId,
        List<ToolIntent> intents,
        Optional<SuspensionBatch> suspensionBatch,
        String policyRevision) {
    /** Validates non-null identifiers and defensively copies the ordered intent list. */
    public PreparedToolBatch {
        Objects.requireNonNull(batchId, "batchId");
        if (batchId.isBlank()) {
            throw new IllegalArgumentException("batchId cannot be blank");
        }
        intents = List.copyOf(Objects.requireNonNull(intents, "intents"));
        suspensionBatch = Objects.requireNonNull(suspensionBatch, "suspensionBatch");
        Objects.requireNonNull(policyRevision, "policyRevision");
        if (policyRevision.isBlank()) {
            throw new IllegalArgumentException("policyRevision cannot be blank");
        }
    }

    /** Returns whether the batch must persist its suspension batch before executing any tool. */
    public boolean requiresSuspension() {
        return suspensionBatch.isPresent();
    }

    /** Returns intents remaining in {@link ToolIntentState#PREPARED} awaiting execution or resolution. */
    public List<ToolIntent> preparedIntents() {
        return intents.stream()
                .filter(intent -> intent.state() == ToolIntentState.PREPARED)
                .toList();
    }

    /** Returns intents already resolved during preflight without dispatching any tool code. */
    public List<ToolIntent> preflightResolvedIntents() {
        return intents.stream()
                .filter(intent -> intent.state().isTerminal())
                .toList();
    }
}
