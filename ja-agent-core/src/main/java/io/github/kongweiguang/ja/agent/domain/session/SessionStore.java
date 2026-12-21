/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.session;

import io.github.kongweiguang.ja.agent.domain.subrun.InitialContextSeed;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Versioned session-tree storage port implemented consistently by memory, JSONL, and JDBC adapters.
 *
 * <p>Every operation is scoped by the full {@link SessionKey} tenant/user/session identity so callers
 * can never read, mutate, branch, delete, or reuse idempotency keys across tenant boundaries. The
 * store also owns atomic approval-batch transactions through {@link ApprovalStore} and rejects
 * direct session mutations while an open approval batch exists.
 *
 * @author kongweiguang
 */
public interface SessionStore extends ApprovalStore {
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

    /**
     * Deletes a session and all of its entries; repeated deletion has no additional effect.
     *
     * <p>Rejects with {@code APPROVAL_CONFLICT} while the session owns an open approval batch.
     */
    void deleteSession(SessionKey key);

    /**
     * Appends a linear batch at the current tip using compare-and-set version and tip checks.
     *
     * <p>Rejects with {@code APPROVAL_CONFLICT} while the session owns an open approval batch.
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

    /**
     * Moves only the tip pointer to an existing entry, preserving every historical branch.
     *
     * <p>Rejects with {@code APPROVAL_CONFLICT} while the session owns an open approval batch.
     */
    SessionSnapshot switchTip(SessionKey key, long expectedVersion, String targetEntryId);

    /**
     * Updates title and metadata using the same optimistic-lock discipline as append.
     *
     * <p>Rejects with {@code APPROVAL_CONFLICT} while the session owns an open approval batch.
     */
    SessionSnapshot updateMetadata(
            SessionKey key, long expectedVersion, String title, Map<String, String> metadata);

    /** Loads every entry in stable append order, including entries outside the active path. */
    List<SessionEntry> loadEntries(SessionKey key);

    /** Finds the run previously recorded for an idempotency key within one session identity. */
    Optional<String> findRunIdByOperationKey(SessionKey key, String operationKey);

    /** Records an operation key once and never silently replaces a different run identity. */
    void recordRunOperation(SessionKey key, String operationKey, String runId);

    /**
     * Appends entries and their attachment payloads atomically with session compare-and-set checks.
     *
     * <p>Behaves like {@link #appendEntries} while committing the batch's {@link StoredAttachment}
     * payloads in the same store transaction. Rejects with {@code APPROVAL_CONFLICT} while the
     * session owns an open approval batch.
     *
     * @param key full tenant-scoped session identity
     * @param expectedVersion optimistic-lock session version
     * @param expectedTipEntryId optimistic-lock tip entry id
     * @param batch entries and attachment payloads to commit
     * @return session snapshot after the atomic append
     * @throws SessionConflictException when either expected value is stale
     */
    SessionSnapshot appendBatch(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch batch);

    /**
     * Atomically appends an entry batch, stores its attachments, and binds an operation key.
     *
     * <p>An already-bound operation key is an idempotent read: it returns the current snapshot and
     * existing run identity before any open-batch busy check or optimistic-lock validation. A new
     * operation commits entries, attachments, and the {@code operationKey -> proposedRunId}
     * binding as one transaction.
     *
     * @param key full tenant-scoped session identity
     * @param expectedVersion optimistic-lock session version
     * @param expectedTipEntryId optimistic-lock tip entry id
     * @param batch entries and attachment payloads to commit when the operation is new
     * @param operationKey non-blank idempotency key
     * @param proposedRunId run identity bound to a new operation
     * @return immutable atomic outcome
     * @throws SessionConflictException when the operation is new and either optimistic lock is stale
     */
    OperationAppendResult appendBatchWithOperation(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch batch,
            String operationKey,
            String proposedRunId);

