/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.session;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable session header and optimistic-lock version independent of its entry list.
 *
 * @author kongweiguang
 * @param key tenant-scoped identity
 * @param version mutation version used for compare-and-set
 * @param tipEntryId current active-path tip, or {@code null} for an empty tree
 * @param activeRunId run currently holding the session write slot, or {@code null} when idle
 * @param title optional display title
 * @param metadata immutable extension metadata
 * @param createdAt creation timestamp
 * @param updatedAt last mutation timestamp
 * @param archivedAt archival timestamp, or {@code null} while active
 */
public record SessionSnapshot(
        SessionKey key,
        long version,
        String tipEntryId,
        String activeRunId,
        String title,
        Map<String, String> metadata,
        Instant createdAt,
        Instant updatedAt,
        Instant archivedAt) {
    /** Takes an immutable metadata snapshot and validates version and optional run identity. */
    public SessionSnapshot {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(metadata, "metadata");
        Objects.requireNonNull(createdAt, "createdAt");
        Objects.requireNonNull(updatedAt, "updatedAt");
        if (version < 0L) {
            throw new IllegalArgumentException("version cannot be negative");
        }
        if (activeRunId != null && activeRunId.isBlank()) {
            throw new IllegalArgumentException("activeRunId cannot be blank");
        }
        LinkedHashMap<String, String> copy = new LinkedHashMap<>();
        metadata.forEach((name, value) -> copy.put(
                Objects.requireNonNull(name, "metadata name"),
                Objects.requireNonNull(value, "metadata value")));
        metadata = Collections.unmodifiableMap(copy);
    }

    /** Returns the session identity without requiring callers to traverse the key. */
    public String sessionId() {
        return key.sessionId();
    }
}
