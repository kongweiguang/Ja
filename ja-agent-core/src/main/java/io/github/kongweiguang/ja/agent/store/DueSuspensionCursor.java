/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store;

import io.github.kongweiguang.ja.agent.suspension.DueSuspension;
import java.util.Objects;

/**
 * Composite keyset cursor for {@link SuspensionStore#findDue}.
 *
 * <p>Extending the ordering tuple beyond {@code itemId} guarantees deterministic, skip-free
 * pagination across tenants, users, sessions, runs, and batches sharing identical local item IDs.
 *
 * @author kongweiguang
 * @param itemId primary ordering key matching {@code DueSuspension.itemId()}
 * @param tenantId owning tenant partition identifier
 * @param userId owning user partition identifier
 * @param sessionId owning session identifier
 * @param runId owning run identifier
 * @param batchId owning suspension batch identifier
 */
public record DueSuspensionCursor(
        String itemId,
        String tenantId,
        String userId,
        String sessionId,
        String runId,
        String batchId) implements Comparable<DueSuspensionCursor> {

    /** Rejects null or blank keyset components so SQL and in-memory comparisons stay total. */
    public DueSuspensionCursor {
        itemId = requireNonBlank(itemId, "itemId");
        tenantId = requireNonBlank(tenantId, "tenantId");
        userId = requireNonBlank(userId, "userId");
        sessionId = requireNonBlank(sessionId, "sessionId");
        runId = requireNonBlank(runId, "runId");
        batchId = requireNonBlank(batchId, "batchId");
    }

    /** Creates a cursor positioned strictly at the supplied overdue suspension projection. */
    public static DueSuspensionCursor of(DueSuspension due) {
        Objects.requireNonNull(due, "due");
        return new DueSuspensionCursor(
                due.itemId(),
                due.runKey().tenantId(),
                due.runKey().userId(),
                due.runKey().sessionId(),
                due.runKey().runId(),
                due.batchId());
    }

    /**
     * Compares cursors deterministically in exact
     * {@code (itemId, tenantId, userId, sessionId, runId, batchId)} order using
     * {@link String#compareTo(String)}.
     */
    @Override
    public int compareTo(DueSuspensionCursor other) {
        Objects.requireNonNull(other, "other");
        int cmp = this.itemId.compareTo(other.itemId);
        if (cmp != 0) {
            return cmp;
        }
        cmp = this.tenantId.compareTo(other.tenantId);
        if (cmp != 0) {
            return cmp;
        }
        cmp = this.userId.compareTo(other.userId);
        if (cmp != 0) {
            return cmp;
        }
        cmp = this.sessionId.compareTo(other.sessionId);
        if (cmp != 0) {
            return cmp;
        }
        cmp = this.runId.compareTo(other.runId);
        if (cmp != 0) {
            return cmp;
        }
        return this.batchId.compareTo(other.batchId);
    }

    /** Rejects null or blank string fields consistently across cursor components. */
    private static String requireNonBlank(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isBlank()) {
            throw new IllegalArgumentException(name + " cannot be blank");
        }
        return value;
    }
}
