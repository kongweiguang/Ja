/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.suspension;

import io.github.kongweiguang.ja.agent.domain.run.RunKey;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Durable batch of suspension items sharing one optimistic-lock revision, wake-up transition, and
 * run-engine consumption boundary.
 *
 * @author kongweiguang
 * @param batchId unique batch identity scoped to the run
 * @param run owning run key
 * @param revision monotonic optimistic-lock revision incremented on every batch mutation
 * @param state current batch lifecycle state
 * @param items immutable non-empty list of suspension items in original ordinal order
 * @param createdAt batch creation timestamp
 * @param readyAt timestamp when the last item resolved and the batch transitioned to {@link SuspensionState#READY}
 */
public record SuspensionBatch(
        String batchId,
        RunKey run,
        long revision,
        SuspensionState state,
        List<SuspensionItem> items,
        Instant createdAt,
        Instant readyAt) {
    /** Validates identity, revision, required timestamps, and takes an immutable non-empty copy of items. */
    public SuspensionBatch {
        batchId = SuspensionValidation.requireId(batchId, "batchId");
        Objects.requireNonNull(run, "run");
        SuspensionValidation.requireNonNegative(revision, "revision");
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(items, "items");
        items = List.copyOf(items);
        if (items.isEmpty()) {
            throw new IllegalArgumentException("items cannot be empty");
        }
        Objects.requireNonNull(createdAt, "createdAt");
    }

    /** Returns {@code true} only when every item in this batch has reached a resolved state. */
    public boolean allResolved() {
        for (SuspensionItem item : items) {
            if (!item.state().isResolved()) {
                return false;
            }
        }
        return true;
    }
}
