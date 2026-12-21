/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.store.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalDecision;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalRequest;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalSubmission;
import io.github.kongweiguang.ja.agent.domain.approval.FrozenCallDisposition;
import io.github.kongweiguang.ja.agent.domain.approval.FrozenToolCall;
import io.github.kongweiguang.ja.agent.domain.approval.RunContinuation;
import io.github.kongweiguang.ja.agent.domain.approval.SuspendedToolBatch;
import io.github.kongweiguang.ja.agent.domain.session.ApprovalClaim;
import io.github.kongweiguang.ja.agent.domain.session.DecisionWriteResult;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionStore;
import io.github.kongweiguang.ja.agent.domain.session.StoredApprovalBatch;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

/**
 * Dual-instance JDBC regression tests for {@link SessionStore#markExpiredBatchOutcomeUnknown}
 * proving the atomic expired-claim transition across independent store instances sharing one
 * database: a renewed lease returns {@code false} and stays {@code EXECUTING}, while a genuinely
 * expired lease atomically transitions to {@code OUTCOME_UNKNOWN}.
 *
 * @author kongweiguang
 */
class JdbcMarkExpiredBatchOutcomeUnknownRegressionTest {
    private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

    /** Dual-instance: renewed lease past now returns false and batch stays EXECUTING. */
    @Test
    void dualInstanceRenewedLeaseReturnsFalseAndStaysExecuting() {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource("");
        JdbcSessionSchema.install(dataSource);
        SessionStore storeA = new JdbcSessionStore(dataSource);
        SessionStore storeB = new JdbcSessionStore(dataSource);
        runRenewedScenario(storeA, storeB, "jdbc-renewed");
    }

    /** Dual-instance: actually expired lease atomically transitions to OUTCOME_UNKNOWN. */
    @Test
    void dualInstanceExpiredLeaseTransitionsToOutcomeUnknown() {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource("");
        JdbcSessionSchema.install(dataSource);
        SessionStore storeA = new JdbcSessionStore(dataSource);
        SessionStore storeB = new JdbcSessionStore(dataSource);
        runExpiredScenario(storeA, storeB, "jdbc-expired");
    }

    /**
     * Dual-instance scenario: storeA claims a batch and renews its lease past now; storeB
     * attempts the atomic expired-claim transition and must see false with the batch still
     * EXECUTING.
     */
    private static void runRenewedScenario(
            SessionStore storeA, SessionStore storeB, String sessionId) {
        SessionKey key = new SessionKey("tenant-a", "user-a", sessionId);
        Instant now = T0.plusSeconds(100);
        ApprovalClaim claim = setupExecutingBatch(storeA, key, now);

        // StoreA (the live owner) renews the lease past now via heartbeat.
        Instant renewedLease = now.plusSeconds(300);
        storeA.renewBatchClaimLease(key, claim.batchId(), claim.claimId(), renewedLease);

        // StoreB (a second runtime) attempts the atomic expired-claim transition.
        boolean transitioned = storeB.markExpiredBatchOutcomeUnknown(
                key, claim.batchId(), claim.claimId(), 0L, now);

        assertFalse(transitioned, "Renewed lease must prevent OUTCOME_UNKNOWN transition");
        StoredApprovalBatch stored = storeB.findBatch(key, claim.batchId()).orElseThrow();
        assertEquals(ApprovalBatchStatus.EXECUTING, stored.state());
        assertEquals(claim.claimId(), stored.claimId());
    }

