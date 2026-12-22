/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;

/**
 * Durable, monotonic cancellation intent decoupled from execution ownership and lease state.
 *
 * <p>Persisting cancellation as an explicit intent allows cross-node callers to request
 * termination without mutating {@code ownerId}, {@code generation}, or optimistic
 * {@code run_revision} while another node holds a live lease and may still need to commit a
 * confirmed outcome for an in-flight non-{@code SAFE} tool call.
 *
 * @author kongweiguang
 * @param operationKey non-blank idempotency key identifying the cancellation request
 * @param actor non-blank identity of the user, system, or operator requesting cancellation
 * @param reason non-blank human-readable rationale for cancellation
 * @param requestedAt timestamp when cancellation was first accepted, truncated to milliseconds
 */
public record CancellationIntent(
        String operationKey,
        String actor,
        String reason,
        Instant requestedAt) {

    /** Validates required audit fields and truncates {@code requestedAt} to millisecond precision. */
    public CancellationIntent {
        operationKey = requireNonBlank(operationKey, "operationKey");
        actor = requireNonBlank(actor, "actor");
        reason = requireNonBlank(reason, "reason");
        requestedAt = Objects.requireNonNull(requestedAt, "requestedAt").truncatedTo(ChronoUnit.MILLIS);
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
