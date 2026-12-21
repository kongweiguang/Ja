/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.store.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalDecision;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalSubmission;
import io.github.kongweiguang.ja.agent.domain.session.ApprovalClaim;
import io.github.kongweiguang.ja.agent.domain.session.EntryBatch;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.StoredApprovalBatch;
import io.github.kongweiguang.ja.agent.domain.session.StoredAttachment;
import io.github.kongweiguang.ja.agent.domain.session.StoredRun;
import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import java.util.List;
import java.util.Map;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Verifies identical session/run/batch/approval/attachment identifiers stay tenant-isolated.
 *
 * @author kongweiguang
 */
class JdbcApprovalTenantIsolationTest {
    /** Two tenants reuse every identifier while decisions, claims, and deletes stay independent. */
    @ParameterizedTest
    @ValueSource(strings = {"", ";MODE=PostgreSQL"})
    void identicalApprovalAndAttachmentIdsAcrossTenantsRemainIsolated(String mode)
            throws Exception {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource(mode);
        JdbcSessionStore store = JdbcTestSupport.store(dataSource);
        SessionKey tenantA = new SessionKey("tenant-a", "user-shared", "shared-session");
        SessionKey tenantB = new SessionKey("tenant-b", "user-shared", "shared-session");
        String sessionId = "shared-session";
        String attachmentId = "attachment-shared";
        String batchId = "batch-shared";
        String runId = "run-shared";
        String approvalId = batchId + "-approval-1";
        byte[] bytesA = JdbcApprovalTestFixtures.bytes(70_000, 1);
        byte[] bytesB = JdbcApprovalTestFixtures.bytes(70_000, 2);
        StoredAttachment attachmentA =
                JdbcApprovalTestFixtures.imageAttachment(attachmentId, bytesA);
        StoredAttachment attachmentB =
                JdbcApprovalTestFixtures.imageAttachment(attachmentId, bytesB);

        store.createSession(tenantA, "A", Map.of("owner", "tenant-a"));
        store.createSession(tenantB, "B", Map.of("owner", "tenant-b"));
        SessionEntry entryA = JdbcApprovalTestFixtures.messageEntry(
                "entry-1", tenantA, null, 1, "secret-a", JdbcApprovalTestFixtures.T0);
        SessionEntry entryB = JdbcApprovalTestFixtures.messageEntry(
                "entry-1", tenantB, null, 1, "secret-b", JdbcApprovalTestFixtures.T0);
        store.appendBatch(
                tenantA, 0L, null, new EntryBatch(List.of(entryA), List.of(attachmentA)));
        store.appendBatch(
                tenantB, 0L, null, new EntryBatch(List.of(entryB), List.of(attachmentB)));

        assertArrayEquals(bytesA, store.findAttachment(tenantA, attachmentId).orElseThrow().content());
        assertArrayEquals(bytesB, store.findAttachment(tenantB, attachmentId).orElseThrow().content());

        SessionEntry assistantA = JdbcApprovalTestFixtures.messageEntry(
                "assistant-1", tenantA, "entry-1", 2, "assistant-a", JdbcApprovalTestFixtures.T0);
        SessionEntry assistantB = JdbcApprovalTestFixtures.messageEntry(
                "assistant-1", tenantB, "entry-1", 2, "assistant-b", JdbcApprovalTestFixtures.T0);
        var batchA = JdbcApprovalTestFixtures.suspendedBatch(
                tenantA,
                batchId,
                "assistant-1",
                runId,
                "entry-1",
                2L,
                "assistant-1",
                1,
                JdbcApprovalTestFixtures.T0,
                JdbcApprovalTestFixtures.T0.plusSeconds(3600),
                "tenant-a approval");
        var batchB = JdbcApprovalTestFixtures.suspendedBatch(
                tenantB,
                batchId,
                "assistant-1",
                runId,
                "entry-1",
                2L,
                "assistant-1",
                1,
                JdbcApprovalTestFixtures.T0,
                JdbcApprovalTestFixtures.T0.plusSeconds(3600),
                "tenant-b approval");
        store.suspendBatch(tenantA, 1L, "entry-1", assistantA, batchA);
        store.suspendBatch(tenantB, 1L, "entry-1", assistantB, batchB);

        StoredRun runA = store.findRun(tenantA, runId).orElseThrow();
        StoredRun runB = store.findRun(tenantB, runId).orElseThrow();
        assertEquals(tenantA, runA.sessionKey());
        assertEquals(tenantB, runB.sessionKey());
        assertEquals(ApprovalBatchStatus.WAITING, store.findOpenBatch(tenantA).orElseThrow().state());
        assertEquals(ApprovalBatchStatus.WAITING, store.findOpenBatch(tenantB).orElseThrow().state());
        assertEquals(
                "tenant-a approval",
                store.findBatch(tenantA, batchId)
                        .orElseThrow()
                        .approvals()
                        .getFirst()
                        .request()
                        .reason());
        assertEquals(
                "tenant-b approval",
                store.findBatch(tenantB, batchId)
                        .orElseThrow()
                        .approvals()
                        .getFirst()
                        .request()
                        .reason());

        store.recordDecision(
                tenantA,
                new ApprovalSubmission(approvalId, 2L, ApprovalDecision.APPROVE, "a-ok"),
                "user-a",
                JdbcApprovalTestFixtures.T0.plusSeconds(10));
        StoredApprovalBatch readyA = store.findBatch(tenantA, batchId).orElseThrow();
        StoredApprovalBatch waitingB = store.findBatch(tenantB, batchId).orElseThrow();
        assertEquals(ApprovalBatchStatus.READY, readyA.state());
        assertEquals(1L, readyA.batchVersion());
        assertEquals(ApprovalBatchStatus.WAITING, waitingB.state());
        assertEquals(0L, waitingB.batchVersion());

        ApprovalClaim claimA = store.claimReadyBatch(
                        tenantA,
                        batchId,
                        readyA.batchVersion(),
                        "claim-a",
                        JdbcApprovalTestFixtures.T0.plusSeconds(20))
                .orElseThrow();
        assertTrue(store.claimReadyBatch(
                        tenantB,
                        batchId,
                        0L,
                        "claim-b-early",
                        JdbcApprovalTestFixtures.T0.plusSeconds(21))
                .isEmpty());
        assertTrue(store.claimReadyBatch(
                        tenantB,
                        batchId,
                        readyA.batchVersion(),
                        "claim-b-stale",
                        JdbcApprovalTestFixtures.T0.plusSeconds(22))
                .isEmpty());
        assertEquals(ApprovalBatchStatus.WAITING, store.findBatch(tenantB, batchId).orElseThrow().state());

        store.recordDecision(
                tenantB,
                new ApprovalSubmission(approvalId, 2L, ApprovalDecision.APPROVE, "b-ok"),
                "user-b",
                JdbcApprovalTestFixtures.T0.plusSeconds(11));
        StoredApprovalBatch readyB = store.findBatch(tenantB, batchId).orElseThrow();
        assertEquals(ApprovalBatchStatus.READY, readyB.state());
        assertEquals(1L, readyB.batchVersion());
        ApprovalClaim claimB = store.claimReadyBatch(
                        tenantB,
                        batchId,
                        readyB.batchVersion(),
                        "claim-b",
                        JdbcApprovalTestFixtures.T0.plusSeconds(23))
                .orElseThrow();
        assertFalse(claimA.claimId().equals(claimB.claimId()));

        SessionEntry toolA = JdbcApprovalTestFixtures.toolResultEntry(
                "tool-1",
                tenantA,
                "assistant-1",
                3,
                "call-batch-shared-0",
                "refund_order",
                false,
                JdbcApprovalTestFixtures.T0.plusSeconds(30));
        store.completeBatch(tenantA, claimA, List.of(toolA));
        assertEquals(ApprovalBatchStatus.COMPLETED, store.findBatch(tenantA, batchId).orElseThrow().state());
        assertEquals(ApprovalBatchStatus.EXECUTING, store.findBatch(tenantB, batchId).orElseThrow().state());
        assertEquals(2L, store.findSession(tenantB).orElseThrow().version());

        JaException blockedDelete = assertThrows(
                JaException.class, () -> store.deleteSession(tenantB));
        assertEquals(JaErrorCode.APPROVAL_CONFLICT, blockedDelete.errorCode());
        store.deleteSession(tenantA);

        assertTrue(store.findSession(tenantA).isEmpty());
        assertTrue(store.findBatch(tenantA, batchId).isEmpty());
        assertTrue(store.findRun(tenantA, runId).isEmpty());
        assertTrue(store.findAttachment(tenantA, attachmentId).isEmpty());
        assertEquals(tenantB, store.findSession(tenantB).orElseThrow().key());
        assertEquals(2, store.loadEntries(tenantB).size());
        assertArrayEquals(bytesB, store.findAttachment(tenantB, attachmentId).orElseThrow().content());
        assertEquals(ApprovalBatchStatus.EXECUTING, store.findBatch(tenantB, batchId).orElseThrow().state());
        assertEquals(tenantB, store.findRun(tenantB, runId).orElseThrow().sessionKey());
        assertEquals(1, JdbcTestSupport.count(dataSource, JdbcSessionSchema.SESSION_TABLE));
        assertEquals(2, JdbcTestSupport.count(dataSource, JdbcSessionSchema.ENTRY_TABLE));
        assertEquals(1, JdbcTestSupport.count(dataSource, JdbcSessionSchema.RUN_TABLE));
        assertEquals(1, JdbcTestSupport.count(dataSource, JdbcSessionSchema.APPROVAL_BATCH_TABLE));
        assertEquals(1, JdbcTestSupport.count(dataSource, JdbcSessionSchema.APPROVAL_REQUEST_TABLE));
        assertEquals(1, JdbcTestSupport.count(dataSource, JdbcSessionSchema.ATTACHMENT_TABLE));

        SessionEntry toolB = JdbcApprovalTestFixtures.toolResultEntry(
                "tool-1",
                tenantB,
                "assistant-1",
                3,
                "call-batch-shared-0",
                "refund_order",
                false,
                JdbcApprovalTestFixtures.T0.plusSeconds(31));
        store.completeBatch(tenantB, claimB, List.of(toolB));
        store.deleteSession(tenantB);
        assertTrue(store.findSession(tenantB).isEmpty());
        assertEquals(0, JdbcTestSupport.count(dataSource, JdbcSessionSchema.SESSION_TABLE));
        assertEquals(0, JdbcTestSupport.count(dataSource, JdbcSessionSchema.ENTRY_TABLE));
        assertEquals(0, JdbcTestSupport.count(dataSource, JdbcSessionSchema.RUN_TABLE));
        assertEquals(0, JdbcTestSupport.count(dataSource, JdbcSessionSchema.APPROVAL_BATCH_TABLE));
        assertEquals(0, JdbcTestSupport.count(dataSource, JdbcSessionSchema.APPROVAL_REQUEST_TABLE));
        assertEquals(0, JdbcTestSupport.count(dataSource, JdbcSessionSchema.ATTACHMENT_TABLE));
    }
}
