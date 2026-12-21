/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.store.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalDecision;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalSubmission;
import io.github.kongweiguang.ja.agent.domain.session.ApprovalClaim;
import io.github.kongweiguang.ja.agent.domain.session.DecisionWriteResult;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.StoredApprovalBatch;
import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Verifies concurrent approval decision CAS and single-winner batch claims without deadlocks.
 *
 * @author kongweiguang
 */
class JdbcApprovalConcurrencyTest {
    private static final int DECISION_WRITERS = 100;
    private static final int CLAIM_WRITERS = 32;

    /** 100 competing decisions produce one write while 32 concurrent claims produce one owner. */
    @ParameterizedTest
    @ValueSource(strings = {"", ";MODE=PostgreSQL"})
    void hundredConcurrentDecisionsAndThirtyTwoClaimsHaveSingleWinners(String mode)
            throws Exception {
        JdbcDataSource dataSource =
                JdbcTestSupport.dataSource(mode + ";LOCK_TIMEOUT=15000");
        JdbcSessionStore store = JdbcTestSupport.store(dataSource);
        SessionKey key = new SessionKey("tenant-a", "user-a", "concurrent");
        String batchId = "batch-concurrent";
        JdbcApprovalTestFixtures.Suspension suspension = JdbcApprovalTestFixtures.suspend(
                store,
                key,
                batchId,
                "run-concurrent",
                1,
                JdbcApprovalTestFixtures.T0.plusSeconds(3600));
        String approvalId = suspension.batch().approvals().getFirst().approvalId();

        ExecutorService decisions = Executors.newVirtualThreadPerTaskExecutor();
        List<String> outcomes = new ArrayList<>();
        try {
            CountDownLatch ready = new CountDownLatch(DECISION_WRITERS);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<String>> futures = new ArrayList<>();
            for (int index = 0; index < DECISION_WRITERS; index++) {
                int writer = index;
                futures.add(decisions.submit(() -> {
                    ready.countDown();
                    await(start);
                    try {
                        DecisionWriteResult result = store.recordDecision(
                                key,
                                new ApprovalSubmission(
                                        approvalId,
                                        2L,
                                        writer % 2 == 0
                                                ? ApprovalDecision.APPROVE
                                                : ApprovalDecision.DENY,
                                        "reason-" + writer),
                                "user-" + writer,
                                JdbcApprovalTestFixtures.T0.plusSeconds(10 + writer));
                        return result.duplicate() ? "duplicate" : "recorded";
                    } catch (JaException error) {
                        if (error.errorCode() == JaErrorCode.APPROVAL_CONFLICT) {
                            return "conflict";
                        }
                        throw error;
                    }
                }));
            }
            await(ready);
            start.countDown();
            for (Future<String> future : futures) {
                outcomes.add(future.get(30, TimeUnit.SECONDS));
            }
        } finally {
            decisions.shutdownNow();
            assertTrue(decisions.awaitTermination(10, TimeUnit.SECONDS));
        }

        long recorded = outcomes.stream().filter("recorded"::equals).count();
        long duplicate = outcomes.stream().filter("duplicate"::equals).count();
        long conflict = outcomes.stream().filter("conflict"::equals).count();
        assertEquals(1L, recorded, "exactly one decision must be recorded");
        assertEquals(DECISION_WRITERS, duplicate + conflict + recorded);
        assertEquals(DECISION_WRITERS, outcomes.size());

        StoredApprovalBatch ready = store.findBatch(key, batchId).orElseThrow();
        assertEquals(ApprovalBatchStatus.READY, ready.state());
        assertEquals(1L, ready.batchVersion());
        long readyVersion = ready.batchVersion();

        ExecutorService claims = Executors.newVirtualThreadPerTaskExecutor();
        List<ApprovalClaim> winners = new ArrayList<>();
        try {
            CountDownLatch readyLatch = new CountDownLatch(CLAIM_WRITERS);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Optional<ApprovalClaim>>> futures = new ArrayList<>();
            for (int index = 0; index < CLAIM_WRITERS; index++) {
                String claimId = "claim-" + index;
                futures.add(claims.submit(() -> {
                    readyLatch.countDown();
                    await(start);
                    return store.claimReadyBatch(
                            key,
                            batchId,
                            readyVersion,
                            claimId,
                            JdbcApprovalTestFixtures.T0.plusSeconds(30));
                }));
            }
            await(readyLatch);
            start.countDown();
            for (Future<Optional<ApprovalClaim>> future : futures) {
                future.get(30, TimeUnit.SECONDS).ifPresent(winners::add);
            }
        } finally {
            claims.shutdownNow();
            assertTrue(claims.awaitTermination(10, TimeUnit.SECONDS));
        }

        assertEquals(1, winners.size(), "exactly one claim must win");
        ApprovalClaim claim = winners.getFirst();
        assertNotNull(claim.claimId());
        assertEquals(2L, claim.batchVersion());
        StoredApprovalBatch executing = store.findBatch(key, batchId).orElseThrow();
        assertEquals(ApprovalBatchStatus.EXECUTING, executing.state());
        assertEquals(2L, executing.batchVersion());
        assertEquals(claim.claimId(), executing.claimId());
        assertTrue(store.findOpenBatch(key).isPresent());

        ApprovalStatus targetStatus = executing.approvals().getFirst().status();
        ApprovalDecision sameDecision = targetStatus == ApprovalStatus.APPROVED
                ? ApprovalDecision.APPROVE
                : ApprovalDecision.DENY;
        DecisionWriteResult duplicateAfterClaim = store.recordDecision(
                key,
                new ApprovalSubmission(approvalId, 2L, sameDecision, "late duplicate"),
                "user-late",
                JdbcApprovalTestFixtures.T0.plusSeconds(40));
        assertTrue(duplicateAfterClaim.duplicate());
        assertFalse(duplicateAfterClaim.ready());

        ApprovalDecision conflictingDecision = sameDecision == ApprovalDecision.APPROVE
                ? ApprovalDecision.DENY
                : ApprovalDecision.APPROVE;
        JaException lateConflict = assertThrows(
                JaException.class,
                () -> store.recordDecision(
                        key,
                        new ApprovalSubmission(approvalId, 2L, conflictingDecision, "late conflict"),
                        "user-late",
                        JdbcApprovalTestFixtures.T0.plusSeconds(41)));
        assertEquals(JaErrorCode.APPROVAL_CONFLICT, lateConflict.errorCode());
    }

    /** Waits for a coordination latch while preserving interruption as test failure. */
    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(15, TimeUnit.SECONDS)) {
                throw new AssertionError("Timed out waiting for concurrent writers");
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted while coordinating concurrent writers", error);
        }
    }

}
