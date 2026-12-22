/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.delivery;

import io.github.kongweiguang.ja.ai.domain.error.JaException;

/**
 * Dual-channel delivery position separating durable journal replay from ephemeral live streams.
 *
 * @author kongweiguang
 * @param journalCursor highest durable milestone cursor already observed
 * @param streamEpoch epoch identifier of the live event channel instance
 * @param liveSequence highest live sequence number observed within {@code streamEpoch}
 */
public record DeliveryCursor(long journalCursor, long streamEpoch, long liveSequence) {
    /** Initial cursor positioned before any committed milestone or live event. */
    public static final DeliveryCursor START = new DeliveryCursor(0L, 0L, 0L);

    /** Rejects negative cursor or sequence coordinates. */
    public DeliveryCursor {
        if (journalCursor < 0L) {
            throw JaException.invalidArgument("journalCursor cannot be negative");
        }
        if (streamEpoch < 0L) {
            throw JaException.invalidArgument("streamEpoch cannot be negative");
        }
        if (liveSequence < 0L) {
            throw JaException.invalidArgument("liveSequence cannot be negative");
        }
    }
}
