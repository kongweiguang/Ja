/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store;

/**
 * Bounded batch summary returned by {@link SessionMaintenanceStore#purgeArchivedSessionsBefore}.
 *
 * @author kongweiguang
 * @param inspected number of candidate archived sessions examined in this batch
 * @param purged number of archived sessions permanently deleted with dependent rows
 * @param skipped number of candidate sessions retained due to active, blocked, or concurrent state
 */
public record RetentionBatchResult(
        int inspected,
        int purged,
        int skipped) {

    /** Shared empty batch summary when no eligible archived sessions exist. */
    public static final RetentionBatchResult EMPTY = new RetentionBatchResult(0, 0, 0);

    /** Rejects negative batch counters. */
    public RetentionBatchResult {
        if (inspected < 0) {
            throw new IllegalArgumentException("inspected cannot be negative");
        }
        if (purged < 0) {
            throw new IllegalArgumentException("purged cannot be negative");
        }
        if (skipped < 0) {
            throw new IllegalArgumentException("skipped cannot be negative");
        }
    }
}