    /**
     * Dual-instance scenario: storeA claims a batch with an already-expired lease; storeB
     * atomically transitions it to OUTCOME_UNKNOWN.
     */
    private static void runExpiredScenario(
            SessionStore storeA, SessionStore storeB, String sessionId) {
        SessionKey key = new SessionKey("tenant-a", "user-a", sessionId);
        Instant claimTime = T0;
        Instant now = T0.plusSeconds(100);
        ApprovalClaim claim = setupExecutingBatch(storeA, key, claimTime);

        // StoreA sets the lease to a time already past now (simulating an expired lease).
        Instant expiredLease = T0.plusSeconds(50);
        storeA.renewBatchClaimLease(key, claim.batchId(), claim.claimId(), expiredLease);

        // StoreB atomically transitions the still-expired claim to OUTCOME_UNKNOWN.
        boolean transitioned = storeB.markExpiredBatchOutcomeUnknown(
                key, claim.batchId(), claim.claimId(), 0L, now);

        assertTrue(transitioned, "Expired lease must transition to OUTCOME_UNKNOWN");
        StoredApprovalBatch stored = storeB.findBatch(key, claim.batchId()).orElseThrow();
        assertEquals(ApprovalBatchStatus.OUTCOME_UNKNOWN, stored.state());
        assertEquals(claim.claimId(), stored.claimId());
    }

    /** Creates a session, suspends a batch, approves it, and claims it for execution. */
    private static ApprovalClaim setupExecutingBatch(
            SessionStore store, SessionKey key, Instant now) {
        store.createSession(key, "session", Map.of());
        String batchId = "batch-" + key.sessionId();
        String runId = "run-" + key.sessionId();

        SessionEntry userEntry = SessionEntry.message(
                "user-" + key.sessionId(),
                key.sessionId(),
                null,
                1,
                new UserMessage(List.of(TextContent.of("hello")), now),
                now);
        store.appendEntries(key, 0L, null, List.of(userEntry));

        String assistantId = "assistant-" + key.sessionId();
        SessionEntry assistantEntry = SessionEntry.message(
                assistantId,
                key.sessionId(),
                userEntry.id(),
                2,
                new UserMessage(List.of(TextContent.of("assistant")), now),
                now);
        SuspendedToolBatch batch = suspendedBatch(key, batchId, assistantId, runId, now);
        store.suspendBatch(key, 1L, userEntry.id(), assistantEntry, batch);

        String approvalId = batchId + "-approval-1";
        DecisionWriteResult decision = store.recordDecision(
                key,
                new ApprovalSubmission(approvalId, 2L, ApprovalDecision.APPROVE, "ok"),
                "alice",
                now);

        String claimId = "claim:owner-1:" + UUID.randomUUID() + ":" + now.toEpochMilli();
        return store.claimReadyBatch(
                        key, batchId, decision.batch().batchVersion(), claimId, now)
                .orElseThrow();
    }

    /** Builds one valid frozen batch with a single approval request. */
    private static SuspendedToolBatch suspendedBatch(
            SessionKey key, String batchId, String assistantEntryId, String runId, Instant now) {
        String approvalId = batchId + "-approval-1";
        String callId = "call-" + batchId + "-1";
        JsonObject arguments = JsonObject.builder().put("orderId", "O-1").build();
        ApprovalRequest approval = new ApprovalRequest(
                approvalId,
                batchId,
                key,
                runId,
                0,
                0,
                callId,
                "refund_order",
                arguments,
                "requires approval",
                2L,
                assistantEntryId,
                now,
                now.plusSeconds(3600));
        FrozenToolCall call = new FrozenToolCall(
                0,
                ToolCall.of(callId, "refund_order", arguments),
                arguments,
                FrozenCallDisposition.REQUIRE_APPROVAL,
                approvalId,
                null,
                "tool-fp",
                "tool-rev");
        RunContinuation continuation = new RunContinuation(
                runId,
                "op-" + runId,
                "first-" + runId,
                1,
                Usage.ZERO,
                Duration.ZERO,
                "route-fp",
                ThinkingLevel.OFF,
                null,
                null,
                0,
                0,
                List.of(),
                List.of());
        return new SuspendedToolBatch(
                batchId,
                key,
                assistantEntryId,
                2L,
                assistantEntryId,
                "policy-v1",
                continuation,
                List.of(call),
                List.of(approval),
                now);
    }
}
