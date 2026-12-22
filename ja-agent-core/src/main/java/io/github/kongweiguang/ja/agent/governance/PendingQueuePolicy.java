/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.governance;

import io.github.kongweiguang.ja.ai.error.JaException;

/**
 * Memory bounds enforced on per-run pending steering and follow-up message queues.
 *
 * <p>Bounding both item count and estimated payload bytes prevents slow or stuck runs from
 * exhausting heap or exceeding checkpoint persistence limits during enqueue and recovery.
 *
 * @author kongweiguang
 * @param maxItems maximum number of queued messages permitted across a pending queue
 * @param maxBytes maximum cumulative serialized byte budget permitted across a pending queue
 */
public record PendingQueuePolicy(int maxItems, long maxBytes) {
    private static final PendingQueuePolicy DEFAULTS =
            new PendingQueuePolicy(64, 2L * 1024L * 1024L);

    /** Rejects non-positive item or byte limits so queues cannot silently become disabled or unbounded. */
    public PendingQueuePolicy {
        if (maxItems <= 0) {
            throw JaException.invalidArgument("maxItems must be positive");
        }
        if (maxBytes <= 0L) {
            throw JaException.invalidArgument("maxBytes must be positive");
        }
    }

    /** Returns conservative default queue bounds: 64 items and 2 MiB cumulative payload. */
    public static PendingQueuePolicy defaults() {
        return DEFAULTS;
    }
}
