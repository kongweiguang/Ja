/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.session;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;

/**
 * Durable fencing token for one run execution generation.
 *
 * <p>Owner identity alone is insufficient because a recovered runtime may reclaim the same run.
 * The monotonically increasing generation distinguishes that new execution from every stale
 * handle. The lease deadline controls when another runtime may acquire the next generation; it is
 * deliberately not part of token equality because heartbeat renewal must not invalidate the
 * executing handle.
 *
 * @author kongweiguang
 * @param executionOwner unique runtime owner identity
 * @param executionGeneration monotonically increasing fencing generation, starting at one
 * @param leaseExpiresAt absolute recovery lease deadline, nullable only for legacy unowned runs
 */
public record RunOwnership(
        String executionOwner, long executionGeneration, Instant leaseExpiresAt) {
    /** Default lease used by direct store calls which do not supply a runtime configuration. */
    public static final Duration DEFAULT_LEASE = Duration.ofMinutes(5);

    /** Validates the fencing token and normalizes timestamps to the store's millisecond precision. */
    public RunOwnership {
        Objects.requireNonNull(executionOwner, "executionOwner");
        if (executionOwner.isBlank()) {
            throw new IllegalArgumentException("executionOwner cannot be blank");
        }
        if (executionGeneration < 1L) {
            throw new IllegalArgumentException("executionGeneration must be at least one");
        }
        if (leaseExpiresAt != null) {
            leaseExpiresAt = leaseExpiresAt.truncatedTo(ChronoUnit.MILLIS);
        }
    }

    /** Creates the first owned generation with an absolute lease deadline. */
    public static RunOwnership first(String ownerId, Instant leaseExpiresAt) {
        return new RunOwnership(ownerId, 1L, leaseExpiresAt);
    }

    /** Returns whether this token and another token identify the same owner and generation. */
    public boolean matches(RunOwnership other) {
        return other != null
                && executionGeneration == other.executionGeneration
                && executionOwner.equals(other.executionOwner);
    }

    /** Returns whether the recovery lease is expired at the supplied instant. */
    public boolean isExpiredAt(Instant now) {
        Objects.requireNonNull(now, "now");
        return leaseExpiresAt != null && !now.isBefore(leaseExpiresAt);
    }
}
