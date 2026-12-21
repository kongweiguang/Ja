/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.session;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Versioned session-tree storage port implemented consistently by memory, JSONL, and JDBC adapters.
 *
 * @author kongweiguang
 */
public interface SessionStore {
    /** Creates an empty session tree or rejects a duplicate identity. */
    SessionSnapshot createSession(SessionKey key, String title, Map<String, String> metadata);

    /** Finds a session header by global session identity. */
    Optional<SessionSnapshot> findSession(String sessionId);

    /** Lists headers in one tenant/user partition using zero-based offset and a bounded limit. */
    List<SessionSnapshot> listSessions(String tenantId, String userId, int limit, int offset);

    /** Deletes a session and all of its entries; repeated deletion has no additional effect. */
    void deleteSession(String sessionId);

    /**
     * Appends a linear batch at the current tip using compare-and-set version and tip checks.
     *
     * @throws SessionConflictException when either expected value is stale
     */
    SessionSnapshot appendEntries(
            String sessionId,
            long expectedVersion,
            String expectedTipEntryId,
            List<SessionEntry> entries);

    /** Moves only the tip pointer to an existing entry, preserving every historical branch. */
    SessionSnapshot switchTip(String sessionId, long expectedVersion, String targetEntryId);

    /** Updates title and metadata using the same optimistic-lock discipline as append. */
    SessionSnapshot updateMetadata(
            String sessionId, long expectedVersion, String title, Map<String, String> metadata);

    /** Loads every entry in stable append order, including entries outside the active path. */
    List<SessionEntry> loadEntries(String sessionId);

    /** Finds the run previously recorded for an idempotency key. */
    Optional<String> findRunIdByOperationKey(String sessionId, String operationKey);

    /** Records an operation key once and never silently replaces a different run identity. */
    void recordRunOperation(String sessionId, String operationKey, String runId);
}
