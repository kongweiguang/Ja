/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.infrastructure.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalDecision;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalSubmission;
import io.github.kongweiguang.ja.agent.domain.approval.SuspendedToolBatch;
import io.github.kongweiguang.ja.agent.domain.session.ApprovalClaim;
import io.github.kongweiguang.ja.agent.domain.session.DecisionWriteResult;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.StoredApprovalBatch;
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
 * Verifies concurrent JSONL approval decisions, duplicate idempotency, and single-winner claims.
 *
 * @author kongweiguang
 */
class JsonlConcurrentDecisionTest {
    private static final Instant T0 = StoreTestFixtures.T0;

    /** Sixteen virtual threads decide once, 100 duplicate submissions stay idempotent, and one claim wins. */
    @Test
    void concurrentDecisionsAndClaimsHaveSingleWinnerAndIdempotentDuplicates(@TempDir Path directory)
            throws Exception {
        JsonlSessionStore store = new JsonlSessionStore(directory.resolve("store"));
        SessionKey key = new SessionKey("tenant-a", "user-a", "concurrent-session");
        store.createSession(key, "concurrent", Map.of());
        SessionEntry userEntry = StoreTestFixtures.messageEntry("u1", key, null, 1L, "hello", T0);
        store.appendEntries(key, 0L, null, List.of(userEntry));
        String assistantId = "a1";
        SessionEntry assistantEntry = StoreTestFixtures.messageEntry(
                assistantId, key, userEntry.id(), 2L, "assistant", T0.plusSeconds(1));
        String batchId = "batch-concurrent";
        SuspendedToolBatch batch = StoreTestFixtures.suspendedBatch(
                key,
                batchId,
                assistantId,
                2L,
                assistantId,
                "run-concurrent",
                2,
                T0.plusSeconds(3600));
        store.suspendBatch(key, 1L, userEntry.id(), assistantEntry, batch);
        String firstApproval = StoreTestFixtures.approvalId(batchId, 0);
        String secondApproval = StoreTestFixtures.approvalId(batchId, 1);

        int decisionThreads = 16;
        CountDownLatch decisionReady = new CountDownLatch(decisionThreads);
        CountDownLatch decisionStart = new CountDownLatch(1);
        List<DecisionWriteResult> decisionResults = new ArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<DecisionWriteResult>> futures = new ArrayList<>();
            for (int index = 0; index < decisionThreads; index++) {
                futures.add(pool.submit(() -> {
                    decisionReady.countDown();
                    await(decisionStart);
                    return store.recordDecision(
                            key,
                            new ApprovalSubmission(
                                    firstApproval,
                                    2L,
                                    ApprovalDecision.APPROVE,
                                    "ok"),
                            "user-winner",
                            T0.plusSeconds(10));
                }));
            }
            assertTrue(decisionReady.await(10, TimeUnit.SECONDS));
            decisionStart.countDown();
            for (Future<DecisionWriteResult> future : futures) {
                decisionResults.add(future.get(20, TimeUnit.SECONDS));
            }

            long newWrites = decisionResults.stream().filter(result -> !result.duplicate()).count();
            long duplicates = decisionResults.stream().filter(DecisionWriteResult::duplicate).count();
            assertEquals(1L, newWrites);
            assertEquals(decisionThreads - 1L, duplicates);

            StoredApprovalBatch afterDecision = store.findBatch(key, batchId).orElseThrow();
            assertEquals(ApprovalBatchStatus.WAITING, afterDecision.state());
            assertEquals(1L, afterDecision.batchVersion());
            assertEquals("ok", afterDecision.approvals().getFirst().resolution().reason());
            assertEquals(
                    T0.plusSeconds(10),
                    afterDecision.approvals().getFirst().resolution().decidedAt());
            assertEquals("user-winner", afterDecision.approvals().getFirst().resolution().decidedBy());

            List<Future<DecisionWriteResult>> duplicateFutures = new ArrayList<>();
            for (int index = 0; index < 100; index++) {
                int duplicateIndex = index;
                duplicateFutures.add(pool.submit(() -> store.recordDecision(
                        key,
                        new ApprovalSubmission(
                                firstApproval,
                                2L,
                                ApprovalDecision.APPROVE,
                                "duplicate-" + duplicateIndex),
                        "duplicate-user-" + duplicateIndex,
                        T0.plusSeconds(100L + duplicateIndex))));
            }
            for (Future<DecisionWriteResult> future : duplicateFutures) {
                DecisionWriteResult result = future.get(20, TimeUnit.SECONDS);
                assertTrue(result.duplicate());
                assertFalse(result.ready());
                assertEquals(1L, result.batch().batchVersion());
            }

            StoredApprovalBatch afterDuplicates = store.findBatch(key, batchId).orElseThrow();
            assertEquals(1L, afterDuplicates.batchVersion());
            assertEquals("ok", afterDuplicates.approvals().getFirst().resolution().reason());
            assertEquals(
                    "user-winner",
                    afterDuplicates.approvals().getFirst().resolution().decidedBy());
            assertEquals(
                    T0.plusSeconds(10),
                    afterDuplicates.approvals().getFirst().resolution().decidedAt());

            DecisionWriteResult readyDecision = store.recordDecision(
                    key,
                    new ApprovalSubmission(
                            secondApproval, 2L, ApprovalDecision.DENY, "not allowed"),
                    "user-second",
                    T0.plusSeconds(20));
            assertFalse(readyDecision.duplicate());
            assertTrue(readyDecision.ready());
            assertEquals(2L, readyDecision.batch().batchVersion());

            int claimThreads = 16;
            CountDownLatch claimReadyLatch = new CountDownLatch(claimThreads);
            CountDownLatch claimStart = new CountDownLatch(1);
            List<Future<Optional<ApprovalClaim>>> claimFutures = new ArrayList<>();
            for (int index = 0; index < claimThreads; index++) {
                String claimId = "claim-" + index;
                claimFutures.add(pool.submit(() -> {
                    claimReadyLatch.countDown();
                    await(claimStart);
                    return store.claimReadyBatch(
                            key, batchId, 2L, claimId, T0.plusSeconds(30));
                }));
            }
            assertTrue(claimReadyLatch.await(10, TimeUnit.SECONDS));
            claimStart.countDown();
            List<ApprovalClaim> winners = new ArrayList<>();
            for (Future<Optional<ApprovalClaim>> future : claimFutures) {
                future.get(20, TimeUnit.SECONDS).ifPresent(winners::add);
            }
            assertEquals(1, winners.size());
            ApprovalClaim claim = winners.getFirst();
            assertEquals(batchId, claim.batchId());
            assertEquals(3L, claim.batchVersion());
            assertEquals(2, claim.resolutions().size());
            assertEquals(ApprovalDecision.APPROVE, claim.resolutions().get(0).decision());
            assertEquals(ApprovalDecision.DENY, claim.resolutions().get(1).decision());
            assertEquals(batch, claim.batch());
        }

        JsonlSessionStore reopened = new JsonlSessionStore(directory.resolve("store"));
        StoredApprovalBatch stored = reopened.findBatch(key, batchId).orElseThrow();
        assertEquals(ApprovalBatchStatus.EXECUTING, stored.state());
        assertEquals(3L, stored.batchVersion());
        assertEquals(batch, stored.batch());
        assertEquals(2, stored.approvals().size());
        assertEquals("ok", stored.approvals().getFirst().resolution().reason());
        assertEquals("user-winner", stored.approvals().getFirst().resolution().decidedBy());
    }

    /** Waits for a latch and preserves interruption. */
    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted", error);
        }
    }
}
