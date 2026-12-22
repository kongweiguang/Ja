/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.infrastructure.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.execution.ExecutionPhase;
import io.github.kongweiguang.ja.agent.domain.intent.ToolIntent;
import io.github.kongweiguang.ja.agent.domain.intent.ToolIntentState;
import io.github.kongweiguang.ja.agent.domain.run.ExecutionFence;
import io.github.kongweiguang.ja.agent.domain.run.RunKey;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.CommitResult;
import io.github.kongweiguang.ja.agent.domain.session.CompactionPayload;
import io.github.kongweiguang.ja.agent.domain.session.EntryBatch;
import io.github.kongweiguang.ja.agent.domain.session.JournalEvent;
import io.github.kongweiguang.ja.agent.domain.session.RunCommit;
import io.github.kongweiguang.ja.agent.domain.session.SessionConflictException;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionReadView;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.domain.session.SessionStorageException;
import io.github.kongweiguang.ja.agent.domain.session.StartRunCommand;
import io.github.kongweiguang.ja.agent.domain.session.StoredRun;
import io.github.kongweiguang.ja.agent.domain.session.SuspensionSubmitResult;
import io.github.kongweiguang.ja.agent.domain.suspension.ApprovalAnswer;
import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionState;
import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionSubmission;
import io.github.kongweiguang.ja.agent.domain.governance.RunAccounting;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies JSONL-specific durability guarantees: full reload after re-instantiation, truncated
 * trailing line self-healing, mid-file corruption rejection, and concurrent file-channel locking.
 *
 * @author kongweiguang
 */
class JsonlRestartAndTailCorruptionTest {
    private static final Instant T0 = StoreContractTests.T0;

    /** Verifies sessions, compaction boundaries, runs, checkpoints, intents, suspensions, and journal reload intact. */
    @Test
    void fullStateSurvivesStoreReinstantiation(@TempDir Path directory) {
        Path root = directory.resolve("store");
        JsonlSessionStore store = new JsonlSessionStore(root);
        SessionKey key = new SessionKey("tenant-a", "user-1", "reload-session");
        RunKey runKey = RunKey.of(key, "run-reload");
        store.create(key, "initial title", Map.of("k", "v"));

        ExecutionFence fence = StoreContractTests.fence("owner-1", 1L, T0.plusSeconds(300));
        SessionEntry u1 = StoreContractTests.userEntry("u1", key, null, 1L, "hello", T0);
        StoredRun initialRun = new StoredRun(
                runKey, RunState.RUNNING, ExecutionPhase.PREPARE_TURN, 0L, fence, "u1", null,
                StoreContractTests.profileSnapshot(key), RunAccounting.ZERO, null, null, null, null, 0,
                null, null, null, T0, T0, null);
        CommitResult started = store.start(new StartRunCommand(
                key, 0L, null, EntryBatch.single(u1), initialRun,
                StoreContractTests.checkpoint(runKey, 0L, ExecutionPhase.PREPARE_TURN, "u1", null),
                "op-reload", "fp-reload", fence, List.of(StoreContractTests.milestone("run_started", "u1"))));

        SessionEntry comp = SessionEntry.compaction(
                "c1", key.sessionId(), "u1", 2L, new CompactionPayload("u1", "sum", 100L, 20L), T0.plusSeconds(1));
        CommitResult compacted = store.commit(new RunCommit.CommitCompaction(
                runKey, started.run().revision(), "u1", fence, EntryBatch.single(comp),
                StoreContractTests.checkpoint(runKey, 1L, ExecutionPhase.PREPARE_TOOLS, "c1", "b-r"),
                RunAccounting.ZERO, List.of(StoreContractTests.milestone("compacted", "c1"))));

        ToolIntent intent = StoreContractTests.preparedIntent(runKey, "b-r", 0, "tc-r", "refund", "ek-r-0");
        SuspensionBatch batch = StoreContractTests.openApprovalBatch(
                runKey, "b-r", "item-r", "tc-r", "refund", T0.plusSeconds(600));
        store.commit(new RunCommit.OpenSuspension(
                runKey, compacted.run().revision(), "c1", fence, EntryBatch.of(List.of()),
                List.of(intent), batch,
                StoreContractTests.checkpoint(runKey, 2L, ExecutionPhase.PREPARE_TOOLS, "c1", "b-r"),
                List.of(StoreContractTests.milestone("suspension_opened", null))));

        JsonlSessionStore reopened = new JsonlSessionStore(root);
        SessionReadView view = reopened.readActive(key);
        assertEquals("c1", view.session().tipEntryId());
        assertEquals("sum", view.boundary().summary());
        assertEquals(List.of("u1"), view.activeEntries().stream().map(SessionEntry::id).toList());
        assertEquals(RunState.SUSPENDED, reopened.findRun(runKey).orElseThrow().state());
        assertEquals("b-r", reopened.findCheckpoint(runKey).orElseThrow().batchId());
        assertEquals(ToolIntentState.PREPARED, reopened.findIntents(runKey, "b-r").getFirst().state());
        assertEquals(SuspensionState.OPEN, reopened.findOpen(runKey).orElseThrow().state());
        assertEquals(3L, reopened.highWatermark(runKey));
        List<JournalEvent> events = reopened.readAfter(runKey, 0L, 10);
        assertEquals(List.of("run_started", "compacted", "suspension_opened"),
                events.stream().map(JournalEvent::eventType).toList());

        // Operation idempotency binding survives restart.
        CommitResult replay = reopened.start(new StartRunCommand(
                key, 0L, null, EntryBatch.single(u1), initialRun,
                StoreContractTests.checkpoint(runKey, 0L, ExecutionPhase.PREPARE_TURN, "u1", null),
                "op-reload", "fp-reload", fence, List.of()));
        assertTrue(replay.idempotentReplay());
        assertEquals("run-reload", replay.run().runId());

        // Submit decision on reopened store and confirm durability on a third instance.
        SuspensionSubmitResult decided = reopened.submit(
                runKey, "b-r",
                new SuspensionSubmission("item-r", 0L, "sub-r", "alice", new ApprovalAnswer(true, "ok")),
                T0.plusSeconds(5));
        assertTrue(decided.becameReady());

        JsonlSessionStore reopenedAgain = new JsonlSessionStore(root);
        assertEquals(SuspensionState.READY, reopenedAgain.findBatch(runKey, "b-r").orElseThrow().state());
    }

