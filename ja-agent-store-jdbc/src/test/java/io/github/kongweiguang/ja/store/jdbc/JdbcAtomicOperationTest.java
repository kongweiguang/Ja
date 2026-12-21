/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.store.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.agent.domain.session.SessionConflictException;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionStore;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Verifies single-transaction atomic append with operation binding and idempotent retries.
 *
 * @author kongweiguang
 */
class JdbcAtomicOperationTest {
    private static final int WRITERS = 16;

    /** A repeated operation key returns its original run without appending or advancing the version. */
    @ParameterizedTest
    @ValueSource(strings = {"", ";MODE=PostgreSQL"})
    void repeatedOperationReturnsExistingBindingWithoutVersionAdvance(String mode) throws Exception {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource(mode);
        JdbcSessionStore store = JdbcTestSupport.store(dataSource);
        SessionKey key = new SessionKey("tenant", "user", "repeat");
        store.createSession(key, "title", Map.of());

        SessionStore.OperationAppendResult first = store.appendEntriesWithOperation(
                key,
                0,
                null,
                List.of(JdbcTestSupport.entry("repeat", "e1", null, 1, "first")),
                "op-1",
                "run-1");

        assertFalse(first.existingOperation());
        assertEquals("run-1", first.runId());
        assertEquals(1L, first.snapshot().version());
        assertEquals("e1", first.snapshot().tipEntryId());
        assertEquals(1, store.loadEntries(key).size());
        assertEquals(Optional.of("run-1"), store.findRunIdByOperationKey(key, "op-1"));

        SessionStore.OperationAppendResult retry = store.appendEntriesWithOperation(
                key,
                99,
                "stale-tip",
                List.of(JdbcTestSupport.entry("repeat", "e2", "e1", 2, "second")),
                "op-1",
                "run-2");

        assertTrue(retry.existingOperation());
        assertEquals("run-1", retry.runId());
        assertEquals(1L, retry.snapshot().version());
        assertEquals("e1", retry.snapshot().tipEntryId());
        assertEquals(1, store.loadEntries(key).size());
        assertEquals(1L, store.findSession(key).orElseThrow().version());
        assertEquals(Optional.of("run-1"), store.findRunIdByOperationKey(key, "op-1"));
        assertEquals(1, JdbcTestSupport.count(dataSource, JdbcSessionSchema.OPERATION_TABLE));
    }

    /** A new operation that fails validation or CAS leaves no entries, operation row, or version change. */
    @ParameterizedTest
    @ValueSource(strings = {"", ";MODE=PostgreSQL"})
    void failedNewOperationRollsBackEntriesAndBinding(String mode) throws Exception {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource(mode);
        JdbcSessionStore store = JdbcTestSupport.store(dataSource);
        SessionKey key = SessionKey.of("rollback");
        store.createSession(key, "title", Map.of());
        SessionStore.OperationAppendResult seeded = store.appendEntriesWithOperation(
                key,
                0,
                null,
                List.of(JdbcTestSupport.entry("rollback", "e1", null, 1, "seed")),
                "op-1",
                "run-1");
        assertFalse(seeded.existingOperation());

        assertThrows(
                SessionConflictException.class,
                () -> store.appendEntriesWithOperation(
                        key,
                        0,
                        null,
                        List.of(JdbcTestSupport.entry("rollback", "e2", "e1", 2, "stale")),
                        "op-stale",
                        "run-stale"));
        assertThrows(
                JaException.class,
                () -> store.appendEntriesWithOperation(
                        key,
                        1,
                        "e1",
                        List.of(JdbcTestSupport.entry("rollback", "bad-parent", "wrong", 2, "bad")),
                        "op-invalid",
                        "run-invalid"));
        assertThrows(
                JaException.class,
                () -> store.appendEntriesWithOperation(
                        key,
                        1,
                        "e1",
                        List.of(JdbcTestSupport.entry("rollback", "e1", "e1", 2, "duplicate-id")),
                        "op-duplicate",
                        "run-duplicate"));

        assertEquals(1, store.loadEntries(key).size());
        assertEquals("e1", store.loadEntries(key).getFirst().id());
        assertEquals(1L, store.findSession(key).orElseThrow().version());
        assertEquals("e1", store.findSession(key).orElseThrow().tipEntryId());
        assertTrue(store.findRunIdByOperationKey(key, "op-stale").isEmpty());
        assertTrue(store.findRunIdByOperationKey(key, "op-invalid").isEmpty());
        assertTrue(store.findRunIdByOperationKey(key, "op-duplicate").isEmpty());
        assertEquals(Optional.of("run-1"), store.findRunIdByOperationKey(key, "op-1"));
        assertEquals(1, JdbcTestSupport.count(dataSource, JdbcSessionSchema.OPERATION_TABLE));
    }

