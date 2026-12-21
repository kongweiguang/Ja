/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.infrastructure.store;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.agent.domain.session.SessionConflictException;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.OperationKeys;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.domain.session.SessionStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Shared mutable state machine guarded by one monitor and published only as immutable snapshots.
 *
 * @author kongweiguang
 */
final class SessionState {
    private SessionSnapshot snapshot;
    private final List<SessionEntry> entries = new ArrayList<>();
    private final Map<String, String> operations = new LinkedHashMap<>();

    /** Creates state for an existing header during log replay. */
    SessionState(SessionSnapshot snapshot) {
        this.snapshot = Objects.requireNonNull(snapshot, "snapshot");
    }

    /** Creates version-zero state with identical creation and update timestamps. */
    static SessionState create(SessionKey key, String title, Map<String, String> metadata) {
        Instant now = Instant.now();
        return new SessionState(new SessionSnapshot(key, 0L, null, title, metadata, now, now));
    }

    /** Returns the current immutable header. */
    synchronized SessionSnapshot snapshot() {
        return snapshot;
    }

    /** Returns a stable append-order entry snapshot. */
    synchronized List<SessionEntry> entries() {
        return List.copyOf(entries);
    }

    /** Appends at the current tip after checking both optimistic-lock values. */
    synchronized SessionSnapshot appendEntries(
            long expectedVersion, String expectedTipEntryId, List<SessionEntry> newEntries) {
        return appendEntries(expectedVersion, expectedTipEntryId, newEntries, Instant.now());
    }

    /** Replays an append with its original timestamp so the persisted header remains reproducible. */
    synchronized SessionSnapshot appendEntries(
            long expectedVersion,
            String expectedTipEntryId,
            List<SessionEntry> newEntries,
            Instant updatedAt) {
        Objects.requireNonNull(newEntries, "newEntries");
        verifyVersion(expectedVersion);
        if (!Objects.equals(expectedTipEntryId, snapshot.tipEntryId())) {
            throw new SessionConflictException(
                    snapshot.sessionId(),
                    expectedVersion,
                    snapshot.version(),
                    "Session tip conflict: expected " + expectedTipEntryId + " but actual is "
                            + snapshot.tipEntryId(),
                    null);
        }
        if (newEntries.isEmpty()) {
            return snapshot;
        }
        String expectedParentId = snapshot.tipEntryId();
        long expectedRevision = snapshot.version();
        Set<String> entryIds = new HashSet<>();
        entries.forEach(entry -> entryIds.add(entry.id()));
        for (SessionEntry entry : newEntries) {
            expectedRevision++;
            validateEntry(entry, expectedParentId, expectedRevision, entryIds);
            expectedParentId = entry.id();
        }
        entries.addAll(newEntries);
        SessionEntry tip = newEntries.getLast();
        snapshot = new SessionSnapshot(
                snapshot.key(),
                expectedRevision,
                tip.id(),
                snapshot.title(),
                snapshot.metadata(),
                snapshot.createdAt(),
                updatedAt);
        return snapshot;
    }

    /**
     * Atomically appends entries and binds an idempotency key under this state's single monitor.
     *
     * <p>Checking the key first makes retries safe even after the expected version advanced because
     * the original operation succeeded; only a brand-new key participates in optimistic-lock checks.
     */
    synchronized SessionStore.OperationAppendResult appendEntriesWithOperation(
            long expectedVersion,
            String expectedTipEntryId,
            List<SessionEntry> newEntries,
            String operationKey,
            String proposedRunId) {
        return appendEntriesWithOperation(
                expectedVersion,
                expectedTipEntryId,
                newEntries,
                operationKey,
                proposedRunId,
                Instant.now());
    }

    /** Replays or performs one atomic append-with-operation using an explicit update timestamp. */
    synchronized SessionStore.OperationAppendResult appendEntriesWithOperation(
            long expectedVersion,
            String expectedTipEntryId,
            List<SessionEntry> newEntries,
            String operationKey,
            String proposedRunId,
            Instant updatedAt) {
        Objects.requireNonNull(newEntries, "newEntries");
        String validOperationKey = OperationKeys.requireValidOperationKey(operationKey);
        String validRunId = OperationKeys.requireValidRunId(proposedRunId);
        String existing = operations.get(validOperationKey);
        if (existing != null) {
            return new SessionStore.OperationAppendResult(snapshot, existing, true);
        }
        SessionSnapshot updated = appendEntries(
                expectedVersion, expectedTipEntryId, newEntries, updatedAt);
        operations.put(validOperationKey, validRunId);
        return new SessionStore.OperationAppendResult(updated, validRunId, false);
    }

