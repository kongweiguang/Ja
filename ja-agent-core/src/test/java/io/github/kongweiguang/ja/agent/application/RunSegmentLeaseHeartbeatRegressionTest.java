/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalDecision;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalPolicy;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalSubmission;
import io.github.kongweiguang.ja.agent.domain.approval.DefaultApprovalArgumentProjector;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.ApprovalClaim;
import io.github.kongweiguang.ja.agent.domain.session.DecisionWriteResult;
import io.github.kongweiguang.ja.agent.domain.session.RunOwnership;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionStore;
import io.github.kongweiguang.ja.agent.domain.session.StoredApprovalBatch;
import io.github.kongweiguang.ja.agent.domain.session.StoredRun;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.domain.tool.Tools;
import io.github.kongweiguang.ja.agent.infrastructure.store.JsonlSessionStore;
import io.github.kongweiguang.ja.agent.support.AgentTestSupport;
import io.github.kongweiguang.ja.agent.support.ScriptedMockProvider;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Dual-instance regression tests for P1-04: a long-running post-tool model turn whose execution
 * lease is continuously renewed via {@link SessionStore#renewRunExecutionLease} CANNOT be taken
 * over by a second runtime's {@code claimPostToolRecovery}.
 *
 * @author kongweiguang
 */
class RunSegmentLeaseHeartbeatRegressionTest {
    private static final Instant NOW = Instant.parse("2026-11-01T18:00:00Z");

    /**
     * JSONL dual-instance: a continuously-renewed run execution lease prevents post-tool recovery
     * takeover by a second runtime.
     */
    @Test
    void jsonlRenewedRunLeasePreventsPostToolRecoveryTakeover(@TempDir Path directory)
            throws Exception {
        Path root = directory.resolve("store");
        SessionKey key = SessionKey.of("lease-heartbeat-jsonl");
        SessionStore storeA = new JsonlSessionStore(root);
        SessionStore storeB = new JsonlSessionStore(root);

        runLeaseHeartbeatScenario(storeA, storeB, key);
    }

    /**
     * Shared scenario: start a run with an execution lease, continuously renew it past the
     * evaluation time, then verify that claimPostToolRecovery from a second store returns false.
     */
    private static void runLeaseHeartbeatScenario(
            SessionStore storeA, SessionStore storeB, SessionKey key) {
        Instant now = NOW;
        String runId = "run-" + key.sessionId();
        String ownerId = "owner-runtime-a";

        // Create a session and start a RUNNING run with an execution lease.
        storeA.createSession(key, "session", java.util.Map.of());
        var initialBatch = io.github.kongweiguang.ja.agent.domain.session.EntryBatch.of(
                java.util.List.of());
        StoredRun initialRun = new StoredRun(
                key,
                runId,
                RunState.RUNNING,
                0L,
                null,
                null,
                0,
                io.github.kongweiguang.ja.ai.domain.model.Usage.ZERO,
                Duration.ZERO,
                null,
                null,
                null,
                null,
                0,
                null,
                null,
                now,
                now,
                null);
        var startResult = storeA.startRunOwned(
                key,
                0L,
                null,
                initialBatch,
                initialRun,
                "op-" + runId,
                ownerId,
                now.plus(Duration.ofMinutes(5)));

        assertFalse(startResult.existingOperation());
        RunOwnership ownership = startResult.executionOwnership();
        assertEquals(ownerId, ownership.executionOwner());
        long generation = ownership.executionGeneration();

        // Simulate a long-running post-tool model turn: continuously renew the lease past now.
        Instant evaluationTime = now.plus(Duration.ofMinutes(10));
        Instant renewedLease = evaluationTime.plus(Duration.ofMinutes(5));
        boolean renewed = storeA.renewRunExecutionLease(
                key, runId, ownerId, generation, renewedLease);
        assertTrue(renewed, "Lease renewal must succeed under matching owner+generation");

        // Verify the lease was persisted.
        StoredRun stored = storeA.findRun(key, runId).orElseThrow();
        assertEquals(renewedLease, stored.executionLeaseExpiresAt());

        // Second runtime attempts post-tool recovery takeover: must fail because the lease
        // has been continuously renewed past the evaluation time.
        boolean claimed = storeB.claimPostToolRecovery(
                key, runId, "owner-runtime-b", evaluationTime,
                evaluationTime.plus(Duration.ofMinutes(5)));

        assertFalse(claimed,
                "Continuously-renewed lease must prevent post-tool recovery takeover");

        // Verify the run is still owned by the original owner.
        StoredRun afterAttempt = storeB.findRun(key, runId).orElseThrow();
        assertEquals(ownerId, afterAttempt.executionOwner());
        assertEquals(generation, afterAttempt.executionGeneration());
    }

    /**
     * JSONL dual-instance: renewRunExecutionLease rejects stale generation fencing.
     */
    @Test
    void jsonlRenewRunLeaseRejectsStaleGeneration(@TempDir Path directory) {
        Path root = directory.resolve("store");
        SessionKey key = SessionKey.of("lease-fencing-jsonl");
        SessionStore store = new JsonlSessionStore(root);
        Instant now = NOW;
        String runId = "run-" + key.sessionId();
        String ownerId = "owner-runtime-a";

        store.createSession(key, "session", java.util.Map.of());
        var initialBatch = io.github.kongweiguang.ja.agent.domain.session.EntryBatch.of(
                java.util.List.of());
        StoredRun initialRun = new StoredRun(
                key, runId, RunState.RUNNING, 0L, null, null, 0,
                io.github.kongweiguang.ja.ai.domain.model.Usage.ZERO, Duration.ZERO,
                null, null, null, null, 0, null, null, now, now, null);
        var startResult = store.startRunOwned(
                key, 0L, null, initialBatch, initialRun, "op-" + runId,
                ownerId, now.plus(Duration.ofMinutes(5)));
        long generation = startResult.executionOwnership().executionGeneration();

        // Renewal with wrong generation must fail.
        boolean renewed = store.renewRunExecutionLease(
                key, runId, ownerId, generation + 99L, now.plus(Duration.ofMinutes(10)));
        assertFalse(renewed, "Stale generation must be rejected");

        // Renewal with wrong owner must fail.
        renewed = store.renewRunExecutionLease(
                key, runId, "wrong-owner", generation, now.plus(Duration.ofMinutes(10)));
        assertFalse(renewed, "Wrong owner must be rejected");

        // Renewal with correct owner+generation must succeed.
        renewed = store.renewRunExecutionLease(
                key, runId, ownerId, generation, now.plus(Duration.ofMinutes(10)));
        assertTrue(renewed, "Correct owner+generation must succeed");
    }
}