    /** Blank operation identifiers are rejected before any persistence side effect. */
    @ParameterizedTest
    @ValueSource(strings = {"", ";MODE=PostgreSQL"})
    void blankOperationInputsAreRejected(String mode) throws Exception {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource(mode);
        JdbcSessionStore store = JdbcTestSupport.store(dataSource);
        SessionKey key = SessionKey.of("blank");
        store.createSession(key, "title", Map.of());

        assertThrows(
                JaException.class,
                () -> store.appendEntriesWithOperation(
                        key,
                        0,
                        null,
                        List.of(JdbcTestSupport.entry("blank", "e1", null, 1, "x")),
                        " ",
                        "run-1"));
        assertThrows(
                JaException.class,
                () -> store.appendEntriesWithOperation(
                        key,
                        0,
                        null,
                        List.of(JdbcTestSupport.entry("blank", "e1", null, 1, "x")),
                        "op-1",
                        " "));

        assertEquals(0L, store.findSession(key).orElseThrow().version());
        assertEquals(0, store.loadEntries(key).size());
        assertEquals(0, JdbcTestSupport.count(dataSource, JdbcSessionSchema.OPERATION_TABLE));
    }

    /** Concurrent calls with one operation key append exactly once and all observe the same run id. */
    @ParameterizedTest
    @ValueSource(strings = {"", ";MODE=PostgreSQL"})
    void concurrentAppendWithSameOperationAppendsOnce(String mode) throws Exception {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource(mode);
        JdbcSessionStore store = JdbcTestSupport.store(dataSource);
        SessionKey key = SessionKey.of("concurrent");
        store.createSession(key, "title", Map.of());
        CountDownLatch ready = new CountDownLatch(WRITERS);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        List<Future<SessionStore.OperationAppendResult>> results = new ArrayList<>();
        try {
            for (int index = 0; index < WRITERS; index++) {
                String proposedRunId = "run-" + index;
                results.add(executor.submit(() -> {
                    ready.countDown();
                    try {
                        start.await();
                        return store.appendEntriesWithOperation(
                                key,
                                0,
                                null,
                                List.of(JdbcTestSupport.entry(
                                        "concurrent", "e1", null, 1, "once")),
                                "op-concurrent",
                                proposedRunId);
                    } catch (InterruptedException error) {
                        Thread.currentThread().interrupt();
                        throw error;
                    }
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS), "writers did not become ready");
            start.countDown();
            int newOperations = 0;
            int existingOperations = 0;
            Set<String> runIds = new HashSet<>();
            for (Future<SessionStore.OperationAppendResult> future : results) {
                SessionStore.OperationAppendResult result = future.get(20, TimeUnit.SECONDS);
                runIds.add(result.runId());
                assertEquals(1L, result.snapshot().version());
                assertEquals("e1", result.snapshot().tipEntryId());
                if (result.existingOperation()) {
                    existingOperations++;
                } else {
                    newOperations++;
                }
            }
            assertEquals(1, newOperations);
            assertEquals(WRITERS - 1, existingOperations);
            assertEquals(1, runIds.size());
            String winner = runIds.iterator().next();
            assertEquals(Optional.of(winner), store.findRunIdByOperationKey(key, "op-concurrent"));
        } finally {
            start.countDown();
            executor.shutdownNow();
        }

        assertEquals(1, store.loadEntries(key).size());
        assertEquals(1L, store.findSession(key).orElseThrow().version());
        assertEquals(1, JdbcTestSupport.count(dataSource, JdbcSessionSchema.OPERATION_TABLE));
    }
}
