/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.intent;

import io.github.kongweiguang.ja.agent.domain.run.RunKey;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import java.util.Objects;

/**
 * Audited command submitted by an operator to resolve an ambiguous tool execution outcome.
 *
 * <p>Requires {@code expectedRevision} and {@code operationKey} so concurrent or retried operator
 * actions remain strictly idempotent and cannot overwrite newer run state.
 *
 * @author kongweiguang
 * @param run owning run key
 * @param batchId tool batch identifier containing the intent
 * @param callIndex zero-based call index within the batch
 * @param expectedRevision optimistic concurrency revision expected on the run checkpoint
 * @param disposition chosen manual resolution action
 * @param actor authenticated operator identity recorded for auditability
 * @param reason explicit justification for the disposition
 * @param operationKey idempotency key deduplicating repeated submissions of the same decision
 * @param confirmedResult verified result, required for {@link OutcomeDisposition#CONFIRM_SUCCEEDED}
 *     and {@link OutcomeDisposition#CONFIRM_FAILED}
 */
public record OutcomeResolutionRequest(
        RunKey run,
        String batchId,
        int callIndex,
        long expectedRevision,
        OutcomeDisposition disposition,
        String actor,
        String reason,
        String operationKey,
        ToolResult confirmedResult) {

    /** Validates audit metadata, bounds, and disposition-specific result requirements. */
    public OutcomeResolutionRequest {
        Objects.requireNonNull(run, "run");
        requireNonBlank(batchId, "batchId");
        if (callIndex < 0) {
            throw new IllegalArgumentException("callIndex cannot be negative");
        }
        if (expectedRevision < 0L) {
            throw new IllegalArgumentException("expectedRevision cannot be negative");
        }
        Objects.requireNonNull(disposition, "disposition");
        requireNonBlank(actor, "actor");
        requireNonBlank(reason, "reason");
        requireNonBlank(operationKey, "operationKey");
        if ((disposition == OutcomeDisposition.CONFIRM_SUCCEEDED
                        || disposition == OutcomeDisposition.CONFIRM_FAILED)
                && confirmedResult == null) {
            throw new IllegalArgumentException(
                    "confirmedResult is required when disposition is " + disposition);
        }
    }

    /** Rejects null or blank string fields consistently across record invariants. */
    private static String requireNonBlank(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isBlank()) {
            throw new IllegalArgumentException(name + " cannot be blank");
        }
        return value;
    }
}
