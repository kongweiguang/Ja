/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.store.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.agent.domain.session.MessageCodec;
import io.github.kongweiguang.ja.agent.domain.session.SessionConflictException;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionNotFoundException;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.domain.session.SessionTree;
import io.github.kongweiguang.ja.agent.domain.session.SessionStore;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Exercises the complete {@link SessionStore} contract.
 *
 * @author kongweiguang
 */
class JdbcSessionStoreContractTest {
    /** Covers header CRUD, normalized tenant pagination, duplicate identities, and bound validation. */
    @ParameterizedTest
    @ValueSource(strings = {"", ";MODE=PostgreSQL"})
    void crudAndTenantPaginationFollowTheSpi(String mode) throws Exception {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource(mode);
        JdbcSessionStore store = JdbcTestSupport.store(dataSource);
        SessionKey key = new SessionKey("tenant", "user", "session-'-or-1=1");
        Map<String, String> metadata = Map.of("unicode", "会话", "sql", "'; DROP TABLE ja_session; --");

        SessionSnapshot created = store.createSession(
                key, "'); DROP TABLE ja_session; --", metadata);

        assertEquals(0L, created.version());
        assertNull(created.tipEntryId());
        assertEquals(created.createdAt(), created.updatedAt());
        assertEquals(created, store.findSession(key).orElseThrow());
        assertEquals(metadata, created.metadata());
        SessionConflictException duplicate = assertThrows(
                SessionConflictException.class,
                () -> store.createSession(key, "duplicate", Map.of()));
        assertEquals(0L, duplicate.expectedVersion());
        assertEquals(0L, duplicate.actualVersion());

        SessionKey a = new SessionKey("tenant", "user", "a");
        SessionKey b = new SessionKey("tenant", "user", "b");
        SessionKey c = new SessionKey("tenant", "user", "c");
        SessionKey otherTenant = new SessionKey("other", "user", "other-tenant");
        SessionKey otherUser = new SessionKey("tenant", "other", "other-user");
        store.createSession(a, "a", Map.of());
        store.createSession(b, "b", Map.of());
        store.createSession(c, "c", Map.of());
        store.createSession(otherTenant, "other", Map.of());
        store.createSession(otherUser, "other", Map.of());
        JdbcTestSupport.setUpdatedAt(dataSource, key, 1_000L);
        JdbcTestSupport.setUpdatedAt(dataSource, a, 2_000L);
        JdbcTestSupport.setUpdatedAt(dataSource, b, 3_000L);
        JdbcTestSupport.setUpdatedAt(dataSource, c, 4_000L);

        assertEquals(
                List.of("c", "b"),
                ids(store.listSessions("tenant", "user", 2, 0)));
        assertEquals(
                List.of("a", key.sessionId()),
                ids(store.listSessions("tenant", "user", 2, 2)));
        assertTrue(store.listSessions("other", "user", 10, 0).stream()
                .allMatch(snapshot -> snapshot.sessionId().equals("other-tenant")));
        assertTrue(store.listSessions("tenant", "other", 10, 0).stream()
                .allMatch(snapshot -> snapshot.sessionId().equals("other-user")));
        assertTrue(store.listSessions(null, null, 10, 0).isEmpty());
        assertTrue(store.listSessions("tenant", "user", 0, 0).isEmpty());
        assertThrows(JaException.class, () -> store.listSessions("tenant", "user", -1, 0));
        assertThrows(JaException.class, () -> store.listSessions("tenant", "user", 1, -1));
        assertFalse(store.findSession(SessionKey.of("missing")).isPresent());
    }