    /** Verifies a torn trailing JSONL line is tolerated on read and healed by the next atomic write. */
    @Test
    void truncatedTrailingLineSelfHealsOnNextWrite(@TempDir Path directory) throws IOException {
        Path root = directory.resolve("store");
        JsonlSessionStore store = new JsonlSessionStore(root);
        SessionKey key = new SessionKey("tenant-a", "user-1", "tail-heal");
        SessionSnapshot created = store.create(key, "before-crash", Map.of());

        Path logFile = singleSessionFile(root);
        Files.writeString(
                logFile,
                "{\"kind\":\"snapshot\",\"snapshot\":{\"broken",
                StandardCharsets.UTF_8,
                StandardOpenOption.APPEND);

        JsonlSessionStore reopened = new JsonlSessionStore(root);
        assertEquals(created, reopened.find(key).orElseThrow());

        SessionSnapshot updated = reopened.updateMetadata(key, 0L, "after-heal", Map.of("healed", "true"));
        assertEquals(1L, updated.version());
        assertEquals("after-heal", updated.title());

        // After healing, the file contains only valid JSON lines with no truncated fragment.
        List<String> lines = Files.readAllLines(logFile, StandardCharsets.UTF_8);
        assertFalse(lines.isEmpty());
        for (String line : lines) {
            assertFalse(line.contains("{\"broken"), "torn trailing line should have been removed: " + line);
        }

        JsonlSessionStore verified = new JsonlSessionStore(root);
        assertEquals("after-heal", verified.find(key).orElseThrow().title());
        assertEquals(1L, verified.find(key).orElseThrow().version());
    }

