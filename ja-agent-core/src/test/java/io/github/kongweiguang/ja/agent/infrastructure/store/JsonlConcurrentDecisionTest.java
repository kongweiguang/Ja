/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.infrastructure.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.execution.ExecutionPhase;
import io.github.kongweiguang.ja.agent.domain.governance.RunAccounting;
import io.github.kongweiguang.ja.agent.domain.intent.ToolIntent;
import io.github.kongweiguang.ja.agent.domain.run.ExecutionFence;
import io.github.kongweiguang.ja.agent.domain.run.RunKey;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.CommitResult;
import io.github.kongweiguang.ja.agent.domain.session.EntryBatch;
import io.github.kongweiguang.ja.agent.domain.session.RunCommit;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.StartRunCommand;
import io.github.kongweiguang.ja.agent.domain.session.StoredRun;
import io.github.kongweiguang.ja.agent.domain.session.SuspensionSubmitResult;
import io.github.kongweiguang.ja.agent.domain.suspension.ApprovalAnswer;
import io.github.kongweiguang.ja.agent.domain.suspension.ApprovalRequest;
import io.github.kongweiguang.ja.agent.domain.suspension.ItemState;
import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionItem;
import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionState;
import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionSubmission;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies concurrent JSONL suspension submissions, duplicate operationKey idempotency, and
 * single-winner fenced run claims across virtual threads.
 *
 * @author kongweiguang
 */
class JsonlConcurrentDecisionTest {
    private static final Instant T0 = StoreContractTests.T0;