    /** Covers atomic batch append, payload round trips, empty batches, and every tree validation rule. */
    @ParameterizedTest
    @ValueSource(strings = {"", ";MODE=PostgreSQL"})
    void appendValidatesWholeBatchAndPreservesPayload(String mode) {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource(mode);
        JdbcSessionStore store = JdbcTestSupport.store(dataSource);
        SessionKey session = SessionKey.of("s");
        store.createSession(session, "title", Map.of());
        SessionEntry first = JdbcTestSupport.entry("s", "e1", null, 1);
        SessionEntry second = JdbcTestSupport.entry("s", "e2", "e1", 2);

        SessionSnapshot appended = store.appendEntries(session, 0, null, List.of(first, second));

        assertEquals(2L, appended.version());
        assertEquals("e2", appended.tipEntryId());
        assertEquals(List.of("e1", "e2"), entryIds(store.loadEntries(session)));
        assertEquals(first.payload(), store.loadEntries(session).get(0).payload());
        assertEquals(first.createdAt(), store.loadEntries(session).get(0).createdAt());
        assertEquals(appended, store.appendEntries(session, 2, "e2", List.of()));
        assertEquals(2L, store.findSession(session).orElseThrow().version());

        SessionConflictException stale = assertThrows(
                SessionConflictException.class,
                () -> store.appendEntries(session, 0, null, List.of()));
        assertEquals(2L, stale.actualVersion());
        SessionConflictException tip = assertThrows(
                SessionConflictException.class,
                () -> store.appendEntries(
                        session, 2, "wrong", List.of(JdbcTestSupport.entry("s", "bad", "e2", 3))));
        assertEquals(2L, tip.actualVersion());
        assertTrue(tip.getMessage().contains("Session tip conflict"));

        assertInvalidAppend(store, session, 2, "e2", JdbcTestSupport.entry("s", "bad-revision", "e2", 9));
        assertInvalidAppend(store, session, 2, "e2", JdbcTestSupport.entry("s", "bad-parent", "e1", 3));
        assertInvalidAppend(store, session, 2, "e2", JdbcTestSupport.entry("other", "bad-session", "e2", 3));
        assertInvalidAppend(
                store,
                session,
                2,
                "e2",
                JdbcTestSupport.entry("s", "e1", "e2", 3));
        assertInvalidAppend(
                store,
                session,
                2,
                "e2",
                JdbcTestSupport.entry("s", "new", "e2", 3),
                JdbcTestSupport.entry("s", "new", "new", 4));
        assertEquals(2L, store.findSession(session).orElseThrow().version());
        assertEquals(2, store.loadEntries(session).size());

        SessionKey foreign = SessionKey.of("foreign");
        store.createSession(foreign, "foreign", Map.of());
        store.appendEntries(
                foreign, 0, null, List.of(JdbcTestSupport.entry("foreign", "foreign-entry", null, 1)));
        assertInvalidAppend(
                store,
                session,
                2,
                "e2",
                JdbcTestSupport.entry("s", "cross-session-parent", "foreign-entry", 3));
        assertEquals(2, store.loadEntries(session).size());
    }

    /** Covers branch switches without history copying and metadata/version CAS behavior. */
    @ParameterizedTest
    @ValueSource(strings = {"", ";MODE=PostgreSQL"})
    void switchTipAndMetadataUseIndependentCasTransitions(String mode) {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource(mode);
        JdbcSessionStore store = JdbcTestSupport.store(dataSource);
        SessionKey session = SessionKey.of("s");
        store.createSession(session, "old", Map.of("old", "value"));
        store.appendEntries(
                session,
                0,
                null,
                List.of(
                        JdbcTestSupport.entry("s", "e1", null, 1),
                        JdbcTestSupport.entry("s", "e2", "e1", 2)));

        SessionSnapshot switched = store.switchTip(session, 2, "e1");
        assertEquals(3L, switched.version());
        assertEquals("e1", switched.tipEntryId());
        assertEquals(switched, store.switchTip(session, 3, "e1"));
        SessionSnapshot branched = store.appendEntries(
                session, 3, "e1", List.of(JdbcTestSupport.entry("s", "e3", "e1", 4)));
        assertEquals(4L, branched.version());
        SessionTree tree = new SessionTree(branched, store.loadEntries(session));
        assertEquals(List.of("e1", "e3"), entryIds(tree.activePath()));
        assertEquals(3, tree.allEntries().size());
        assertEquals(5L, store.switchTip(session, 4, "e2").version());
        assertEquals(3, store.loadEntries(session).size());

        SessionSnapshot metadata = store.updateMetadata(session, 5, "new", Map.of("new", "值"));
        assertEquals(6L, metadata.version());
        assertEquals("e2", metadata.tipEntryId());
        assertEquals("new", metadata.title());
        assertEquals(Map.of("new", "值"), metadata.metadata());
        assertEquals(7L, store.updateMetadata(session, 6, "new", Map.of("new", "值")).version());
        assertThrows(
                SessionConflictException.class,
                () -> store.updateMetadata(session, 6, "stale", Map.of()));
        assertThrows(JaException.class, () -> store.switchTip(session, 7, "missing"));
        assertThrows(NullPointerException.class, () -> store.updateMetadata(session, 7, "x", null));
        assertEquals(7L, store.findSession(session).orElseThrow().version());

        SessionKey other = SessionKey.of("other");
        store.createSession(other, "other", Map.of());
        store.appendEntries(
                other, 0, null, List.of(JdbcTestSupport.entry("other", "other-entry", null, 1)));
        assertThrows(JaException.class, () -> store.switchTip(session, 7, "other-entry"));
        assertEquals(3, store.loadEntries(session).size());
    }