    /** Moves the tip without copying entries and increments the mutation version once. */
    synchronized SessionSnapshot switchTip(long expectedVersion, String targetEntryId) {
        verifyVersion(expectedVersion);
        Objects.requireNonNull(targetEntryId, "targetEntryId");
        boolean exists = entries.stream().anyMatch(entry -> entry.id().equals(targetEntryId));
        if (!exists) {
            throw JaException.invalidArgument("Unknown target entry: " + targetEntryId);
        }
        if (targetEntryId.equals(snapshot.tipEntryId())) {
            return snapshot;
        }
        snapshot = new SessionSnapshot(
                snapshot.key(),
                snapshot.version() + 1,
                targetEntryId,
                snapshot.title(),
                snapshot.metadata(),
                snapshot.createdAt(),
                Instant.now());
        return snapshot;
    }

    /** Updates mutable header metadata without touching tree history. */
    synchronized SessionSnapshot updateMetadata(
            long expectedVersion, String title, Map<String, String> metadata) {
        verifyVersion(expectedVersion);
        Objects.requireNonNull(metadata, "metadata");
        snapshot = new SessionSnapshot(
                snapshot.key(),
                snapshot.version() + 1,
                snapshot.tipEntryId(),
                title,
                metadata,
                snapshot.createdAt(),
                Instant.now());
        return snapshot;
    }

    /** Restores a logged switch or metadata mutation after validating its version and tip. */
    synchronized void restoreSnapshot(SessionSnapshot restored) {
        Objects.requireNonNull(restored, "restored");
        if (!snapshot.key().equals(restored.key())
                || restored.version() != snapshot.version() + 1
                || !snapshot.createdAt().equals(restored.createdAt())) {
            throw JaException.protocolError("Invalid session snapshot transition during JSONL replay");
        }
        if (restored.tipEntryId() != null
                && entries.stream().noneMatch(entry -> entry.id().equals(restored.tipEntryId()))) {
            throw JaException.protocolError("Snapshot references a missing tip during JSONL replay");
        }
        snapshot = restored;
    }

    /** Finds an idempotency operation without changing the session version. */
    synchronized Optional<String> findRunId(String operationKey) {
        return Optional.ofNullable(operations.get(Objects.requireNonNull(operationKey, "operationKey")));
    }

    /** Records an idempotency operation once and rejects conflicting reuse. */
    synchronized void recordRunOperation(String operationKey, String runId) {
        recordValidatedOperation(
                OperationKeys.requireValidOperationKey(operationKey),
                OperationKeys.requireValidRunId(runId));
    }

    /** Records the internal completion marker while keeping the reserved namespace closed to callers. */
    synchronized void recordCompletedOperation(String operationKey, String runId) {
        recordValidatedOperation(
                OperationKeys.completedKey(operationKey),
                OperationKeys.requireValidRunId(runId));
    }

    /** Replays a persisted public binding or completion marker after applying the same policy checks. */
    synchronized void replayOperation(String operationKey, String runId) {
        recordValidatedOperation(
                OperationKeys.requireStoredOperationKey(operationKey),
                OperationKeys.requireValidRunId(runId));
    }

    /** Stores one already validated binding and rejects attempts to rebind it to another run. */
    private void recordValidatedOperation(String operationKey, String runId) {
        String existing = operations.putIfAbsent(operationKey, runId);
        if (existing != null && !existing.equals(runId)) {
            throw new SessionConflictException(
                    snapshot.sessionId(),
                    "Operation key '" + operationKey + "' is already bound to run '" + existing + "'");
        }
    }

    /** Checks the expected version before any mutation. */
    private void verifyVersion(long expectedVersion) {
        if (snapshot.version() != expectedVersion) {
            throw new SessionConflictException(snapshot.sessionId(), expectedVersion, snapshot.version());
        }
    }

    /** Validates identity, revision, parent linkage, and global id uniqueness for one appended node. */
    private void validateEntry(
            SessionEntry entry, String expectedParentId, long expectedRevision, Set<String> entryIds) {
        Objects.requireNonNull(entry, "entry");
        if (!snapshot.sessionId().equals(entry.sessionId())) {
            throw JaException.invalidArgument("Entry sessionId does not match the target session");
        }
        if (entry.revision() != expectedRevision) {
            throw JaException.invalidArgument(
                    "Entry revision must be " + expectedRevision + " but was " + entry.revision());
        }
        if (!Objects.equals(expectedParentId, entry.parentId())) {
            throw JaException.invalidArgument("Entry parentId does not continue the current tip");
        }
        if (!entryIds.add(entry.id())) {
            throw JaException.invalidArgument("Duplicate session entry id: " + entry.id());
        }
    }
}
