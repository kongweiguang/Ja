/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store;

import io.github.kongweiguang.ja.agent.delivery.LiveEventChannel;

import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;

/**
 * Persisted milestone event record in a run's append-only journal.
 *
 * <p>Journal rows store only durable milestone metadata and optional entry references; token deltas
 * belong solely to {@link LiveEventChannel}.
 *
 * @author kongweiguang
 * @param run tenant-scoped run owning this event
 * @param cursor monotonically increasing positive sequence assigned by the store transaction
 * @param eventType stable milestone event type name
 * @param entryId optional session entry reference associated with this milestone
 * @param payload redacted milestone metadata JSON
 * @param createdAt persistence timestamp truncated to milliseconds
 */
public record JournalEvent(
        RunKey run,
        long cursor,
        String eventType,
        String entryId,
        JsonObject payload,
        Instant createdAt) {
    /** Validates identity, positive cursor, metadata fields, and millisecond timestamp precision. */
    public JournalEvent {
        run = Objects.requireNonNull(run, "run");
        if (cursor < 1L) {
            throw new IllegalArgumentException("cursor must be positive");
        }
        if (eventType == null || eventType.isBlank()) {
            throw new IllegalArgumentException("eventType cannot be blank");
        }
        if (entryId != null && entryId.isBlank()) {
            throw new IllegalArgumentException("entryId cannot be blank");
        }
        payload = Objects.requireNonNull(payload, "payload");
        createdAt = Objects.requireNonNull(createdAt, "createdAt").truncatedTo(ChronoUnit.MILLIS);
    }
}
