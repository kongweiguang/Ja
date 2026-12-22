/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store;

import io.github.kongweiguang.ja.agent.run.RunKey;
import java.util.Objects;

/**
 * Command requesting durable cancellation of a run identified by {@code runKey}.
 *
 * @author kongweiguang
 * @param runKey tenant-scoped target run identity
 * @param operationKey non-blank idempotency key deduplicating repeated cancellation requests
 * @param actor non-blank identity of the caller requesting cancellation
 * @param reason non-blank rationale recorded in the durable {@link CancellationIntent}
 */
public record CancelRequest(
        RunKey runKey,
        String operationKey,
        String actor,
        String reason) {

    /** Validates required target identity and cancellation audit fields. */
    public CancelRequest {
        runKey = Objects.requireNonNull(runKey, "runKey");
        operationKey = requireNonBlank(operationKey, "operationKey");
        actor = requireNonBlank(actor, "actor");
        reason = requireNonBlank(reason, "reason");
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
