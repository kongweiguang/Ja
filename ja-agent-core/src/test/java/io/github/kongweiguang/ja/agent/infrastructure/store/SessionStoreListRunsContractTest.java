/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.infrastructure.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.EntryBatch;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.domain.session.SessionStore;
import io.github.kongweiguang.ja.agent.domain.session.StoredRun;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Contract tests for {@link SessionStore#listRuns(SessionKey)} across in-memory and JSONL
 * stores, verifying tenant/user/session isolation, chronological ordering, cold-restart
 * durability, and empty-list semantics.
 *
 * @author kongweiguang
 */
class SessionStoreListRunsContractTest {
    private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
    private static final Instant T1 = Instant.parse("2026-01-01T00:01:00Z");
    private static final Instant T2 = Instant.parse("2026-01-01T00:02:00Z");
    private static final Instant T3 = Instant.parse("2026-01-01T00:03:00Z");

    @TempDir
    Path directory;

    /** Verifies exact tenant/user/session isolation — other tenants/sessions are never returned. */
    @Test
    void listRunsIsolatesByFullSessionKey() {
        forEachStore(store -> {
            SessionKey keyA = new SessionKey("tenant-a", "user-a", "session-a");
            SessionKey keyB = new SessionKey("tenant-a", "user-a", "session-b");
            SessionKey keyOtherTenant = new SessionKey("tenant-b", "user-a", "session-a");
            SessionKey keyOtherUser = new SessionKey("tenant-a", "user-b", "session-a");

            store.createSession(keyA, "a", Map.of());
            store.createSession(keyB, "b", Map.of());
            store.createSession(keyOtherTenant, "other-tenant", Map.of());
            store.createSession(keyOtherUser, "other-user", Map.of());

            startRun(store, keyA, "run-1", T0);
            startRun(store, keyB, "run-2", T0);
            startRun(store, keyOtherTenant, "run-3", T0);
            startRun(store, keyOtherUser, "run-4", T0);

            List<StoredRun> runsA = store.listRuns(keyA);
            assertEquals(1, runsA.size(), "Session A must have exactly 1 run");
            assertEquals("run-1", runsA.get(0).runId());
            assertEquals(keyA, runsA.get(0).sessionKey());

            assertEquals(1, store.listRuns(keyB).size(), "Session B must have exactly 1 run");
            assertEquals(1, store.listRuns(keyOtherTenant).size(),
                    "Other tenant must see only its own run");
            assertEquals(1, store.listRuns(keyOtherUser).size(),
                    "Other user must see only its own run");
        });
    }

    /** Verifies runs survive a cold restart (fresh store instance against the same directory). */
    @Test
    void listRunsSurvivesColdRestart() {
        Path root = directory.resolve("cold-restart");
        SessionKey key = new SessionKey("tenant-a", "user-a", "session-restart");

        JsonlSessionStore first = new JsonlSessionStore(root);
        first.createSession(key, "restart", Map.of());
        startRun(first, key, "run-1", T0);

        // Fresh instance against the same directory — simulates a cold restart.
        JsonlSessionStore second = new JsonlSessionStore(root);
        List<StoredRun> runs = second.listRuns(key);
        assertEquals(1, runs.size(), "Runs must survive cold restart");
        assertEquals("run-1", runs.get(0).runId());
        assertEquals(key, runs.get(0).sessionKey());
    }

    /**
     * JA-HOLISTIC-R3 #4: verifies chronological ordering with multiple runs in the SAME session,
     * including a timestamp tie broken by runId ASC. Every prior fixture persisted only ONE run
     * per session, so sorting was never actually exercised.
     *
     * <p>Persists 4 runs: run-z@t1, run-b@t2, run-a@t2 (same timestamp, persisted AFTER run-b
     * to prove the tie-breaker), run-m@t3. Expected order: [run-z, run-a, run-b, run-m].
     */
    @Test
    void listRunsOrdersMultipleRunsChronologicallyWithRunIdTieBreaker() {
        forEachStore(store -> {
            SessionKey key = new SessionKey("tenant-a", "user-a", "session-ordering");
            store.createSession(key, "ordering", Map.of());

            // Persist in NON-sorted order to prove the store sorts, not just returns insertion order.
            // Chain optimistic-locking version/tip across startRun calls.
            long version = 0L;
            String tip = null;
            version = startRun(store, key, "run-z", T1, version, tip).version();
            tip = "e-run-z";
            version = startRun(store, key, "run-b", T2, version, tip).version();
            tip = "e-run-b";
            // Same timestamp t2, reverse lexical ID, persisted AFTER run-b.
            version = startRun(store, key, "run-a", T2, version, tip).version();
            tip = "e-run-a";
            startRun(store, key, "run-m", T3, version, tip);

            List<StoredRun> runs = store.listRuns(key);
            assertEquals(4, runs.size(), "Must return all 4 runs");
            assertEquals(
                    List.of("run-z", "run-a", "run-b", "run-m"),
                    runs.stream().map(StoredRun::runId).toList(),
                    "Runs must be ordered by createdAt ASC, then runId ASC (tie at t2: run-a < run-b)");
        });
    }

    /**
     * JA-HOLISTIC-R3 #4: verifies the same multi-run chronological ordering survives a cold
     * restart with a fresh JsonlSessionStore instance against the same directory.
     */
    @Test
    void listRunsOrderingSurvivesColdRestart() {
        Path root = directory.resolve("cold-restart-ordering");
        SessionKey key = new SessionKey("tenant-a", "user-a", "session-restart-ordering");

        JsonlSessionStore first = new JsonlSessionStore(root);
        first.createSession(key, "restart-ordering", Map.of());
        long version = 0L;
        String tip = null;
        version = startRun(first, key, "run-z", T1, version, tip).version();
        tip = "e-run-z";
        version = startRun(first, key, "run-b", T2, version, tip).version();
        tip = "e-run-b";
        version = startRun(first, key, "run-a", T2, version, tip).version();
        tip = "e-run-a";
        startRun(first, key, "run-m", T3, version, tip);

        // Fresh instance against the same directory — simulates a cold restart.
        JsonlSessionStore second = new JsonlSessionStore(root);
        List<StoredRun> runs = second.listRuns(key);
        assertEquals(4, runs.size(), "All 4 runs must survive cold restart");
        assertEquals(
                List.of("run-z", "run-a", "run-b", "run-m"),
                runs.stream().map(StoredRun::runId).toList(),
                "Ordering must survive cold restart: createdAt ASC, then runId ASC");
    }

    /** Verifies empty list for unknown session or session with zero runs. */
    @Test
    void listRunsReturnsEmptyForUnknownOrRunlessSession() {
        forEachStore(store -> {
            SessionKey unknown = new SessionKey("tenant-a", "user-a", "nonexistent");
            assertTrue(store.listRuns(unknown).isEmpty(),
                    "Unknown session must return empty list");

            SessionKey empty = new SessionKey("tenant-a", "user-a", "empty-session");
            store.createSession(empty, "empty", Map.of());
            assertTrue(store.listRuns(empty).isEmpty(),
                    "Session with zero runs must return empty list");
        });
    }

    /** Verifies null key is rejected. */
    @Test
    void listRunsRejectsNullKey() {
        forEachStore(store -> {
            assertThrows(NullPointerException.class, () -> store.listRuns(null));
        });
    }

    /** Verifies returned list is immutable. */
    @Test
    void listRunsReturnsImmutableList() {
        forEachStore(store -> {
            SessionKey key = new SessionKey("tenant-a", "user-a", "session-immutable");
            store.createSession(key, "immutable", Map.of());
            startRun(store, key, "run-1", T0);

            List<StoredRun> runs = store.listRuns(key);
            assertThrows(UnsupportedOperationException.class,
                    () -> runs.add(runs.get(0)),
                    "Returned list must be immutable");
        });
    }

    /** Runs the supplied action against fresh in-memory and JSONL stores. */
    private void forEachStore(StoreAction action) {
        action.run(new InMemorySessionStore());
        action.run(new JsonlSessionStore(directory.resolve("jsonl-" + System.nanoTime())));
    }

    /** Starts a run with a single entry in a terminal state so multiple runs can coexist. */
    private static void startRun(SessionStore store, SessionKey key, String runId, Instant createdAt) {
        startRun(store, key, runId, createdAt, 0L, null);
    }

    /**
     * Starts a run with explicit optimistic-locking version and tip, returning the updated
     * snapshot so callers can chain subsequent startRun calls in the same session.
     */
    private static SessionSnapshot startRun(
            SessionStore store,
            SessionKey key,
            String runId,
            Instant createdAt,
            long expectedVersion,
            String expectedTipEntryId) {
        SessionEntry entry = SessionEntry.message(
                "e-" + runId,
                key.sessionId(),
                expectedTipEntryId,
                expectedVersion + 1,
                new UserMessage(List.of(TextContent.of("hello")), createdAt),
                createdAt);
        StoredRun run = new StoredRun(
                key, runId, RunState.COMPLETED, 0L, entry.id(), null, 0,
                Usage.ZERO, Duration.ZERO, null, null, null, null, 0, null, null,
                createdAt, createdAt, null);
        return store.startRun(
                        key, expectedVersion, expectedTipEntryId, EntryBatch.single(entry), run, "op-" + runId)
                .snapshot();
    }

    /** Action executed against one fresh store implementation. */
    @FunctionalInterface
    private interface StoreAction {
        void run(SessionStore store);
    }
}
