/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.session;

import io.github.kongweiguang.ja.agent.context.CompactionPayload;
import io.github.kongweiguang.ja.agent.store.codec.MessageCodec;

import io.github.kongweiguang.ja.ai.json.JsonValue;
import io.github.kongweiguang.ja.ai.model.Message;
import java.time.Instant;
import java.util.Objects;

/**
 * Immutable append-only tree node; history is never updated in place.
 *
 * @author kongweiguang
 * @param id globally unique entry identity
 * @param sessionId owning session identity
 * @param parentId parent entry identity, or {@code null} for a root
 * @param revision session version at which this entry was appended
 * @param type node category
 * @param payload category-specific JSON payload
 * @param createdAt creation timestamp
 */
public record SessionEntry(
        String id,
        String sessionId,
        String parentId,
        long revision,
        EntryType type,
        JsonValue payload,
        Instant createdAt) {
    /** Rejects incomplete node identity and negative revisions. */
    public SessionEntry {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(payload, "payload");
        Objects.requireNonNull(createdAt, "createdAt");
        if (revision < 0) {
            throw new IllegalArgumentException("revision cannot be negative");
        }
    }

    /** Creates a message node using the canonical session message codec. */
    public static SessionEntry message(
            String id,
            String sessionId,
            String parentId,
            long revision,
            Message message,
            Instant createdAt) {
        return new SessionEntry(
                id, sessionId, parentId, revision, EntryType.MESSAGE, MessageCodec.toJson(message), createdAt);
    }

    /** Creates a compaction node using the canonical compaction payload codec. */
    public static SessionEntry compaction(
            String id,
            String sessionId,
            String parentId,
            long revision,
            CompactionPayload compaction,
            Instant createdAt) {
        return new SessionEntry(
                id,
                sessionId,
                parentId,
                revision,
                EntryType.COMPACTION,
                compaction.toJson(),
                createdAt);
    }
}
