/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.infrastructure.store;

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
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression tests for {@link SessionStore#markExpiredBatchOutcomeUnknown} proving the atomic
 * expired-claim transition: a renewed lease returns {@code false} and stays {@code EXECUTING},
 * while a genuinely expired lease atomically transitions to {@code OUTCOME_UNKNOWN}.
 *
 * @author kongweiguang
 */
class MarkExpiredBatchOutcomeUnknownRegressionTest {
    private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

    /** InMemory: renewed lease past now returns false and batch stays EXECUTING. */
    @Test
    void inMemoryRenewedLeaseReturnsFalseAndStaysExecuting() {
        runRenewedScenario(new InMemorySessionStore(), "mem-renewed");
    }

    /** InMemory: actually expired lease atomically transitions to OUTCOME_UNKNOWN. */
    @Test
    void inMemoryExpiredLeaseTransitionsToOutcomeUnknown() {
        runExpiredScenario(new InMemorySessionStore(), "mem-expired");
    }

    /** JSONL: renewed lease past now returns false and batch stays EXECUTING. */
    @Test
    void jsonlRenewedLeaseReturnsFalseAndStaysExecuting(@TempDir Path directory) {
        runRenewedScenario(
                new JsonlSessionStore(directory.resolve("jsonl-renewed")), "jsonl-renewed");
    }

    /** JSONL: actually expired lease atomically transitions to OUTCOME_UNKNOWN. */
    @Test
    void jsonlExpiredLeaseTransitionsToOutcomeUnknown(@TempDir Path directory) {
        runExpiredScenario(
                new JsonlSessionStore(directory.resolve("jsonl-expired")), "jsonl-expired");
    }

    /**
     * Shared scenario: claim a batch, renew its lease past now, then verify that
     * markExpiredBatchOutcomeUnknown returns false and the batch stays EXECUTING.
     */
    private static void runRenewedScenario(SessionStore store, String sessionId) {
        SessionKey key = new SessionKey("tenant-a", "user-a", sessionId);
        Instant now = T0.plusSeconds(100);
        ApprovalClaim claim = setupExecutingBatch(store, key, now);

        // Renew the lease past now (simulating a live owner's heartbeat).
        Instant renewedLease = now.plusSeconds(300);
        store.renewBatchClaimLease(key, claim.batchId(), claim.claimId(), renewedLease);

        // Attempt the atomic expired-claim transition: must return false, batch stays EXECUTING.
        boolean transitioned = store.markExpiredBatchOutcomeUnknown(
                key, claim.batchId(), claim.claimId(), 0L, now);

        assertFalse(transitioned, "Renewed lease must prevent OUTCOME_UNKNOWN transition");
        StoredApprovalBatch stored = store.findBatch(key, claim.batchId()).orElseThrow();
        assertEquals(ApprovalBatchStatus.EXECUTING, stored.state());
        assertEquals(claim.claimId(), stored.claimId());
    }

    /**
     * Shared scenario: claim a batch with an already-expired lease, then verify that
     * markExpiredBatchOutcomeUnknown atomically transitions to OUTCOME_UNKNOWN.
     */
    private static void runExpiredScenario(SessionStore store, String sessionId) {
        SessionKey key = new SessionKey("tenant-a", "user-a", sessionId);
        Instant claimTime = T0;
        Instant now = T0.plusSeconds(100);
        ApprovalClaim claim = setupExecutingBatch(store, key, claimTime);

        // Set the lease to a time already past now (simulating an expired lease).
        Instant expiredLease = T0.plusSeconds(50);
        store.renewBatchClaimLease(key, claim.batchId(), claim.claimId(), expiredLease);

        // Attempt the atomic expired-claim transition: must return true, batch becomes OUTCOME_UNKNOWN.
        boolean transitioned = store.markExpiredBatchOutcomeUnknown(
                key, claim.batchId(), claim.claimId(), 0L, now);

        assertTrue(transitioned, "Expired lease must transition to OUTCOME_UNKNOWN");
        StoredApprovalBatch stored = store.findBatch(key, claim.batchId()).orElseThrow();
        assertEquals(ApprovalBatchStatus.OUTCOME_UNKNOWN, stored.state());
        assertEquals(claim.claimId(), stored.claimId());
    }

    /** Creates a session, suspends a batch, approves it, and claims it for execution. */
    private static ApprovalClaim setupExecutingBatch(
            SessionStore store, SessionKey key, Instant now) {
        store.createSession(key, "session", Map.of());
        String batchId = "batch-" + key.sessionId();
        String runId = "run-" + key.sessionId();

        // Append a user entry.
        SessionEntry userEntry = SessionEntry.message(
                "user-" + key.sessionId(),
                key.sessionId(),
                null,
                1,
                new UserMessage(List.of(TextContent.of("hello")), now),
                now);
        store.appendEntries(key, 0L, null, List.of(userEntry));

        // Suspend a batch with one approval.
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

        // Approve the batch.
        String approvalId = batchId + "-approval-1";
        DecisionWriteResult decision = store.recordDecision(
                key,
                new ApprovalSubmission(approvalId, 2L, ApprovalDecision.APPROVE, "ok"),
                "alice",
                now);

        // Claim the ready batch.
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