    /** Sixteen virtual threads race on one item, 100 idempotent retries replay cleanly, and one claim wins. */
    @Test
    void concurrentSubmissionsAndClaimsHaveSingleWinnerAndIdempotentDuplicates(@TempDir Path directory)
            throws Exception {
        Path root = directory.resolve("store");
        JsonlSessionStore store = new JsonlSessionStore(root);
        SessionKey key = new SessionKey("tenant-a", "user-a", "concurrent-session");
        RunKey runKey = RunKey.of(key, "run-concurrent");
        store.create(key, "concurrent", Map.of());

        ExecutionFence initialFence = StoreContractTests.fence("owner-0", 1L, T0.plusSeconds(60));
        SessionEntry u1 = StoreContractTests.userEntry("u1", key, null, 1L, "hello", T0);
        StoredRun initialRun = new StoredRun(
                runKey, RunState.RUNNING, ExecutionPhase.PREPARE_TURN, 0L, initialFence, "u1", null,
                StoreContractTests.profileSnapshot(key), RunAccounting.ZERO, null, null, null, null, 0,
                null, null, null, T0, T0, null);
        CommitResult started = store.start(new StartRunCommand(
                key, 0L, null, EntryBatch.single(u1), initialRun,
                StoreContractTests.checkpoint(runKey, 0L, ExecutionPhase.PREPARE_TURN, "u1", null),
                "op-conc", "fp-conc", initialFence, List.of(StoreContractTests.milestone("run_started", "u1"))));

        String batchId = "batch-concurrent";
        ToolIntent i0 = StoreContractTests.preparedIntent(runKey, batchId, 0, "tc-0", "approve_a", "ek-conc-0");
        ToolIntent i1 = StoreContractTests.preparedIntent(runKey, batchId, 1, "tc-1", "approve_b", "ek-conc-1");
        SuspensionBatch batch = new SuspensionBatch(
                batchId,
                runKey,
                0L,
                SuspensionState.OPEN,
                List.of(
                        new SuspensionItem(
                                "item-0", 0, i0.intentId(),
                                new ApprovalRequest("tc-0", "approve_a", JsonObject.builder().build(), "first"),
                                T0.plusSeconds(3600), ItemState.PENDING, null, null, null, null),
                        new SuspensionItem(
                                "item-1", 1, i1.intentId(),
                                new ApprovalRequest("tc-1", "approve_b", JsonObject.builder().build(), "second"),
                                T0.plusSeconds(3600), ItemState.PENDING, null, null, null, null)),
                T0.plusSeconds(1),
                null);
        store.commit(new RunCommit.OpenSuspension(
                runKey, started.run().revision(), "u1", initialFence, EntryBatch.of(List.of()),
                List.of(i0, i1), batch,
                StoreContractTests.checkpoint(runKey, 1L, ExecutionPhase.PREPARE_TOOLS, "u1", batchId),
                List.of(StoreContractTests.milestone("suspension_opened", null))));

        int decisionThreads = 16;
        CountDownLatch decisionReady = new CountDownLatch(decisionThreads);
        CountDownLatch decisionStart = new CountDownLatch(1);

        List<SuspensionSubmitResult> results = new ArrayList<>();
        List<Throwable> conflicts = new ArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Object>> futures = new ArrayList<>();
            for (int index = 0; index < decisionThreads; index++) {
                int idx = index;
                futures.add(pool.submit(() -> {
                    decisionReady.countDown();
                    await(decisionStart);
                    SuspensionSubmission candidate = new SuspensionSubmission(
                            "item-0", 0L, "op-race-" + idx, "user-" + idx, new ApprovalAnswer(true, "ok-" + idx));
                    try {
                        return store.submit(runKey, batchId, candidate, T0.plusSeconds(10));
                    } catch (JaException conflict) {
                        return conflict;
                    }
                }));
            }
            assertTrue(decisionReady.await(10, TimeUnit.SECONDS));
            decisionStart.countDown();
            for (Future<Object> future : futures) {
                Object outcome = future.get(20, TimeUnit.SECONDS);
                if (outcome instanceof SuspensionSubmitResult submitResult) {
                    results.add(submitResult);
                } else {
                    conflicts.add((Throwable) outcome);
                }
            }

            assertEquals(1, results.size());
            assertEquals(decisionThreads - 1, conflicts.size());
            SuspensionSubmitResult winner = results.getFirst();
            assertFalse(winner.idempotentReplay());
            assertFalse(winner.becameReady());
            assertEquals(1L, winner.batch().revision());

            SuspensionSubmission replaySubmission = new SuspensionSubmission(
                    winner.item().itemId(),
                    0L,
                    winner.item().operationKey(),
                    winner.item().actor(),
                    winner.item().answer());
            List<Future<SuspensionSubmitResult>> duplicateFutures = new ArrayList<>();
            for (int index = 0; index < 100; index++) {
                int duplicateIndex = index;
                duplicateFutures.add(pool.submit(() -> store.submit(
                        runKey, batchId, replaySubmission, T0.plusSeconds(100L + duplicateIndex))));
            }
            for (Future<SuspensionSubmitResult> future : duplicateFutures) {
                SuspensionSubmitResult replay = future.get(20, TimeUnit.SECONDS);
                assertTrue(replay.idempotentReplay());
                assertFalse(replay.becameReady());
                assertEquals(1L, replay.batch().revision());
            }

            SuspensionSubmitResult readyResult = store.submit(
                    runKey,
                    batchId,
                    new SuspensionSubmission("item-1", 1L, "op-second-item", "user-second", new ApprovalAnswer(false, "no")),
                    T0.plusSeconds(20));
            assertFalse(readyResult.idempotentReplay());
            assertTrue(readyResult.becameReady());
            assertEquals(2L, readyResult.batch().revision());
            assertEquals(SuspensionState.READY, readyResult.batch().state());

            int claimThreads = 16;
            CountDownLatch claimReady = new CountDownLatch(claimThreads);
            CountDownLatch claimStart = new CountDownLatch(1);
            List<Future<Optional<ExecutionFence>>> claimFutures = new ArrayList<>();
            for (int index = 0; index < claimThreads; index++) {
                String ownerId = "worker-" + index;
                claimFutures.add(pool.submit(() -> {
                    claimReady.countDown();
                    await(claimStart);
                    return store.claim(runKey, ownerId, T0.plusSeconds(30), T0.plusSeconds(120));
                }));
            }
            assertTrue(claimReady.await(10, TimeUnit.SECONDS));
            claimStart.countDown();
            List<ExecutionFence> winners = new ArrayList<>();
            for (Future<Optional<ExecutionFence>> future : claimFutures) {
                future.get(20, TimeUnit.SECONDS).ifPresent(winners::add);
            }
            assertEquals(1, winners.size());
            ExecutionFence winningFence = winners.getFirst();
            assertEquals(2L, winningFence.generation());
        }

        // Verify durable reload keeps the winning submission, READY batch state, and claimed owner.
        JsonlSessionStore reopened = new JsonlSessionStore(root);
        SuspensionBatch storedBatch = reopened.findBatch(runKey, batchId).orElseThrow();
        assertEquals(SuspensionState.READY, storedBatch.state());
        assertEquals(2L, storedBatch.revision());
        assertEquals(ItemState.ANSWERED, storedBatch.items().get(0).state());
        assertEquals(ItemState.DENIED, storedBatch.items().get(1).state());
        assertEquals(RunState.RUNNING, reopened.findRun(runKey).orElseThrow().state());
        assertEquals(2L, reopened.findRun(runKey).orElseThrow().fence().generation());
    }

    /** Waits for a latch while preserving thread interruption. */
    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted", error);
        }
    }
}
