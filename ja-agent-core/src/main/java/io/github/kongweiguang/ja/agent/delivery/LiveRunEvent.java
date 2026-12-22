/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.delivery;

import io.github.kongweiguang.ja.agent.event.AgentEvent;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.ai.error.JaException;
import java.util.Objects;

/**
 * Envelope published on {@link LiveEventChannel} pairing an {@link AgentEvent} with its live
 * stream coordinates and optional committed durable journal cursor.
 *
 * <p>Persisted milestone events carry a positive {@code journalCursor} so delivery engines can
 * deduplicate live copies against journal replay in O(1) memory without payload heuristics.
 * Ephemeral streaming deltas (for example token deltas) leave {@code journalCursor} {@code null}.
 *
 * @author kongweiguang
 * @param runKey tenant-scoped run identity owning this event
 * @param streamEpoch non-negative live channel epoch identifier
 * @param liveSequence non-negative live sequence number within {@code streamEpoch}
 * @param journalCursor committed durable journal cursor when persisted, or {@code null} when ephemeral
 * @param event non-null domain lifecycle or streaming event
 */
public record LiveRunEvent(
        RunKey runKey,
        long streamEpoch,
        long liveSequence,
        Long journalCursor,
        AgentEvent event) {

    /** Validates required identity/payload references and cursor sign constraints. */
    public LiveRunEvent {
        Objects.requireNonNull(runKey, "runKey");
        if (streamEpoch < 0L) {
            throw JaException.invalidArgument("streamEpoch cannot be negative");
        }
        if (liveSequence < 0L) {
            throw JaException.invalidArgument("liveSequence cannot be negative");
        }
        if (journalCursor != null && journalCursor <= 0L) {
            throw JaException.invalidArgument("journalCursor must be positive when present");
        }
        Objects.requireNonNull(event, "event");
    }

    /** Returns whether this live event is backed by a committed durable journal row. */
    public boolean hasJournalCursor() {
        return journalCursor != null;
    }
}
