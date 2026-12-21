/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.stream;

import java.time.Instant;
import java.util.Objects;

/**
 * Event envelope with a monotonic sequence suitable for history replay and Last-Event-ID recovery.
 *
 * @author kongweiguang
 * @param sequence one-based monotonic sequence
 * @param timestamp publication time
 * @param event payload
 */
public record SequencedEvent<E>(long sequence, Instant timestamp, E event) {
    /** Rejects invalid envelopes at the publication boundary. */
    public SequencedEvent {
        if (sequence <= 0) {
            throw new IllegalArgumentException("sequence must be positive");
        }
        Objects.requireNonNull(timestamp, "timestamp");
        Objects.requireNonNull(event, "event");
    }
}
