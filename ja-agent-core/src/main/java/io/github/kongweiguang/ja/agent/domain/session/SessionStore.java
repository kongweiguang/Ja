/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.session;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Versioned session-tree storage port implemented consistently by memory, JSONL, and JDBC adapters.
 *
 * <p>Every operation is scoped by the full {@link SessionKey} tenant/user/session identity so callers
 * can never read, mutate, branch, delete, or reuse idempotency keys across tenant boundaries.
 *
 * @author kongweiguang
 */
public interface SessionStore {
    /**
     * Creates an empty session tree or rejects a duplicate identity.
     *
     * @param key full tenant-scoped session identity
     * @param title optional display title
     * @param metadata extension metadata
     * @return initial immutable snapshot
     */
    SessionSnapshot createSession(SessionKey key, String title, Map<String, String> metadata);

    /** Finds a session header by its full tenant-scoped identity. */
    Optional<SessionSnapshot> findSession(SessionKey key);

    /** Lists headers in one tenant/user partition using zero-based offset and a bounded limit. */
    List<SessionSnapshot> listSessions(String tenantId, String userId, int limit, int offset);

    /** Deletes a session and all of its entries; repeated deletion has no additional effect. */
    void deleteSession(SessionKey key);

    /**
     * Appends a linear batch at the current tip using compare-and-set version and tip checks.
     *
     * @throws SessionConflictException when either expected value is stale
     */
    SessionSnapshot appendEntries(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            List<SessionEntry> entries);

    /**
     * Atomically appends entries and binds an operation idempotency key in one store transaction.
     *
     * <p>When {@code operationKey} is already bound, entries are not appended and the snapshot version
     * is not advanced; the current snapshot and existing run id are returned with
     * {@code existingOperation=true}. Otherwise the optimistic-lock checks, entry append, and
     * {@code operationKey -> proposedRunId} binding succeed or fail as one unit.
     *
     * @param key full tenant-scoped session identity
     * @param expectedVersion optimistic-lock session version
     * @param expectedTipEntryId optimistic-lock tip entry id
     * @param entries entries to append when the operation is new
     * @param operationKey non-blank idempotency key
     * @param proposedRunId run identity bound to a new operation
     * @return immutable atomic outcome
     * @throws SessionConflictException when the operation is new and either optimistic lock is stale
     */
    OperationAppendResult appendEntriesWithOperation(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            List<SessionEntry> entries,
            String operationKey,
            String proposedRunId);

    /** Moves only the tip pointer to an existing entry, preserving every historical branch. */
    SessionSnapshot switchTip(SessionKey key, long expectedVersion, String targetEntryId);

    /** Updates title and metadata using the same optimistic-lock discipline as append. */
    SessionSnapshot updateMetadata(
            SessionKey key, long expectedVersion, String title, Map<String, String> metadata);

    /** Loads every entry in stable append order, including entries outside the active path. */
    List<SessionEntry> loadEntries(SessionKey key);

    /** Finds the run previously recorded for an idempotency key within one session identity. */
    Optional<String> findRunIdByOperationKey(SessionKey key, String operationKey);

    /** Records an operation key once and never silently replaces a different run identity. */
    void recordRunOperation(SessionKey key, String operationKey, String runId);

    /**
     * Records the internal completion marker for one public operation key.
     *
     * <p>Public callers cannot write the reserved completion namespace through
     * {@link #recordRunOperation}; core stores override this method to persist the marker while still
     * enforcing the public operation-key validation boundary.
     */
    default void recordCompletedOperation(SessionKey key, String operationKey, String runId) {
        recordRunOperation(
                Objects.requireNonNull(key, "key"),
                OperationKeys.completedKey(operationKey),
                OperationKeys.requireValidRunId(runId));
    }

    /**
     * Immutable result of an atomic append-with-operation transaction.
     *
     * @param snapshot current snapshot after the atomic operation, or unchanged snapshot for an existing key
     * @param runId existing or newly bound run identity
     * @param existingOperation whether the operation key was already bound before this call
     * @author kongweiguang
     */
    record OperationAppendResult(SessionSnapshot snapshot, String runId, boolean existingOperation) {
        /** Validates that every outcome field is present. */
        public OperationAppendResult {
            Objects.requireNonNull(snapshot, "snapshot");
            Objects.requireNonNull(runId, "runId");
            if (runId.isBlank()) {
                throw new IllegalArgumentException("runId cannot be blank");
            }
        }
    }
}
