/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.store.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
import io.github.kongweiguang.ja.agent.domain.session.SessionStore;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Verifies physical tenant/user isolation in the JDBC schema and every session store operation.
 *
 * @author kongweiguang
 */
class JdbcTenantIsolationTest {
    /** Equal session, entry, and operation identifiers stay strictly inside their owning partition. */
    @ParameterizedTest
    @ValueSource(strings = {"", ";MODE=PostgreSQL"})
    void sameSessionIdAcrossTenantsAndUsersIsPhysicallyIsolated(String mode) throws Exception {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource(mode);
        JdbcSessionStore store = JdbcTestSupport.store(dataSource);
        SessionKey tenantA = new SessionKey("tenant-a", "user-a", "shared");
        SessionKey tenantB = new SessionKey("tenant-b", "user-b", "shared");
        SessionKey sameTenantOtherUser = new SessionKey("tenant-a", "user-b", "shared");
        SessionKey sameUserOtherTenant = new SessionKey("tenant-b", "user-a", "shared");

        store.createSession(tenantA, "A", Map.of("owner", "tenant-a"));
        store.createSession(tenantB, "B", Map.of("owner", "tenant-b"));
        store.createSession(sameTenantOtherUser, "C", Map.of("owner", "user-b"));
        assertThrows(
                SessionConflictException.class,
                () -> store.createSession(tenantA, "duplicate", Map.of()));

        assertTrue(store.findSession(sameUserOtherTenant).isEmpty());
        assertTrue(store.findSession(SessionKey.of("shared")).isEmpty());
        assertEquals("A", store.findSession(tenantA).orElseThrow().title());
        assertEquals("B", store.findSession(tenantB).orElseThrow().title());
        assertEquals("C", store.findSession(sameTenantOtherUser).orElseThrow().title());

        store.appendEntries(
                tenantA,
                0,
                null,
                List.of(JdbcTestSupport.entry("shared", "e1", null, 1, "secret-a")));
        store.appendEntries(
                tenantB,
                0,
                null,
                List.of(JdbcTestSupport.entry("shared", "e1", null, 1, "secret-b")));
        store.appendEntries(
                sameTenantOtherUser,
                0,
                null,
                List.of(JdbcTestSupport.entry("shared", "e1", null, 1, "secret-c")));

        assertEquals("secret-a", text(store.loadEntries(tenantA).getFirst()));
        assertEquals("secret-b", text(store.loadEntries(tenantB).getFirst()));
        assertEquals("secret-c", text(store.loadEntries(sameTenantOtherUser).getFirst()));
        assertEquals(1L, store.findSession(tenantA).orElseThrow().version());
        assertEquals(1L, store.findSession(tenantB).orElseThrow().version());

        store.appendEntries(
                tenantA,
                1,
                "e1",
                List.of(JdbcTestSupport.entry("shared", "a-only", "e1", 2, "a-only")));
        assertEquals(2L, store.findSession(tenantA).orElseThrow().version());
        assertEquals(1L, store.findSession(tenantB).orElseThrow().version());
        assertEquals(1, store.loadEntries(tenantB).size());
        assertThrows(JaException.class, () -> store.switchTip(tenantB, 1, "a-only"));
        assertEquals(1L, store.findSession(tenantB).orElseThrow().version());
        assertThrows(
                SessionConflictException.class,
                () -> store.appendEntries(
                        tenantB,
                        2,
                        "a-only",
                        List.of(JdbcTestSupport.entry("shared", "b2", "a-only", 3, "cross"))));

        SessionStore.OperationAppendResult resultA = store.appendEntriesWithOperation(
                tenantA,
                2,
                "a-only",
                List.of(JdbcTestSupport.entry("shared", "a-op-entry", "a-only", 3, "a-op")),
                "shared-operation",
                "run-a");
        SessionStore.OperationAppendResult resultB = store.appendEntriesWithOperation(
                tenantB,
                1,
                "e1",
                List.of(JdbcTestSupport.entry("shared", "b-op-entry", "e1", 2, "b-op")),
                "shared-operation",
                "run-b");
        assertEquals("run-a", resultA.runId());
        assertEquals("run-b", resultB.runId());
        assertEquals(
                Optional.of("run-a"),
                store.findRunIdByOperationKey(tenantA, "shared-operation"));
        assertEquals(
                Optional.of("run-b"),
                store.findRunIdByOperationKey(tenantB, "shared-operation"));
        assertTrue(store.findRunIdByOperationKey(sameTenantOtherUser, "shared-operation").isEmpty());

        store.recordRunOperation(tenantA, "recorded", "run-record-a");
        store.recordRunOperation(tenantB, "recorded", "run-record-b");
        assertEquals(Optional.of("run-record-a"), store.findRunIdByOperationKey(tenantA, "recorded"));
        assertEquals(Optional.of("run-record-b"), store.findRunIdByOperationKey(tenantB, "recorded"));

        assertEquals(1, store.listSessions("tenant-a", "user-a", 10, 0).size());
        assertEquals(1, store.listSessions("tenant-b", "user-b", 10, 0).size());
        assertEquals(1, store.listSessions("tenant-a", "user-b", 10, 0).size());

        store.deleteSession(tenantA);
        assertTrue(store.findSession(tenantA).isEmpty());
        assertThrows(SessionNotFoundException.class, () -> store.loadEntries(tenantA));
        assertEquals("secret-b", text(store.loadEntries(tenantB).getFirst()));
        assertEquals(2, store.loadEntries(tenantB).size());
        assertEquals("secret-c", text(store.loadEntries(sameTenantOtherUser).getFirst()));
        assertEquals(
                Optional.of("run-b"),
                store.findRunIdByOperationKey(tenantB, "shared-operation"));
        assertEquals(Optional.of("run-record-b"), store.findRunIdByOperationKey(tenantB, "recorded"));
        assertTrue(store.findRunIdByOperationKey(sameTenantOtherUser, "shared-operation").isEmpty());

        store.deleteSession(tenantB);
        assertTrue(store.findSession(tenantB).isEmpty());
        assertThrows(SessionNotFoundException.class, () -> store.loadEntries(tenantB));
        assertEquals("secret-c", text(store.loadEntries(sameTenantOtherUser).getFirst()));
        assertEquals(1, JdbcTestSupport.count(dataSource, JdbcSessionSchema.SESSION_TABLE));
        assertEquals(1, JdbcTestSupport.count(dataSource, JdbcSessionSchema.ENTRY_TABLE));
        assertEquals(0, JdbcTestSupport.count(dataSource, JdbcSessionSchema.OPERATION_TABLE));
    }

    /** Decodes the stored user-message text to prove rows carry the expected tenant payload. */
    private static String text(SessionEntry entry) {
        Message message = MessageCodec.fromJson(entry.payload());
        return ((TextContent) ((UserMessage) message).content().getFirst()).text();
    }
}
