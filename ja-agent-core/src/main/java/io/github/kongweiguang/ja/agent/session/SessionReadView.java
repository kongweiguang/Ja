/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.session;

import io.github.kongweiguang.ja.agent.context.CompactionPayload;

import java.util.List;
import java.util.Objects;

/**
 * Single-transaction consistent view of a session header and its active path from the effective
 * compaction boundary through the current tip.
 *
 * @author kongweiguang
 * @param session immutable session header observed at {@code revision}
 * @param boundary effective compaction boundary preceding {@code activeEntries}, or {@code null}
 * @param activeEntries active-path entries in root-to-tip order after {@code boundary}
 * @param revision session mutation revision observed when this snapshot was read
 */
public record SessionReadView(
        SessionSnapshot session,
        CompactionPayload boundary,
        List<SessionEntry> activeEntries,
        long revision) {
    /** Validates required fields and freezes the active entry slice. */
    public SessionReadView {
        session = Objects.requireNonNull(session, "session");
        activeEntries = List.copyOf(Objects.requireNonNull(activeEntries, "activeEntries"));
        if (revision < 0L) {
            throw new IllegalArgumentException("revision cannot be negative");
        }
    }
}