    /** Verifies corrupt headers, mid-file corruption, and unknown record kinds always fail fast. */
    @Test
    void midFileAndHeaderCorruptionFailFast(@TempDir Path directory) throws IOException {
        // Mid-file corruption
        Path midRoot = directory.resolve("mid");
        JsonlSessionStore midStore = new JsonlSessionStore(midRoot);
        SessionKey midKey = new SessionKey("tenant-a", "user-1", "mid-corrupt");
        midStore.create(midKey, "v0", Map.of());
        midStore.updateMetadata(midKey, 0L, "v1", Map.of());

        Path midFile = singleSessionFile(midRoot);
        List<String> midLines = new ArrayList<>(Files.readAllLines(midFile, StandardCharsets.UTF_8));
        assertTrue(midLines.size() >= 2);
        midLines.add(1, "{\"kind\":\"corrupted-mid");
        Files.write(midFile, midLines, StandardCharsets.UTF_8);
        assertThrows(SessionStorageException.class, () -> new JsonlSessionStore(midRoot).find(midKey));

        // Corrupt header
        Path hdrRoot = directory.resolve("hdr");
        JsonlSessionStore hdrStore = new JsonlSessionStore(hdrRoot);
        SessionKey hdrKey = new SessionKey("tenant-a", "user-1", "hdr-corrupt");
        hdrStore.create(hdrKey, "v0", Map.of());
        Path hdrFile = singleSessionFile(hdrRoot);
        Files.writeString(hdrFile, "{not-valid-header\n", StandardCharsets.UTF_8);
        assertThrows(SessionStorageException.class, () -> new JsonlSessionStore(hdrRoot).find(hdrKey));

        // Unknown record kind at tail (valid JSON, invalid domain record kind) must still fail fast.
        Path kindRoot = directory.resolve("kind");
        JsonlSessionStore kindStore = new JsonlSessionStore(kindRoot);
        SessionKey kindKey = new SessionKey("tenant-a", "user-1", "unknown-kind");
        kindStore.create(kindKey, "v0", Map.of());
        Path kindFile = singleSessionFile(kindRoot);
        Files.writeString(
                kindFile,
                "{\"kind\":\"unknown-record-kind\"}\n",
                StandardCharsets.UTF_8,
                StandardOpenOption.APPEND);
        assertThrows(SessionStorageException.class, () -> new JsonlSessionStore(kindRoot).find(kindKey));
    }

    /** Verifies concurrent FileChannel-locked writers across separate store instances never corrupt the log. */
    @Test
    void concurrentStoreInstancesSerializeSafelyWithFileLocks(@TempDir Path directory) throws Exception {
        Path root = directory.resolve("locked");
        SessionKey key = new SessionKey("tenant-a", "user-1", "locked-session");
        new JsonlSessionStore(root).create(key, "initial", Map.of());

        int writers = 12;
        CountDownLatch ready = new CountDownLatch(writers);
        CountDownLatch go = new CountDownLatch(1);
        List<SessionSnapshot> results = new ArrayList<>();

        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<SessionSnapshot>> futures = new ArrayList<>();
            for (int index = 0; index < writers; index++) {
                int idx = index;
                futures.add(pool.submit(() -> {
                    JsonlSessionStore instance = new JsonlSessionStore(root);
                    ready.countDown();
                    await(go);
                    while (true) {
                        SessionSnapshot current = instance.find(key).orElseThrow();
                        try {
                            return instance.updateMetadata(
                                    key, current.version(), "title-" + idx, Map.of("writer", Integer.toString(idx)));
                        } catch (SessionConflictException ignored) {
                            // Retry CAS under contention until every writer commits once.
                        }
                    }
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            go.countDown();
            for (Future<SessionSnapshot> future : futures) {
                results.add(future.get(30, TimeUnit.SECONDS));
            }
        }

        assertEquals(writers, results.size());
        SessionSnapshot finalSnapshot = new JsonlSessionStore(root).find(key).orElseThrow();
        assertEquals(writers, finalSnapshot.version());
    }

    /** Finds the single SHA-256 session JSONL file inside the store directory. */
    private static Path singleSessionFile(Path root) throws IOException {
        try (Stream<Path> files = Files.list(root)) {
            return files.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".jsonl"))
                    .findFirst()
                    .orElseThrow();
        }
    }

    /** Awaits a latch while preserving thread interruption state. */
    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted", error);
        }
    }
}
