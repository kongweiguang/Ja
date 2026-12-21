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
 * @param title optional display title
 * @param metadata immutable extension metadata
 * @param createdAt creation timestamp
 * @param updatedAt last mutation timestamp
 */
public record SessionSnapshot(
        SessionKey key,
        long version,
        String tipEntryId,
        String title,
        Map<String, String> metadata,
        Instant createdAt,
        Instant updatedAt) {
    /** Takes an immutable metadata snapshot and validates the version. */
    public SessionSnapshot {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(metadata, "metadata");
        Objects.requireNonNull(createdAt, "createdAt");
        Objects.requireNonNull(updatedAt, "updatedAt");
        if (version < 0) {
            throw new IllegalArgumentException("version cannot be negative");
        }
        LinkedHashMap<String, String> copy = new LinkedHashMap<>();
        metadata.forEach((name, value) -> copy.put(
                Objects.requireNonNull(name, "metadata name"), Objects.requireNonNull(value, "metadata value")));
        metadata = Collections.unmodifiableMap(copy);
    }

    /** Returns the session identity without requiring callers to traverse the key. */
    public String sessionId() {
        return key.sessionId();
    }
}
