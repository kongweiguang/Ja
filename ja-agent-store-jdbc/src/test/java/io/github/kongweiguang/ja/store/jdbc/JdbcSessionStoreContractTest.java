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
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Exercises the complete {@link io.github.kongweiguang.ja.agent.domain.session.SessionStore} contract.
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
        assertEquals(created, store.findSession(key.sessionId()).orElseThrow());
        assertEquals(metadata, created.metadata());
        SessionConflictException duplicate = assertThrows(
                SessionConflictException.class,
                () -> store.createSession(key, "duplicate", Map.of()));
        assertEquals(0L, duplicate.expectedVersion());
        assertEquals(0L, duplicate.actualVersion());

        store.createSession(new SessionKey("tenant", "user", "a"), "a", Map.of());
        store.createSession(new SessionKey("tenant", "user", "b"), "b", Map.of());
        store.createSession(new SessionKey("tenant", "user", "c"), "c", Map.of());
        store.createSession(new SessionKey("other", "user", "other-tenant"), "other", Map.of());
        store.createSession(new SessionKey("tenant", "other", "other-user"), "other", Map.of());
        JdbcTestSupport.setUpdatedAt(dataSource, key.sessionId(), 1_000L);
        JdbcTestSupport.setUpdatedAt(dataSource, "a", 2_000L);
        JdbcTestSupport.setUpdatedAt(dataSource, "b", 3_000L);
        JdbcTestSupport.setUpdatedAt(dataSource, "c", 4_000L);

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
        assertFalse(store.findSession("missing").isPresent());
    }

    /** Covers atomic batch append, payload round trips, empty batches, and every tree validation rule. */
    @ParameterizedTest
    @ValueSource(strings = {"", ";MODE=PostgreSQL"})
    void appendValidatesWholeBatchAndPreservesPayload(String mode) {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource(mode);
        JdbcSessionStore store = JdbcTestSupport.store(dataSource);
        store.createSession(SessionKey.of("s"), "title", Map.of());
        SessionEntry first = JdbcTestSupport.entry("s", "e1", null, 1);
        SessionEntry second = JdbcTestSupport.entry("s", "e2", "e1", 2);

        SessionSnapshot appended = store.appendEntries("s", 0, null, List.of(first, second));

        assertEquals(2L, appended.version());
        assertEquals("e2", appended.tipEntryId());
        assertEquals(List.of("e1", "e2"), entryIds(store.loadEntries("s")));
        assertEquals(first.payload(), store.loadEntries("s").get(0).payload());
        assertEquals(first.createdAt(), store.loadEntries("s").get(0).createdAt());
        assertEquals(appended, store.appendEntries("s", 2, "e2", List.of()));
        assertEquals(2L, store.findSession("s").orElseThrow().version());

        SessionConflictException stale = assertThrows(
                SessionConflictException.class,
                () -> store.appendEntries("s", 0, null, List.of()));
        assertEquals(2L, stale.actualVersion());
        SessionConflictException tip = assertThrows(
                SessionConflictException.class,
                () -> store.appendEntries(
                        "s", 2, "wrong", List.of(JdbcTestSupport.entry("s", "bad", "e2", 3))));
        assertEquals(2L, tip.actualVersion());
        assertTrue(tip.getMessage().contains("Session tip conflict"));

        assertInvalidAppend(store, "s", 2, "e2", JdbcTestSupport.entry("s", "bad-revision", "e2", 9));
        assertInvalidAppend(store, "s", 2, "e2", JdbcTestSupport.entry("s", "bad-parent", "e1", 3));
        assertInvalidAppend(store, "s", 2, "e2", JdbcTestSupport.entry("other", "bad-session", "e2", 3));
        assertInvalidAppend(
                store,
                "s",
                2,
                "e2",
                JdbcTestSupport.entry("s", "e1", "e2", 3));
        assertInvalidAppend(
                store,
                "s",
                2,
                "e2",
                JdbcTestSupport.entry("s", "new", "e2", 3),
                JdbcTestSupport.entry("s", "new", "new", 4));
        assertEquals(2L, store.findSession("s").orElseThrow().version());
        assertEquals(2, store.loadEntries("s").size());

        store.createSession(SessionKey.of("foreign"), "foreign", Map.of());
        store.appendEntries(
                "foreign", 0, null, List.of(JdbcTestSupport.entry("foreign", "foreign-entry", null, 1)));
        assertInvalidAppend(
                store,
                "s",
                2,
                "e2",
                JdbcTestSupport.entry("s", "cross-session-parent", "foreign-entry", 3));
        assertEquals(2, store.loadEntries("s").size());
    }

    /** Covers branch switches without history copying and metadata/version CAS behavior. */
    @ParameterizedTest
    @ValueSource(strings = {"", ";MODE=PostgreSQL"})
    void switchTipAndMetadataUseIndependentCasTransitions(String mode) {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource(mode);
        JdbcSessionStore store = JdbcTestSupport.store(dataSource);
        store.createSession(SessionKey.of("s"), "old", Map.of("old", "value"));
        store.appendEntries(
                "s",
                0,
                null,
                List.of(
                        JdbcTestSupport.entry("s", "e1", null, 1),
                        JdbcTestSupport.entry("s", "e2", "e1", 2)));

        SessionSnapshot switched = store.switchTip("s", 2, "e1");
        assertEquals(3L, switched.version());
        assertEquals("e1", switched.tipEntryId());
        assertEquals(switched, store.switchTip("s", 3, "e1"));
        SessionSnapshot branched = store.appendEntries(
                "s", 3, "e1", List.of(JdbcTestSupport.entry("s", "e3", "e1", 4)));
        assertEquals(4L, branched.version());
        SessionTree tree = new SessionTree(branched, store.loadEntries("s"));
        assertEquals(List.of("e1", "e3"), entryIds(tree.activePath()));
        assertEquals(3, tree.allEntries().size());
        assertEquals(5L, store.switchTip("s", 4, "e2").version());
        assertEquals(3, store.loadEntries("s").size());

        SessionSnapshot metadata = store.updateMetadata("s", 5, "new", Map.of("new", "值"));
        assertEquals(6L, metadata.version());
        assertEquals("e2", metadata.tipEntryId());
        assertEquals("new", metadata.title());
        assertEquals(Map.of("new", "值"), metadata.metadata());
        assertEquals(7L, store.updateMetadata("s", 6, "new", Map.of("new", "值")).version());
        assertThrows(
                SessionConflictException.class,
                () -> store.updateMetadata("s", 6, "stale", Map.of()));
        assertThrows(JaException.class, () -> store.switchTip("s", 7, "missing"));
        assertThrows(NullPointerException.class, () -> store.updateMetadata("s", 7, "x", null));
        assertEquals(7L, store.findSession("s").orElseThrow().version());

        store.createSession(SessionKey.of("other"), "other", Map.of());
        store.appendEntries(
                "other", 0, null, List.of(JdbcTestSupport.entry("other", "other-entry", null, 1)));
        assertThrows(JaException.class, () -> store.switchTip("s", 7, "other-entry"));
        assertEquals(3, store.loadEntries("s").size());
    }

    /** Covers operation idempotency, missing-session errors, and relational cascade cleanup. */
    @ParameterizedTest
    @ValueSource(strings = {"", ";MODE=PostgreSQL"})
    void operationsAreIdempotentAndDeleteCascades(String mode) throws SQLException {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource(mode);
        JdbcSessionStore store = JdbcTestSupport.store(dataSource);
        store.createSession(SessionKey.of("s"), "title", Map.of());
        store.appendEntries(
                "s", 0, null, List.of(JdbcTestSupport.entry("s", "e1", null, 1)));
        long version = store.findSession("s").orElseThrow().version();

        store.recordRunOperation("s", "operation", "run-1");
        store.recordRunOperation("s", "operation", "run-1");
        assertEquals(Optional.of("run-1"), store.findRunIdByOperationKey("s", "operation"));
        SessionConflictException conflict = assertThrows(
                SessionConflictException.class,
                () -> store.recordRunOperation("s", "operation", "run-2"));
        assertEquals(-1L, conflict.expectedVersion());
        assertEquals(Optional.of("run-1"), store.findRunIdByOperationKey("s", "operation"));
        assertEquals(version, store.findSession("s").orElseThrow().version());
        assertEquals(1, JdbcTestSupport.count(dataSource, JdbcSessionSchema.OPERATION_TABLE));

        store.deleteSession("s");
        store.deleteSession("s");
        assertTrue(store.findSession("s").isEmpty());
        assertEquals(0, JdbcTestSupport.count(dataSource, JdbcSessionSchema.SESSION_TABLE));
        assertEquals(0, JdbcTestSupport.count(dataSource, JdbcSessionSchema.ENTRY_TABLE));
        assertEquals(0, JdbcTestSupport.count(dataSource, JdbcSessionSchema.OPERATION_TABLE));
        assertThrows(SessionNotFoundException.class, () -> store.loadEntries("s"));
        assertThrows(SessionNotFoundException.class, () -> store.findRunIdByOperationKey("s", "operation"));
        assertThrows(
                SessionNotFoundException.class,
                () -> store.recordRunOperation("s", "operation", "run-1"));
    }

    /** Checks missing-session precedence and parameterized handling of hostile identifiers and text. */
    @ParameterizedTest
    @ValueSource(strings = {"", ";MODE=PostgreSQL"})
    void missingSessionsAndHostileValuesAreHandledSafely(String mode) {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource(mode);
        JdbcSessionStore store = JdbcTestSupport.store(dataSource);

        assertThrows(
                SessionNotFoundException.class,
                () -> store.appendEntries("missing", 0, null, null));
        assertThrows(SessionNotFoundException.class, () -> store.switchTip("missing", 0, null));
        assertThrows(
                SessionNotFoundException.class,
                () -> store.updateMetadata("missing", 0, null, null));
        assertThrows(
                SessionNotFoundException.class,
                () -> store.findRunIdByOperationKey("missing", null));

        String sessionId = "safe-'; DELETE FROM ja_session; --";
        store.createSession(SessionKey.of(sessionId), "title", Map.of());
        String hostile = "x'); DELETE FROM ja_session_entry; --";
        SessionEntry entry = SessionEntry.message(
                "entry-1",
                sessionId,
                null,
                1,
                UserMessage.text(hostile),
                java.time.Instant.ofEpochMilli(1_700_000_000_000L));
        store.appendEntries(sessionId, 0, null, List.of(entry));
        Message decoded = MessageCodec.fromJson(store.loadEntries(sessionId).getFirst().payload());
        assertEquals(hostile, ((TextContent) ((UserMessage) decoded).content().getFirst()).text());
        assertEquals(1, store.listSessions("default", "default", 10, 0).size());
    }

    /** Asserts invalid input leaves both header and history untouched. */
    private static void assertInvalidAppend(
            JdbcSessionStore store,
            String sessionId,
            long version,
            String tip,
            SessionEntry... entries) {
        assertThrows(
                JaException.class,
                () -> store.appendEntries(sessionId, version, tip, List.of(entries)));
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
