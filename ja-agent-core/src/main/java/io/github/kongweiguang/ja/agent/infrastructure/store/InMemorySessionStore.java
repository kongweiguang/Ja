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
 * Thread-safe in-memory session store with the same CAS and tree rules as durable adapters.
 *
 * @author kongweiguang
 */
public final class InMemorySessionStore implements SessionStore {
    private final ConcurrentHashMap<String, SessionState> sessions = new ConcurrentHashMap<>();

    /** Creates an empty store. */
    public InMemorySessionStore() {
    }

    /** Creates one version-zero tree or rejects a duplicate session identity. */
    @Override
    public SessionSnapshot createSession(SessionKey key, String title, Map<String, String> metadata) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(metadata, "metadata");
        SessionState newState = SessionState.create(key, title, metadata);
        SessionState existing = sessions.putIfAbsent(key.sessionId(), newState);
        if (existing != null) {
            throw new SessionConflictException(key.sessionId(), 0L, existing.snapshot().version());
        }
        return newState.snapshot();
    }

    /** Returns an immutable header snapshot when the session exists. */
    @Override
    public Optional<SessionSnapshot> findSession(String sessionId) {
        return Optional.ofNullable(sessions.get(sessionId)).map(SessionState::snapshot);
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

    /** Deletes all in-memory state for one session. */
    @Override
    public void deleteSession(String sessionId) {
        sessions.remove(sessionId);
    }

    /** Appends one atomic batch after version and tip comparison. */
    @Override
    public SessionSnapshot appendEntries(
            String sessionId,
            long expectedVersion,
            String expectedTipEntryId,
            List<SessionEntry> entries) {
        return requireState(sessionId).appendEntries(expectedVersion, expectedTipEntryId, entries);
    }

    /** Switches only the active tip pointer. */
    @Override
    public SessionSnapshot switchTip(String sessionId, long expectedVersion, String targetEntryId) {
        return requireState(sessionId).switchTip(expectedVersion, targetEntryId);
    }

    /** Updates title and metadata with optimistic locking. */
    @Override
    public SessionSnapshot updateMetadata(
            String sessionId, long expectedVersion, String title, Map<String, String> metadata) {
        return requireState(sessionId).updateMetadata(expectedVersion, title, metadata);
    }

    /** Returns every entry, including inactive branches. */
    @Override
    public List<SessionEntry> loadEntries(String sessionId) {
        return requireState(sessionId).entries();
    }

    /** Finds an idempotency-key binding. */
    @Override
    public Optional<String> findRunIdByOperationKey(String sessionId, String operationKey) {
        return requireState(sessionId).findRunId(operationKey);
    }

    /** Records an idempotency-key binding without replacing an existing different run. */
    @Override
    public void recordRunOperation(String sessionId, String operationKey, String runId) {
        requireState(sessionId).recordRunOperation(operationKey, runId);
    }

    /** Returns the required state or translates absence into the domain exception. */
    private SessionState requireState(String sessionId) {
        SessionState state = sessions.get(sessionId);
        if (state == null) {
            throw new SessionNotFoundException(sessionId);
        }
        return state;
    }

    /** Normalizes a nullable partition value consistently with {@link SessionKey}. */
    private static String normalize(String value, String defaultValue) {
        return value == null || value.isBlank() ? defaultValue : value;
    }
}
