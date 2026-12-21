/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.store.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.session.SessionConflictException;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Stress-tests the relational row lock plus version predicate under simultaneous virtual-thread writers.
 *
 * @author kongweiguang
 */
class JdbcSessionStoreConcurrencyTest {
    private static final int WRITERS = 16;

    /** Exactly one writer may win a given expected version; every loser must observe a domain conflict. */
    @ParameterizedTest
    @ValueSource(strings = {"", ";MODE=PostgreSQL"})
    void concurrentAppendHasExactlyOneCasWinner(String mode) throws Exception {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource(mode);
        JdbcSessionStore store = JdbcTestSupport.store(dataSource);
        SessionKey key = SessionKey.of("s");
        store.createSession(key, "title", Map.of());
        CountDownLatch ready = new CountDownLatch(WRITERS);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        List<Future<String>> results = new ArrayList<>();
        try {
            for (int index = 0; index < WRITERS; index++) {
                String entryId = "entry-" + index;
                results.add(executor.submit(() -> {
                    ready.countDown();
                    try {
                        start.await();
                        store.appendEntries(
                                key,
                                0L,
                                null,
                                List.of(JdbcTestSupport.entry("s", entryId, null, 1L)));
                        return "success";
                    } catch (SessionConflictException error) {
                        return "conflict";
                    } catch (InterruptedException error) {
                        Thread.currentThread().interrupt();
                        throw error;
                    }
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS), "writers did not become ready");
            start.countDown();
            int successes = 0;
            int conflicts = 0;
            for (Future<String> result : results) {
                String outcome = result.get(20, TimeUnit.SECONDS);
                if (outcome.equals("success")) {
                    successes++;
                } else if (outcome.equals("conflict")) {
                    conflicts++;
                }
            }
            assertEquals(1, successes);
            assertEquals(WRITERS - 1, conflicts);
        } finally {
            start.countDown();
            executor.shutdownNow();
        }

        SessionSnapshot snapshot = store.findSession(key).orElseThrow();
        assertEquals(1L, snapshot.version());
        assertEquals(1, store.loadEntries(key).size());
        assertEquals(snapshot.tipEntryId(), store.loadEntries(key).getFirst().id());
        assertEquals(1L, store.loadEntries(key).getFirst().revision());
        assertEquals(1, JdbcTestSupport.count(dataSource, JdbcSessionSchema.SESSION_TABLE));
        assertEquals(1, JdbcTestSupport.count(dataSource, JdbcSessionSchema.ENTRY_TABLE));
        assertEquals(0, JdbcTestSupport.count(dataSource, JdbcSessionSchema.OPERATION_TABLE));
    }

    /** Concurrent reuse of one operation key must produce one binding and domain conflicts for other runs. */
    @ParameterizedTest
    @ValueSource(strings = {"", ";MODE=PostgreSQL"})
    void concurrentOperationKeyHasOneBinding(String mode) throws Exception {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource(mode);
        JdbcSessionStore store = JdbcTestSupport.store(dataSource);
        SessionKey key = SessionKey.of("s");
        store.createSession(key, "title", Map.of());
        CountDownLatch ready = new CountDownLatch(WRITERS);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        List<Future<String>> results = new ArrayList<>();
        try {
            for (int index = 0; index < WRITERS; index++) {
                String runId = "run-" + index;
                results.add(executor.submit(() -> {
                    ready.countDown();
                    try {
                        start.await();
                        store.recordRunOperation(key, "operation", runId);
                        return runId;
                    } catch (SessionConflictException error) {
                        return "conflict";
                    } catch (InterruptedException error) {
                        Thread.currentThread().interrupt();
                        throw error;
                    }
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS), "writers did not become ready");
            start.countDown();
            int successes = 0;
            int conflicts = 0;
            String winner = null;
            for (Future<String> result : results) {
                String outcome = result.get(20, TimeUnit.SECONDS);
                if (outcome.equals("conflict")) {
                    conflicts++;
                } else {
                    successes++;
                    winner = outcome;
                }
            }
            assertEquals(1, successes);
            assertEquals(WRITERS - 1, conflicts);
            assertEquals(java.util.Optional.of(winner), store.findRunIdByOperationKey(key, "operation"));
            assertEquals(0L, store.findSession(key).orElseThrow().version());
            assertEquals(1, JdbcTestSupport.count(dataSource, JdbcSessionSchema.OPERATION_TABLE));
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
    }
}
