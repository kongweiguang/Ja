/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.SessionConflictException;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionNotFoundException;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.infrastructure.store.InMemorySessionStore;
import io.github.kongweiguang.ja.agent.infrastructure.store.JsonlSessionStore;
import io.github.kongweiguang.ja.agent.support.AgentTestSupport;
import io.github.kongweiguang.ja.agent.support.ScriptedMockProvider;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies complete SessionKey tenant/user/session isolation across in-memory, JSONL, and runtime paths.
 *
 * @author kongweiguang
 */
class TenantIsolationTest {
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");

    /** Verifies in-memory reads, appends, branches, deletion, and operation keys never cross partitions. */
    @Test
    void inMemoryStoreIsolatesIdenticalSessionIdsAcrossTenantsAndUsers() {
        InMemorySessionStore store = new InMemorySessionStore();
        SessionKey tenantA = new SessionKey("tenant-a", "user-a", "shared");
        SessionKey tenantB = new SessionKey("tenant-b", "user-b", "shared");
        SessionKey sameTenantOtherUser = new SessionKey("tenant-a", "user-b", "shared");
        SessionKey defaultTenant = SessionKey.of("shared");

        store.createSession(tenantA, "A", Map.of());
        store.createSession(tenantB, "B", Map.of());
        store.appendEntries(
                tenantA,
                0,
                null,
                List.of(entry("a1", null, 1, UserMessage.text("tenant-a-secret"))));
        store.appendEntries(
                tenantB,
                0,
                null,
                List.of(entry("b1", null, 1, UserMessage.text("tenant-b-secret"))));

        assertTrue(store.findSession(sameTenantOtherUser).isEmpty());
        assertTrue(store.findSession(defaultTenant).isEmpty());
        assertEquals("A", store.findSession(tenantA).orElseThrow().title());
        assertEquals("B", store.findSession(tenantB).orElseThrow().title());
        assertEquals(1, store.loadEntries(tenantA).size());
        assertEquals(1, store.loadEntries(tenantB).size());
        assertEquals("a1", store.loadEntries(tenantA).getFirst().id());
        assertEquals("b1", store.loadEntries(tenantB).getFirst().id());

        assertThrows(
                SessionConflictException.class,
                () -> store.appendEntries(
                        tenantB,
                        1,
                        "a1",
                        List.of(entry("b2", "a1", 2, UserMessage.text("cross-tenant-append")))));
        assertThrows(
                JaException.class,
                () -> store.switchTip(tenantB, 1, "a1"));
        assertEquals(1, store.loadEntries(tenantB).size());

        store.recordRunOperation(tenantA, "op", "run-a");
        assertTrue(store.findRunIdByOperationKey(tenantB, "op").isEmpty());
        store.recordRunOperation(tenantB, "op", "run-b");
        assertEquals(Optional.of("run-a"), store.findRunIdByOperationKey(tenantA, "op"));
        assertEquals(Optional.of("run-b"), store.findRunIdByOperationKey(tenantB, "op"));

        store.deleteSession(tenantB);
        assertTrue(store.findSession(tenantB).isEmpty());
        assertTrue(store.findSession(tenantA).isPresent());
        assertEquals(1, store.loadEntries(tenantA).size());
        assertEquals(1, store.listSessions("tenant-a", "user-a", 10, 0).size());
        assertTrue(store.listSessions("tenant-b", "user-b", 10, 0).isEmpty());
    }