    /** Covers operation idempotency, missing-session errors, and relational cascade cleanup. */
    @ParameterizedTest
    @ValueSource(strings = {"", ";MODE=PostgreSQL"})
    void operationsAreIdempotentAndDeleteCascades(String mode) throws SQLException {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource(mode);
        JdbcSessionStore store = JdbcTestSupport.store(dataSource);
        SessionKey session = SessionKey.of("s");
        store.createSession(session, "title", Map.of());
        store.appendEntries(
                session, 0, null, List.of(JdbcTestSupport.entry("s", "e1", null, 1)));
        long version = store.findSession(session).orElseThrow().version();

        store.recordRunOperation(session, "operation", "run-1");
        store.recordRunOperation(session, "operation", "run-1");
        assertEquals(Optional.of("run-1"), store.findRunIdByOperationKey(session, "operation"));
        SessionConflictException conflict = assertThrows(
                SessionConflictException.class,
                () -> store.recordRunOperation(session, "operation", "run-2"));
        assertEquals(-1L, conflict.expectedVersion());
        assertEquals(Optional.of("run-1"), store.findRunIdByOperationKey(session, "operation"));
        assertEquals(version, store.findSession(session).orElseThrow().version());
        assertEquals(1, JdbcTestSupport.count(dataSource, JdbcSessionSchema.OPERATION_TABLE));

        store.deleteSession(session);
        store.deleteSession(session);
        assertTrue(store.findSession(session).isEmpty());
        assertEquals(0, JdbcTestSupport.count(dataSource, JdbcSessionSchema.SESSION_TABLE));
        assertEquals(0, JdbcTestSupport.count(dataSource, JdbcSessionSchema.ENTRY_TABLE));
        assertEquals(0, JdbcTestSupport.count(dataSource, JdbcSessionSchema.OPERATION_TABLE));
        assertThrows(SessionNotFoundException.class, () -> store.loadEntries(session));
        assertThrows(
                SessionNotFoundException.class,
                () -> store.findRunIdByOperationKey(session, "operation"));
        assertThrows(
                SessionNotFoundException.class,
                () -> store.recordRunOperation(session, "operation", "run-1"));
    }

    /** Checks missing-session precedence and parameterized handling of hostile identifiers and text. */
    @ParameterizedTest
    @ValueSource(strings = {"", ";MODE=PostgreSQL"})
    void missingSessionsAndHostileValuesAreHandledSafely(String mode) {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource(mode);
        JdbcSessionStore store = JdbcTestSupport.store(dataSource);
        SessionKey missing = SessionKey.of("missing");

        assertThrows(
                SessionNotFoundException.class,
                () -> store.appendEntries(missing, 0, null, null));
        assertThrows(SessionNotFoundException.class, () -> store.switchTip(missing, 0, null));
        assertThrows(
                SessionNotFoundException.class,
                () -> store.updateMetadata(missing, 0, null, null));
        assertThrows(
                SessionNotFoundException.class,
                () -> store.findRunIdByOperationKey(missing, null));
        assertThrows(
                SessionNotFoundException.class,
                () -> store.appendEntriesWithOperation(
                        missing, 0, null, List.of(), "op", "run"));

        SessionKey session = SessionKey.of("safe-'; DELETE FROM ja_session; --");
        String sessionId = session.sessionId();
        store.createSession(session, "title", Map.of());
        String hostile = "x'); DELETE FROM ja_session_entry; --";
        SessionEntry entry = SessionEntry.message(
                "entry-1",
                sessionId,
                null,
                1,
                UserMessage.text(hostile),
                java.time.Instant.ofEpochMilli(1_700_000_000_000L));
        store.appendEntries(session, 0, null, List.of(entry));
        Message decoded = MessageCodec.fromJson(store.loadEntries(session).getFirst().payload());
        assertEquals(hostile, ((TextContent) ((UserMessage) decoded).content().getFirst()).text());
        assertEquals(1, store.listSessions("default", "default", 10, 0).size());
    }

    /** Asserts invalid input leaves both header and history untouched. */
    private static void assertInvalidAppend(
            JdbcSessionStore store,
            SessionKey key,
            long version,
            String tip,
            SessionEntry... entries) {
        assertThrows(
                JaException.class,
                () -> store.appendEntries(key, version, tip, List.of(entries)));
    }

    /** Extracts session ids for concise pagination assertions. */
    private static List<String> ids(List<SessionSnapshot> snapshots) {
        return snapshots.stream().map(SessionSnapshot::sessionId).toList();
    }

    /** Extracts entry ids for concise tree assertions. */
    private static List<String> entryIds(List<SessionEntry> entries) {
        return entries.stream().map(SessionEntry::id).toList();
    }
}
