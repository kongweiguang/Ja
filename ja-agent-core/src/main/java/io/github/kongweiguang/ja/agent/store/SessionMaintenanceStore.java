/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store;

import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.session.SessionSnapshot;

import java.time.Instant;
import java.util.List;

/**
 * Administrative session listing, archival, and purge port separated from hot execution paths.
 *
 * <p>Implementations reject archiving or purging sessions with active, suspended, or
 * {@code OUTCOME_UNKNOWN} runs.
 *
 * @author kongweiguang
 */
public interface SessionMaintenanceStore {
    /** Lists session headers within one tenant/user partition using bounded pagination. */
    List<SessionSnapshot> listSessions(String tenantId, String userId, int limit, int offset);

    /** Lists session headers across all tenant/user partitions using bounded pagination. */
    List<SessionSnapshot> listAllSessions(int limit, int offset);

    /** Marks an idle session as archived at {@code now} and returns the updated snapshot. */
    SessionSnapshot archive(SessionKey key, Instant now);

    /** Permanently deletes an idle or archived session and all dependent records. */
    void purge(SessionKey key);

    /**
     * Safely purges up to {@code batchSize} archived sessions whose archive timestamp is strictly
     * before {@code cutoff}, skipping any session with active, suspended, or
     * {@code OUTCOME_UNKNOWN} runs.
     *
     * <p>Dependent operation bindings and run journal events are deleted strictly alongside their
     * owning archived session so idempotency guarantees and replay histories remain intact for live
     * sessions.
     */
    RetentionBatchResult purgeArchivedSessionsBefore(Instant cutoff, int batchSize);
}
