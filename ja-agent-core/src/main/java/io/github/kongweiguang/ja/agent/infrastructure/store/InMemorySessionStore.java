/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.infrastructure.store;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.agent.domain.session.SessionConflictException;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionNotFoundException;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.domain.session.SessionStore;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thread-safe in-memory session store keyed by complete tenant-scoped session identities.
 *
 * @author kongweiguang
 */
public final class InMemorySessionStore implements SessionStore {
    private final ConcurrentHashMap<SessionKey, SessionState> sessions = new ConcurrentHashMap<>();

    /** Creates an empty store. */
    public InMemorySessionStore() {
    }

    /** Creates one version-zero tree or rejects a duplicate identity. */
    @Override
    public SessionSnapshot createSession(SessionKey key, String title, Map<String, String> metadata) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(metadata, "metadata");
        SessionState newState = SessionState.create(key, title, metadata);
        SessionState existing = sessions.putIfAbsent(key, newState);
        if (existing != null) {
            throw new SessionConflictException(key.sessionId(), 0L, existing.snapshot().version());
        }
        return newState.snapshot();
    }

    /** Returns an immutable header snapshot when the full identity exists. */
    @Override
    public Optional<SessionSnapshot> findSession(SessionKey key) {
        Objects.requireNonNull(key, "key");
        return Optional.ofNullable(sessions.get(key)).map(SessionState::snapshot);
    }

    /** Lists a bounded partition page ordered by most recently updated session. */
    @Override
    public List<SessionSnapshot> listSessions(String tenantId, String userId, int limit, int offset) {
        if (limit < 0 || offset < 0) {
            throw JaException.invalidArgument("limit and offset cannot be negative");
        }
        String normalizedTenant = normalize(tenantId, SessionKey.DEFAULT_TENANT);
        String normalizedUser = normalize(userId, SessionKey.DEFAULT_USER);
        return sessions.values().stream()
                .map(SessionState::snapshot)
                .filter(snapshot -> snapshot.key().tenantId().equals(normalizedTenant))
                .filter(snapshot -> snapshot.key().userId().equals(normalizedUser))
                .sorted(Comparator.comparing(SessionSnapshot::updatedAt)
                        .reversed()
                        .thenComparing(SessionSnapshot::sessionId))
                .skip(offset)
                .limit(limit)
                .toList();
    }

    /** Deletes all in-memory state for exactly one tenant-scoped session identity. */
    @Override
    public void deleteSession(SessionKey key) {
        Objects.requireNonNull(key, "key");
        sessions.remove(key);
    }

    /** Appends one atomic batch after version and tip comparison. */
    @Override
    public SessionSnapshot appendEntries(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            List<SessionEntry> entries) {
        return requireState(key).appendEntries(expectedVersion, expectedTipEntryId, entries);
    }

    /** Appends entries and records an operation key atomically under the session state lock. */
    @Override
    public OperationAppendResult appendEntriesWithOperation(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            List<SessionEntry> entries,
            String operationKey,
            String proposedRunId) {
        return requireState(key).appendEntriesWithOperation(
                expectedVersion, expectedTipEntryId, entries, operationKey, proposedRunId);
    }

    /** Switches only the active tip pointer. */
    @Override
    public SessionSnapshot switchTip(SessionKey key, long expectedVersion, String targetEntryId) {
        return requireState(key).switchTip(expectedVersion, targetEntryId);
    }

    /** Updates title and metadata with optimistic locking. */
    @Override
    public SessionSnapshot updateMetadata(
            SessionKey key, long expectedVersion, String title, Map<String, String> metadata) {
        return requireState(key).updateMetadata(expectedVersion, title, metadata);
    }

    /** Returns every entry, including inactive branches. */
    @Override
    public List<SessionEntry> loadEntries(SessionKey key) {
        return requireState(key).entries();
    }

    /** Finds an idempotency-key binding within the target session identity. */
    @Override
    public Optional<String> findRunIdByOperationKey(SessionKey key, String operationKey) {
        return requireState(key).findRunId(operationKey);
    }

    /** Records an idempotency-key binding without replacing an existing different run. */
    @Override
    public void recordRunOperation(SessionKey key, String operationKey, String runId) {
        requireState(key).recordRunOperation(operationKey, runId);
    }

    /** Records an internal completion marker through the validated internal store path. */
    @Override
    public void recordCompletedOperation(SessionKey key, String operationKey, String runId) {
        requireState(key).recordCompletedOperation(operationKey, runId);
    }

    /** Returns the required state or translates absence into the domain exception. */
    private SessionState requireState(SessionKey key) {
        Objects.requireNonNull(key, "key");
        SessionState state = sessions.get(key);
        if (state == null) {
            throw new SessionNotFoundException(key.sessionId());
        }
        return state;
    }

    /** Normalizes a nullable partition value consistently with {@link SessionKey}. */
    private static String normalize(String value, String defaultValue) {
        return value == null || value.isBlank() ? defaultValue : value;
    }
}