    /** Verifies JSONL files are partitioned by full SessionKey and survive replay strictly isolated. */
    @Test
    void jsonlStoreIsolatesIdenticalSessionIdsAndRestoresStrictly(@TempDir Path directory) throws Exception {
        JsonlSessionStore store = new JsonlSessionStore(directory);
        SessionKey tenantA = new SessionKey("tenant-a", "user-a", "shared");
        SessionKey tenantB = new SessionKey("tenant-b", "user-b", "shared");
        SessionKey sameTenantOtherUser = new SessionKey("tenant-a", "user-b", "shared");

        store.createSession(tenantA, "A", Map.of());
        store.createSession(tenantB, "B", Map.of());
        store.appendEntries(
                tenantA,
                0,
                null,
                List.of(entry("a1", null, 1, UserMessage.text("tenant-a-only"))));
        store.appendEntries(
                tenantB,
                0,
                null,
                List.of(entry("b1", null, 1, UserMessage.text("tenant-b-only"))));

        long jsonlFiles;
        try (var files = Files.list(directory)) {
            jsonlFiles = files.filter(path -> path.getFileName().toString().endsWith(".jsonl")).count();
        }
        assertEquals(2, jsonlFiles);
        assertTrue(store.findSession(sameTenantOtherUser).isEmpty());
        assertTrue(store.findSession(SessionKey.of("shared")).isEmpty());
        assertEquals(1, store.loadEntries(tenantA).size());
        assertEquals("a1", store.loadEntries(tenantA).getFirst().id());
        assertEquals("b1", store.loadEntries(tenantB).getFirst().id());
        assertThrows(
                SessionConflictException.class,
                () -> store.appendEntries(
                        tenantB,
                        1,
                        "a1",
                        List.of(entry("b2", "a1", 2, UserMessage.text("cross-tenant")))));
        assertThrows(JaException.class, () -> store.switchTip(tenantB, 1, "a1"));
        assertThrows(SessionNotFoundException.class, () -> store.loadEntries(sameTenantOtherUser));

        JsonlSessionStore restored = new JsonlSessionStore(directory);
        assertEquals("A", restored.findSession(tenantA).orElseThrow().title());
        assertEquals("B", restored.findSession(tenantB).orElseThrow().title());
        assertTrue(restored.findSession(sameTenantOtherUser).isEmpty());
        assertEquals("a1", restored.loadEntries(tenantA).getFirst().id());
        assertEquals("b1", restored.loadEntries(tenantB).getFirst().id());

        restored.deleteSession(tenantB);
        assertTrue(restored.findSession(tenantB).isEmpty());
        assertEquals("a1", restored.loadEntries(tenantA).getFirst().id());
        assertEquals(1, new JsonlSessionStore(directory).loadEntries(tenantA).size());
    }

    /** Verifies runtime cache facades and string-id shortcuts stay inside their exact SessionKey partition. */
    @Test
    void runtimeCacheAndStringShortcutsNeverCrossTenantBoundaries() throws Exception {
        InMemorySessionStore store = new InMemorySessionStore();
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueueText("answer-a")
                .enqueueText("answer-b");
        SessionKey tenantA = new SessionKey("tenant-a", "user-a", "shared");
        SessionKey tenantB = new SessionKey("tenant-b", "user-b", "shared");
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .sessionStore(store)
                .build()) {
            AgentSession sessionA = runtime.openSession(tenantA);
            AgentSession sessionB = runtime.openSession(tenantB);

            assertNotSame(sessionA, sessionB);
            assertEquals(tenantA, sessionA.key());
            assertEquals(tenantB, sessionB.key());
            assertSame(sessionA, runtime.openSession(tenantA));
            assertSame(sessionB, runtime.openSession(tenantB));
            assertSame(sessionA, runtime.getSession(tenantA));
            assertSame(sessionB, runtime.getSession(tenantB));

            AgentResult resultA = AgentTestSupport.await(sessionA.prompt("input-a"));
            AgentResult resultB = AgentTestSupport.await(sessionB.prompt("input-b"));
            assertEquals(RunState.COMPLETED, resultA.state());
            assertEquals(RunState.COMPLETED, resultB.state());
            assertTrue(allText(AgentTestSupport.messages(sessionA)).contains("input-a"));
            assertFalse(allText(AgentTestSupport.messages(sessionA)).contains("input-b"));
            assertTrue(allText(AgentTestSupport.messages(sessionB)).contains("input-b"));
            assertFalse(allText(AgentTestSupport.messages(sessionB)).contains("input-a"));

            assertTrue(runtime.findSession(SessionKey.of("shared")).isEmpty());
            assertThrows(SessionNotFoundException.class, () -> runtime.getSession("shared"));
            assertThrows(SessionNotFoundException.class, () -> runtime.getSession(SessionKey.of("shared")));

            runtime.deleteSession(SessionKey.of("shared"));
            assertTrue(runtime.findSession(tenantA).isPresent());
            assertTrue(runtime.findSession(tenantB).isPresent());

            runtime.deleteSession(tenantB);
            assertTrue(runtime.findSession(tenantB).isEmpty());
            assertTrue(runtime.findSession(tenantA).isPresent());
            assertEquals(1, store.listSessions("tenant-a", "user-a", 10, 0).size());
            assertEquals(0, store.listSessions("tenant-b", "user-b", 10, 0).size());
        }
    }

    /** Creates one immutable message entry for the shared session id used by isolation fixtures. */
    private static SessionEntry entry(String id, String parentId, long revision, Message message) {
        return SessionEntry.message(id, "shared", parentId, revision, message, NOW.plusSeconds(revision));
    }

    /** Concatenates visible user and assistant text for isolation assertions. */
    private static String allText(List<Message> messages) {
        StringBuilder text = new StringBuilder();
        for (Message message : messages) {
            if (message instanceof UserMessage user) {
                user.content().stream()
                        .filter(TextContent.class::isInstance)
                        .map(TextContent.class::cast)
                        .forEach(block -> text.append(block.text()));
            } else if (message instanceof AssistantMessage assistant) {
                text.append(assistant.text());
            }
        }
        return text.toString();
    }
}
