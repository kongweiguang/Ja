/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.store.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.EntryBatch;
import io.github.kongweiguang.ja.agent.domain.session.RunOwnership;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionStore;
import io.github.kongweiguang.ja.agent.domain.session.StoredRun;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

/**
 * Dual-instance JDBC regression tests for P1-04: a long-running post-tool model turn whose
 * execution lease is continuously renewed via {@link SessionStore#renewRunExecutionLease} CANNOT
 * be taken over by a second runtime's {@code claimPostToolRecovery}.
 *
 * @author kongweiguang
 */
class JdbcRunSegmentLeaseHeartbeatRegressionTest {
    private static final Instant NOW = Instant.parse("2026-11-01T18:00:00Z");

    /**
     * Dual-instance JDBC: a continuously-renewed run execution lease prevents post-tool recovery
     * takeover by a second runtime sharing the same database.
     */
    @Test
    void dualInstanceRenewedRunLeasePreventsPostToolRecoveryTakeover() {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource("");
        JdbcSessionSchema.install(dataSource);
        SessionStore storeA = new JdbcSessionStore(dataSource);
        SessionStore storeB = new JdbcSessionStore(dataSource);
        SessionKey key = new SessionKey("tenant-a", "user-a", "lease-heartbeat-jdbc");

        Instant now = NOW;
        String runId = "run-" + key.sessionId();
        String ownerId = "owner-runtime-a";

        // StoreA creates a session and starts a RUNNING run with an execution lease.
        storeA.createSession(key, "session", Map.of());
        SessionEntry firstEntry = JdbcTestSupport.entry(key.sessionId(), "entry-1", null, 1);
        StoredRun initialRun = new StoredRun(
                key, runId, RunState.RUNNING, 0L, firstEntry.id(), null, 0,
                Usage.ZERO, Duration.ZERO,
                null, null, null, null, 0, null, null, now, now, null);
        var startResult = storeA.startRunOwned(
                key, 0L, null, EntryBatch.of(List.of(firstEntry)), initialRun, "op-" + runId,
                ownerId, now.plus(Duration.ofMinutes(5)));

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

        // Verify the lease was persisted and visible to storeB.
        StoredRun stored = storeB.findRun(key, runId).orElseThrow();
        assertEquals(renewedLease, stored.executionLeaseExpiresAt());

        // StoreB attempts post-tool recovery takeover: must fail because the lease has been
        // continuously renewed past the evaluation time.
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
     * Dual-instance JDBC: renewRunExecutionLease rejects stale generation and wrong owner.
     */
    @Test
    void dualInstanceRenewRunLeaseRejectsStaleFencing() {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource("");
        JdbcSessionSchema.install(dataSource);
        SessionStore storeA = new JdbcSessionStore(dataSource);
        SessionStore storeB = new JdbcSessionStore(dataSource);
        SessionKey key = new SessionKey("tenant-a", "user-a", "lease-fencing-jdbc");
        Instant now = NOW;
        String runId = "run-" + key.sessionId();
        String ownerId = "owner-runtime-a";

        storeA.createSession(key, "session", Map.of());
        SessionEntry firstEntry = JdbcTestSupport.entry(key.sessionId(), "entry-1", null, 1);
        StoredRun initialRun = new StoredRun(
                key, runId, RunState.RUNNING, 0L, firstEntry.id(), null, 0,
                Usage.ZERO, Duration.ZERO,
                null, null, null, null, 0, null, null, now, now, null);
        var startResult = storeA.startRunOwned(
                key, 0L, null, EntryBatch.of(List.of(firstEntry)), initialRun, "op-" + runId,
                ownerId, now.plus(Duration.ofMinutes(5)));
        long generation = startResult.executionOwnership().executionGeneration();

        // StoreB attempts renewal with wrong generation: must fail.
        boolean renewed = storeB.renewRunExecutionLease(
                key, runId, ownerId, generation + 99L, now.plus(Duration.ofMinutes(10)));
        assertFalse(renewed, "Stale generation must be rejected");

        // StoreB attempts renewal with wrong owner: must fail.
        renewed = storeB.renewRunExecutionLease(
                key, runId, "wrong-owner", generation, now.plus(Duration.ofMinutes(10)));
        assertFalse(renewed, "Wrong owner must be rejected");

        // StoreA renews with correct owner+generation: must succeed.
        renewed = storeA.renewRunExecutionLease(
                key, runId, ownerId, generation, now.plus(Duration.ofMinutes(10)));
        assertTrue(renewed, "Correct owner+generation must succeed");

        // Verify the renewal is visible to storeB.
        StoredRun stored = storeB.findRun(key, runId).orElseThrow();
        assertEquals(now.plus(Duration.ofMinutes(10)), stored.executionLeaseExpiresAt());
    }
}
