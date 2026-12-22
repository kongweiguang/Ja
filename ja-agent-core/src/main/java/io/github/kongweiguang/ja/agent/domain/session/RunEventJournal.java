/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.session;

import io.github.kongweiguang.ja.agent.domain.run.RunKey;
import java.util.List;
import java.util.Optional;

/**
 * Durable append-only milestone journal read port backing reconnect replay and authoritative
 * run snapshots.
 *
 * @author kongweiguang
 */
public interface RunEventJournal {
    /** Reads up to {@code limit} milestone events strictly after {@code afterCursor} in cursor order. */
    List<JournalEvent> readAfter(RunKey runKey, long afterCursor, int limit);

    /** Returns the highest committed journal cursor for {@code runKey}, or {@code 0L} when empty. */
    long highWatermark(RunKey runKey);

    /** Returns the latest persisted {@link StoredRun} snapshot for reconnect reconciliation. */
    Optional<StoredRun> snapshot(RunKey runKey);
}