    /**
     * Finds one stored attachment by full tenant-scoped session and attachment identity.
     *
     * @param key full tenant-scoped session identity
     * @param attachmentId session-scoped attachment identity
     * @return defensively copied stored attachment when present
     */
    Optional<StoredAttachment> findAttachment(SessionKey key, String attachmentId);

    /**
     * Finds one durable run lifecycle record by full tenant-scoped session and run identity.
     *
     * @param key full tenant-scoped session identity
     * @param runId run identity within the session
     * @return stored run when present
     */
    Optional<StoredRun> findRun(SessionKey key, String runId);

    /**
     * Lists child runs spawned by one parent run.
     *
     * <p>Matches the full tenant/user partition of {@code parentKey}, the parent session identity,
     * and the parent run identity. Results are ordered by creation time ascending, then run id.
     *
     * @param parentKey full tenant-scoped parent session identity
     * @param parentRunId parent run identity
     * @return immutable child run records
     */
    List<StoredRun> findChildRuns(SessionKey parentKey, String parentRunId);

    /**
     * Atomically starts a run by appending its initial entries, attachments, operation binding, and
     * durable run record.
     *
     * <p>An already-bound operation key returns the current snapshot and existing run id with
     * {@code existingOperation == true} without appending or validating the optimistic lock. A new
     * operation requires no open approval batch and matching session version and tip, and persists
     * the supplied run record exactly after validation. Run identity is scoped to the full session
     * key; reusing an existing run id for a new operation is rejected.
     *
     * @param key full tenant-scoped session identity
     * @param expectedVersion optimistic-lock session version
     * @param expectedTipEntryId optimistic-lock tip entry id
     * @param initialBatch initial entries and attachments committed with run start
     * @param run initial durable run record belonging to the same key
     * @param operationKey non-blank idempotency key bound to the run
     * @return atomic append outcome with existing or newly bound run id
     */
    OperationAppendResult startRun(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch initialBatch,
            StoredRun run,
            String operationKey);

    /**
     * Atomically finishes a run by appending final entries and attachments, persisting its terminal
     * record, and recording the internal completion marker.
     *
     * <p>A completion marker already bound to the same run id makes retries idempotent: the current
     * snapshot is returned without appending again. Otherwise the supplied run must be terminal,
     * exist for the same full session key, and the session must be free of open approval batches
     * before the compare-and-set append and terminal run update commit together.
     *
     * @param key full tenant-scoped session identity
     * @param expectedVersion optimistic-lock session version
     * @param expectedTipEntryId optimistic-lock tip entry id
     * @param finalBatch final entries and attachments committed with run completion
     * @param terminalRun terminal durable run record
     * @param operationKey public operation key whose internal completion marker is recorded
     * @return session snapshot after the atomic completion
     */
    SessionSnapshot finishRun(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch finalBatch,
            StoredRun terminalRun,
            String operationKey);

    /**
     * Atomically creates a child session with a frozen initial context seed and attachments.
     *
     * <p>Validates that the seed source and target share tenant/user partitions and use distinct
     * session identities, rejects an existing target session, copies inherited messages as fresh
     * linear {@link EntryType#MESSAGE} entries in original order, and appends one
     * {@link EntryType#CUSTOM} source record as the new tip. The source record carries
     * {@code kind=initial_context_seed}, {@code parentSessionId}, {@code parentRunId},
     * {@code sourceSessionVersion}, {@code sourceTipEntryId}, {@code depth}, and ISO-8601
     * {@code capturedAt}. Attachment payloads are stored under the child key in the same transaction.
     *
     * @param childKey full tenant-scoped target session identity
     * @param title optional display title
     * @param metadata extension metadata
     * @param seed immutable frozen parent context seed
     * @param attachments attachment payloads referenced by the seeded history
     * @return immutable snapshot of the seeded child session
     * @throws SessionConflictException when the target session already exists
     */
    SessionSnapshot createSeededSession(
            SessionKey childKey,
            String title,
            Map<String, String> metadata,
            InitialContextSeed seed,
            List<StoredAttachment> attachments);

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
