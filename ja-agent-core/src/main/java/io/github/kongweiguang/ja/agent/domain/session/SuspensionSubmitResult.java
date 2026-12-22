/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.session;

import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionItem;
import java.util.Objects;

/**
 * Atomic outcome of submitting one answer or decision to a {@link SuspensionBatch}.
 *
 * @author kongweiguang
 * @param batch updated suspension batch snapshot
 * @param item updated suspension item snapshot
 * @param idempotentReplay {@code true} when the submission's operation key was already committed
 * @param becameReady {@code true} when this submission transitioned the batch to {@code READY}
 */
public record SuspensionSubmitResult(
        SuspensionBatch batch,
        SuspensionItem item,
        boolean idempotentReplay,
        boolean becameReady) {
    /** Rejects missing batch or item snapshots. */
    public SuspensionSubmitResult {
        batch = Objects.requireNonNull(batch, "batch");
        item = Objects.requireNonNull(item, "item");
    }
}
