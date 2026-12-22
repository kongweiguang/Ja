/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store;

import io.github.kongweiguang.ja.agent.store.command.RunCommit;
import io.github.kongweiguang.ja.agent.store.command.StartRunCommand;

import io.github.kongweiguang.ja.ai.json.JsonObject;
import java.util.Objects;

/**
 * Unassigned milestone event submitted inside a {@link RunCommit} or {@link StartRunCommand}.
 *
 * <p>Cursors and timestamps are assigned atomically inside the store transaction so concurrent
 * writers never guess sequence numbers before acquiring row locks.
 *
 * @author kongweiguang
 * @param eventType stable milestone event type name
 * @param entryId optional session entry reference associated with this milestone
 * @param payload redacted milestone metadata JSON
 */
public record JournalEventDraft(
        String eventType,
        String entryId,
        JsonObject payload) {
    /** Validates required event metadata and rejects blank optional entry identifiers. */
    public JournalEventDraft {
        if (eventType == null || eventType.isBlank()) {
            throw new IllegalArgumentException("eventType cannot be blank");
        }
        if (entryId != null && entryId.isBlank()) {
            throw new IllegalArgumentException("entryId cannot be blank");
        }
        payload = Objects.requireNonNull(payload, "payload");
    }
}
