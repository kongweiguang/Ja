/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.run;

import java.time.Instant;
import java.util.Objects;

/**
 * Monotonic ownership token fencing durable run mutations against stale or expired owners.
 *
 * @author kongweiguang
 * @param ownerId identifier of the runtime instance holding the lease
 * @param generation monotonically non-decreasing fencing generation
 * @param leaseUntil lease expiration instant evaluated against the authoritative clock
 */
public record ExecutionFence(String ownerId, long generation, Instant leaseUntil) {
    /** Rejects blank owner identities, negative generations, and missing lease expirations. */
    public ExecutionFence {
        Objects.requireNonNull(ownerId, "ownerId");
        if (ownerId.isBlank()) {
            throw new IllegalArgumentException("ownerId cannot be blank");
        }
        if (generation < 0L) {
            throw new IllegalArgumentException("generation cannot be negative");
        }
        Objects.requireNonNull(leaseUntil, "leaseUntil");
    }

    /**
     * Returns whether this lease has expired at {@code now} (inclusive of the expiry boundary).
     *
     * @param now current instant from the caller's clock
     * @return {@code true} when {@code leaseUntil <= now}
     */
    public boolean isExpiredAt(Instant now) {
        Objects.requireNonNull(now, "now");
        return !leaseUntil.isAfter(now);
    }

    /** Returns whether this fence matches the supplied owner identity and fencing generation. */
    public boolean matches(String ownerId, long generation) {
        return this.ownerId.equals(ownerId) && this.generation == generation;
    }
}
