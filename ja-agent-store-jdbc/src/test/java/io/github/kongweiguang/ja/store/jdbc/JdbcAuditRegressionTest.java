/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.store.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalDecision;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalResolution;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalSubmission;
import io.github.kongweiguang.ja.agent.domain.approval.RunContinuation;
import io.github.kongweiguang.ja.agent.domain.approval.SuspendedToolBatch;
import io.github.kongweiguang.ja.agent.domain.output.OutputStrategyMode;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.ApprovalClaim;
import io.github.kongweiguang.ja.agent.domain.session.ChildRunAdmission;
import io.github.kongweiguang.ja.agent.domain.session.DecisionWriteResult;
import io.github.kongweiguang.ja.agent.domain.session.EntryBatch;
import io.github.kongweiguang.ja.agent.domain.session.RunOwnership;
import io.github.kongweiguang.ja.agent.domain.session.SessionBusyException;
import io.github.kongweiguang.ja.agent.domain.session.SessionConflictException;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.domain.session.SessionStore;
import io.github.kongweiguang.ja.agent.domain.session.SessionStorageException;
import io.github.kongweiguang.ja.agent.domain.session.StoredApprovalBatch;
import io.github.kongweiguang.ja.agent.domain.session.StoredAttachment;
import io.github.kongweiguang.ja.agent.domain.session.StoredRun;
import io.github.kongweiguang.ja.agent.domain.subrun.InitialContextSeed;
import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonBoolean;
import io.github.kongweiguang.ja.ai.domain.json.JsonNumber;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.model.DocumentContent;
import io.github.kongweiguang.ja.ai.domain.model.ImageContent;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Regression coverage for the Codex audit hardening of the JDBC store.
 *
 * @author kongweiguang
 */
class JdbcAuditRegressionTest {
    private static final Instant T0 = JdbcApprovalTestFixtures.T0;

    /** All MySQL tables must inherit the exact NO PAD binary identity collation. */
    @Test
    void mysqlDdlDeclaresBinaryCollationOnEveryTable() {
        for (String table : List.of(
                JdbcSessionSchema.SESSION_TABLE,
                JdbcSessionSchema.ENTRY_TABLE,
                JdbcSessionSchema.OPERATION_TABLE,
                JdbcSessionSchema.RUN_TABLE,
                JdbcSessionSchema.APPROVAL_BATCH_TABLE,
                JdbcSessionSchema.APPROVAL_REQUEST_TABLE,
                JdbcSessionSchema.ATTACHMENT_TABLE)) {
            String sql = JdbcSessionSchema.createTableSql(JdbcDialect.MYSQL, false, table);
            assertTrue(
                    sql.contains("DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin"),
                    "Missing exact no-pad collation on " + table + ": " + sql);
            assertFalse(
                    sql.contains("COLLATE=utf8mb4_bin"),
                    "Legacy PAD SPACE collation on " + table + ": " + sql);
        }
    }

    /** MySQL identity verification rejects legacy PAD SPACE and non-binary collations. */
    @Test
    void mysqlIdentityCollationVerificationRejectsPadSpaceCollations() {
        assertTrue(JdbcSessionSchema.isNoPadIdentityCollation("utf8mb4_0900_bin", "NO PAD"));
        assertFalse(JdbcSessionSchema.isNoPadIdentityCollation("utf8mb4_0900_as_cs", "NO PAD"));
        assertFalse(JdbcSessionSchema.isNoPadIdentityCollation("utf8mb4_bin", "PAD SPACE"));
        assertFalse(JdbcSessionSchema.isNoPadIdentityCollation("utf8mb4_bin", "NO PAD"));
        assertFalse(JdbcSessionSchema.isNoPadIdentityCollation("utf8mb4_0900_bin", "PAD SPACE"));
        assertFalse(JdbcSessionSchema.isNoPadIdentityCollation("utf8mb4_general_ci", "NO PAD"));
        assertFalse(JdbcSessionSchema.isNoPadIdentityCollation(null, null));
    }

    /** Verification rejects a foreign key targeting a same-named table in another schema. */
    @Test
    void verifyRejectsForeignKeyPointingToSameNamedTableInAnotherSchema() throws SQLException {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource("");
        JdbcSessionSchema.install(dataSource);
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA fake");
            statement.execute("""
                    CREATE TABLE fake.ja_session (
                        id VARCHAR(128) NOT NULL,
                        tenant_id VARCHAR(128) NOT NULL,
                        user_id VARCHAR(128) NOT NULL,
                        PRIMARY KEY (tenant_id, user_id, id)
                    )
                    """);
            statement.execute(
                    "ALTER TABLE ja_session_entry DROP CONSTRAINT fk_ja_session_entry_session");
            statement.execute("""
                    ALTER TABLE ja_session_entry ADD CONSTRAINT fk_ja_session_entry_session
                        FOREIGN KEY (tenant_id, user_id, session_id)
                        REFERENCES fake.ja_session (tenant_id, user_id, id) ON DELETE CASCADE
                    """);
        }

        SessionStorageException error = assertThrows(
                SessionStorageException.class, () -> JdbcSessionSchema.verify(dataSource));

        assertTrue(error.getMessage().contains("foreign key"), error.getMessage());
    }

    /** Bounded VARCHAR/CLOB declarations at 65,536 capacity are still rejected as large JSON. */
    @ParameterizedTest
    @ValueSource(strings = {
        "VARCHAR(65536)",
        "CLOB(65536)"
    })
    void verifyRejectsUndersizedBoundedLargeJsonColumn(String replacementType) throws SQLException {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource("");
        JdbcSessionSchema.install(dataSource);
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement()) {
            statement.execute(
                    "ALTER TABLE ja_approval_request ALTER COLUMN argument_summary_json "
                            + "SET DATA TYPE " + replacementType);
        }

        SessionStorageException error = assertThrows(
                SessionStorageException.class, () -> JdbcSessionSchema.verify(dataSource));

        assertTrue(error.getMessage().contains("large JSON"), error.getMessage());
        assertTrue(error.getMessage().contains("argument_summary_json"), error.getMessage());
    }

    /** Two store instances cannot concurrently start distinct runs for the same session. */
    @Test
    void concurrentStartRunAcrossStoresRejectsSecondOwnerAsSessionBusy() throws Exception {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource(";LOCK_TIMEOUT=15000");
        JdbcSessionStore storeOne = JdbcTestSupport.store(dataSource);
        JdbcSessionStore storeTwo = new JdbcSessionStore(dataSource);
        SessionKey key = new SessionKey("tenant-a", "user-a", "busy-session");
        storeOne.createSession(key, "busy", Map.of());
        StoredRun runOne = acceptedRun(key, "run-busy-1", "entry-1");
        StoredRun runTwo = acceptedRun(key, "run-busy-2", "entry-2");
        EntryBatch batchOne = EntryBatch.single(
                JdbcApprovalTestFixtures.messageEntry("entry-1", key, null, 1, "one", T0));
        EntryBatch batchTwo = EntryBatch.single(
                JdbcApprovalTestFixtures.messageEntry("entry-2", key, null, 1, "two", T0));
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        try {
            Future<SessionStore.OperationAppendResult> first = executor.submit(() -> {
                ready.countDown();
                start.await(10, TimeUnit.SECONDS);
                return storeOne.startRun(key, 0L, null, batchOne, runOne, "op-busy-1");
            });
            Future<SessionStore.OperationAppendResult> second = executor.submit(() -> {
                ready.countDown();
                start.await(10, TimeUnit.SECONDS);
                return storeTwo.startRun(key, 0L, null, batchTwo, runTwo, "op-busy-2");
            });
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            int successes = 0;
            int busy = 0;
            for (Future<SessionStore.OperationAppendResult> future : List.of(first, second)) {
                try {
                    future.get(20, TimeUnit.SECONDS);
                    successes++;
                } catch (ExecutionException error) {
                    if (error.getCause() instanceof SessionBusyException) {
                        busy++;
                    } else {
                        throw error;
                    }
                }
            }
            assertEquals(1, successes);
            assertEquals(1, busy);
        } finally {
            start.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }
        assertEquals(1, JdbcTestSupport.count(dataSource, JdbcSessionSchema.RUN_TABLE));
        assertEquals(1, JdbcTestSupport.count(dataSource, JdbcSessionSchema.ENTRY_TABLE));
    }

    /** A READY batch claimed at or after expiry emits EXPIRED without mutating audit rows. */
    @Test
    void claimReadyBatchExpiresApprovedRequestWhilePreservingAuditDecision() {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource("");
        JdbcSessionStore store = JdbcTestSupport.store(dataSource);
        SessionKey key = new SessionKey("tenant-a", "user-a", "claim-expiry");
        Instant expiry = T0.plusSeconds(60);
        JdbcApprovalTestFixtures.suspend(
                store, key, "batch-expiry", "run-expiry", 1, expiry);
        String approvalId = "batch-expiry-approval-1";
        store.recordDecision(
                key,
                new ApprovalSubmission(approvalId, 2L, ApprovalDecision.APPROVE, "ok"),
                "user-1",
                T0.plusSeconds(10));
        StoredApprovalBatch ready =
                store.findBatch(key, "batch-expiry").orElseThrow();
        assertEquals(ApprovalBatchStatus.READY, ready.state());

        ApprovalClaim claim = store.claimReadyBatch(
                        key, "batch-expiry", ready.batchVersion(), "claim-expiry", expiry)
                .orElseThrow();

        assertEquals(1, claim.resolutions().size());
        assertEquals(ApprovalDecision.EXPIRED, claim.resolutions().getFirst().decision());
        assertEquals(approvalId, claim.resolutions().getFirst().approvalId());
        assertEquals("system:expiry", claim.resolutions().getFirst().decidedBy());
        assertEquals(
                "Approval expired before execution", claim.resolutions().getFirst().reason());
        StoredApprovalBatch stored = store.findBatch(key, "batch-expiry").orElseThrow();
        assertEquals(ApprovalStatus.APPROVED, stored.approvals().getFirst().status());
        assertEquals(
                ApprovalDecision.APPROVE,
                stored.approvals().getFirst().resolution().decision());
        assertEquals("user-1", stored.approvals().getFirst().resolution().decidedBy());
    }

    /** Completion rejects missing, reordered, mismatched, or non-error-required results atomically. */
    @Test
    void completeBatchRejectsIncompleteAndMismatchedToolResultsBeforeMutation() {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource("");
        JdbcSessionStore store = JdbcTestSupport.store(dataSource);
        SessionKey key = new SessionKey("tenant-a", "user-a", "complete-closure");
        JdbcApprovalTestFixtures.suspend(
                store, key, "batch-closure", "run-closure", 2, T0.plusSeconds(3600));
        for (int index = 0; index < 2; index++) {
            store.recordDecision(
                    key,
                    new ApprovalSubmission(
                            "batch-closure-approval-" + (index + 1),
                            2L,
                            ApprovalDecision.APPROVE,
                            "ok"),
                    "user-1",
                    T0.plusSeconds(10 + index));
        }
        StoredApprovalBatch ready =
                store.findBatch(key, "batch-closure").orElseThrow();
        ApprovalClaim claim = store.claimReadyBatch(
                        key, "batch-closure", ready.batchVersion(), "claim-closure", T0.plusSeconds(30))
                .orElseThrow();
        String assistantId = claim.batch().assistantEntryId();
        SessionEntry first = JdbcApprovalTestFixtures.toolResultEntry(
                "tool-1",
                key,
                assistantId,
                3,
                "call-batch-closure-0",
                "refund_order",
                false,
                T0.plusSeconds(40));
        SessionEntry second = JdbcApprovalTestFixtures.toolResultEntry(
                "tool-2",
                key,
                "tool-1",
                4,
                "call-batch-closure-1",
                "refund_order",
                false,
                T0.plusSeconds(41));

        assertInvalid(() -> store.completeBatch(key, claim, List.of()));
        assertInvalid(() -> store.completeBatch(key, claim, List.of(first)));
        assertInvalid(() -> store.completeBatch(key, claim, List.of(second, first)));
        assertInvalid(() -> store.completeBatch(
                key,
                claim,
                List.of(first, JdbcApprovalTestFixtures.toolResultEntry(
                        "tool-2",
                        key,
                        "tool-1",
                        4,
                        "call-batch-closure-1",
                        "wrong_tool",
                        false,
                        T0.plusSeconds(41)))));
        assertInvalid(() -> store.completeBatch(
                key,
                claim,
                List.of(
                        JdbcApprovalTestFixtures.messageEntry(
                                "tool-1", key, assistantId, 3, "not-tool-result", T0),
                        second)));

        StoredApprovalBatch stillExecuting =
                store.findBatch(key, "batch-closure").orElseThrow();
        assertEquals(ApprovalBatchStatus.EXECUTING, stillExecuting.state());
        assertEquals(2, store.loadEntries(key).size());
        SessionSnapshot unchanged = store.findSession(key).orElseThrow();
        assertEquals(2L, unchanged.version());

        store.completeBatch(key, claim, List.of(first, second));
        assertEquals(
                ApprovalBatchStatus.COMPLETED,
                store.findBatch(key, "batch-closure").orElseThrow().state());
    }

    /** Denied and immediate-error calls require error results during completion. */
    @Test
    void completeBatchRequiresErrorResultForRejectedCall() {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource("");
        JdbcSessionStore store = JdbcTestSupport.store(dataSource);
        SessionKey key = new SessionKey("tenant-a", "user-a", "complete-denied");
        JdbcApprovalTestFixtures.suspend(
                store, key, "batch-denied", "run-denied", 1, T0.plusSeconds(3600));
        store.recordDecision(
                key,
                new ApprovalSubmission(
                        "batch-denied-approval-1", 2L, ApprovalDecision.DENY, "no"),
                "user-1",
                T0.plusSeconds(10));
        StoredApprovalBatch ready =
                store.findBatch(key, "batch-denied").orElseThrow();
        ApprovalClaim claim = store.claimReadyBatch(
                        key, "batch-denied", ready.batchVersion(), "claim-denied", T0.plusSeconds(20))
                .orElseThrow();
        String assistantId = claim.batch().assistantEntryId();
        SessionEntry nonError = JdbcApprovalTestFixtures.toolResultEntry(
                "tool-1",
                key,
                assistantId,
                3,
                "call-batch-denied-0",
                "refund_order",
                false,
                T0.plusSeconds(30));

        assertInvalid(() -> store.completeBatch(key, claim, List.of(nonError)));
        assertEquals(
                ApprovalBatchStatus.EXECUTING,
                store.findBatch(key, "batch-denied").orElseThrow().state());
        SessionEntry errorResult = JdbcApprovalTestFixtures.toolResultEntry(
                "tool-1",
                key,
                assistantId,
                3,
                "call-batch-denied-0",
                "refund_order",
                true,
                T0.plusSeconds(30));
        store.completeBatch(key, claim, List.of(errorResult));
        assertEquals(
                ApprovalBatchStatus.COMPLETED,
                store.findBatch(key, "batch-denied").orElseThrow().state());
    }

    /** Cancellation rejects incomplete, mismatched, or non-error cancellation entries atomically. */
    @Test
    void cancelWaitingBatchRejectsIncompleteAndNonErrorEntriesBeforeMutation() {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource("");
        JdbcSessionStore store = JdbcTestSupport.store(dataSource);
        SessionKey key = new SessionKey("tenant-a", "user-a", "cancel-closure");
        JdbcApprovalTestFixtures.suspend(
                store, key, "batch-cancel-closure", "run-cancel-closure", 1, T0.plusSeconds(3600));
        String assistantId = "assistant-cancel-closure-batch-cancel-closure";
        SessionEntry valid = JdbcApprovalTestFixtures.toolResultEntry(
                "cancel-tool",
                key,
                assistantId,
                3,
                "call-batch-cancel-closure-0",
                "refund_order",
                true,
                T0.plusSeconds(20));

        assertInvalid(() -> store.cancelWaitingBatch(
                key, "batch-cancel-closure", 0L, List.of(), T0.plusSeconds(20)));
        assertInvalid(() -> store.cancelWaitingBatch(
                key,
                "batch-cancel-closure",
                0L,
                List.of(JdbcApprovalTestFixtures.toolResultEntry(
                        "cancel-tool",
                        key,
                        assistantId,
                        3,
                        "wrong-call",
                        "refund_order",
                        true,
                        T0.plusSeconds(20))),
                T0.plusSeconds(20)));
        assertInvalid(() -> store.cancelWaitingBatch(
                key,
                "batch-cancel-closure",
                0L,
                List.of(JdbcApprovalTestFixtures.toolResultEntry(
                        "cancel-tool",
                        key,
                        assistantId,
                        3,
                        "call-batch-cancel-closure-0",
                        "refund_order",
                        false,
                        T0.plusSeconds(20))),
                T0.plusSeconds(20)));

        StoredApprovalBatch waiting =
                store.findBatch(key, "batch-cancel-closure").orElseThrow();
        assertEquals(ApprovalBatchStatus.WAITING, waiting.state());
        assertEquals(0L, waiting.batchVersion());
        assertEquals(2, store.loadEntries(key).size());

        store.cancelWaitingBatch(
                key, "batch-cancel-closure", 0L, List.of(valid), T0.plusSeconds(20));
        assertEquals(
                ApprovalBatchStatus.CANCELLED,
                store.findBatch(key, "batch-cancel-closure").orElseThrow().state());
        assertEquals(3, store.loadEntries(key).size());
    }

    /** Identical decision retries stay idempotent after claim and completion, but not after cancel. */
    @Test
    void recordDecisionDuplicateRemainsIdempotentAfterExecutingAndCompleted() {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource("");
        JdbcSessionStore store = JdbcTestSupport.store(dataSource);
        SessionKey key = new SessionKey("tenant-a", "user-a", "duplicate-decision");
        JdbcApprovalTestFixtures.suspend(
                store, key, "batch-dup", "run-dup", 1, T0.plusSeconds(3600));
        String approvalId = "batch-dup-approval-1";
        store.recordDecision(
                key,
                new ApprovalSubmission(approvalId, 2L, ApprovalDecision.APPROVE, "ok"),
                "user-1",
                T0.plusSeconds(10));
        StoredApprovalBatch ready = store.findBatch(key, "batch-dup").orElseThrow();
        ApprovalClaim claim = store.claimReadyBatch(
                        key, "batch-dup", ready.batchVersion(), "claim-dup", T0.plusSeconds(20))
                .orElseThrow();

        DecisionWriteResult executingDuplicate = store.recordDecision(
                key,
                new ApprovalSubmission(approvalId, 2L, ApprovalDecision.APPROVE, "again"),
                "user-1",
                T0.plusSeconds(30));
        assertTrue(executingDuplicate.duplicate());
        assertFalse(executingDuplicate.ready());
        assertEquals(2L, executingDuplicate.batch().batchVersion());
        assertConflict(() -> store.recordDecision(
                key,
                new ApprovalSubmission(approvalId, 2L, ApprovalDecision.DENY, "conflict"),
                "user-1",
                T0.plusSeconds(31)));

        String assistantId = claim.batch().assistantEntryId();
        SessionEntry result = JdbcApprovalTestFixtures.toolResultEntry(
                "tool-dup",
                key,
                assistantId,
                3,
                "call-batch-dup-0",
                "refund_order",
                false,
                T0.plusSeconds(40));
        store.completeBatch(key, claim, List.of(result));

        DecisionWriteResult completedDuplicate = store.recordDecision(
                key,
                new ApprovalSubmission(approvalId, 2L, ApprovalDecision.APPROVE, "again"),
                "user-1",
                T0.plusSeconds(50));
        assertTrue(completedDuplicate.duplicate());
        assertFalse(completedDuplicate.ready());
        assertEquals(3L, completedDuplicate.batch().batchVersion());
        assertConflict(() -> store.recordDecision(
                key,
                new ApprovalSubmission(approvalId, 2L, ApprovalDecision.DENY, "conflict"),
                "user-1",
                T0.plusSeconds(51)));

        SessionKey cancelledKey = new SessionKey("tenant-a", "user-a", "duplicate-cancelled");
        JdbcApprovalTestFixtures.suspend(
                store, cancelledKey, "batch-cancelled-dup", "run-cancelled-dup", 1, T0.plusSeconds(3600));
        store.recordDecision(
                cancelledKey,
                new ApprovalSubmission(
                        "batch-cancelled-dup-approval-1", 2L, ApprovalDecision.APPROVE, "ok"),
                "user-1",
                T0.plusSeconds(10));
        SessionEntry cancelledResult = JdbcApprovalTestFixtures.toolResultEntry(
                "cancel-dup-tool",
                cancelledKey,
                "assistant-duplicate-cancelled-batch-cancelled-dup",
                3,
                "call-batch-cancelled-dup-0",
                "refund_order",
                true,
                T0.plusSeconds(20));
        store.cancelWaitingBatch(
                cancelledKey,
                "batch-cancelled-dup",
                1L,
                List.of(cancelledResult),
                T0.plusSeconds(20));
        assertConflict(() -> store.recordDecision(
                cancelledKey,
                new ApprovalSubmission(
                        "batch-cancelled-dup-approval-1", 2L, ApprovalDecision.APPROVE, "again"),
                "user-1",
                T0.plusSeconds(30)));
    }

    /** Seeded history externalizes attachments with exact entry/block ownership and rejects orphans. */
    @Test
    void createSeededSessionStoresAttachmentRefsWithExactEntryAndBlockLocations() throws SQLException {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource("");
        JdbcSessionStore store = JdbcTestSupport.store(dataSource);
        SessionKey sourceKey = new SessionKey("tenant-a", "user-a", "seed-source");
        SessionKey childKey = new SessionKey("tenant-a", "user-a", "seed-child");
        byte[] imageBytes = JdbcApprovalTestFixtures.bytes(256, 4);
        byte[] pdfBytes = JdbcApprovalTestFixtures.utf8("%PDF-seeded");
        StoredAttachment image = JdbcApprovalTestFixtures.imageAttachment("seed-image", imageBytes);
        StoredAttachment pdf = JdbcApprovalTestFixtures.pdfAttachment("seed-pdf", pdfBytes, "seed.pdf");
        String imageBase64 = Base64.getEncoder().encodeToString(imageBytes);
        String pdfBase64 = Base64.getEncoder().encodeToString(pdfBytes);
        UserMessage first = new UserMessage(
                List.of(
                        TextContent.of("before image"),
                        new ImageContent(imageBase64, "image/png"),
                        TextContent.of("after image")),
                T0);
        UserMessage second = new UserMessage(
                List.of(
                        TextContent.of("before pdf"),
                        new DocumentContent(pdfBase64, "application/pdf", "seed.pdf")),
                T0.plusSeconds(1));
        InitialContextSeed seed = new InitialContextSeed(
                sourceKey,
                "parent-seed-run",
                1L,
                "parent-tip",
                List.of(first, second),
                null,
                1,
                T0.plusSeconds(2));

        store.createSeededSession(
                childKey, "child", Map.of(), seed, List.of(image, pdf));

        List<SessionEntry> entries = store.loadEntries(childKey);
        assertEquals(3, entries.size());
        JsonObject firstPayload = (JsonObject) entries.get(0).payload();
        JsonArray firstContent = (JsonArray) firstPayload.get("content");
        JsonObject imageBlock = (JsonObject) firstContent.get(1);
        assertEquals("attachment", ((JsonString) imageBlock.get("type")).value());
        assertEquals("seed-image", ((JsonString) imageBlock.get("attachmentId")).value());
        assertFalse(firstPayload.toString().contains(imageBase64));
        JsonObject secondPayload = (JsonObject) entries.get(1).payload();
        JsonArray secondContent = (JsonArray) secondPayload.get("content");
        JsonObject pdfBlock = (JsonObject) secondContent.get(1);
        assertEquals("attachment", ((JsonString) pdfBlock.get("type")).value());
        assertEquals("seed-pdf", ((JsonString) pdfBlock.get("attachmentId")).value());
        assertFalse(secondPayload.toString().contains(pdfBase64));

        assertAttachmentLocation(
                dataSource, childKey, "seed-image", entries.get(0).id(), 1);
        assertAttachmentLocation(
                dataSource, childKey, "seed-pdf", entries.get(1).id(), 1);
        assertEquals(2, JdbcTestSupport.count(dataSource, JdbcSessionSchema.ATTACHMENT_TABLE));

        SessionKey orphanChild = new SessionKey("tenant-a", "user-a", "seed-orphan-child");
        InitialContextSeed orphanSeed = new InitialContextSeed(
                sourceKey,
                "parent-seed-run",
                1L,
                "parent-tip",
                List.of(new UserMessage(List.of(TextContent.of("plain")), T0)),
                null,
                1,
                T0.plusSeconds(3));
        JaException orphanError = assertThrows(
                JaException.class,
                () -> store.createSeededSession(
                        orphanChild, "orphan", Map.of(), orphanSeed, List.of(image)));
        assertEquals(JaErrorCode.INVALID_ATTACHMENT, orphanError.errorCode());
        assertTrue(store.findSession(orphanChild).isEmpty());
        assertEquals(2, JdbcTestSupport.count(dataSource, JdbcSessionSchema.ATTACHMENT_TABLE));
    }

    /** Seeded messages without supplied copies derive child-scoped attachments; mismatches reject. */
    @Test
    void createSeededSessionDerivesReferencedAttachmentsAndRejectsMismatchedSuppliedCopies()
            throws SQLException {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource("");
        JdbcSessionStore store = JdbcTestSupport.store(dataSource);
        SessionKey sourceKey = new SessionKey("tenant-a", "user-a", "seed-derived-source");
        SessionKey childKey = new SessionKey("tenant-a", "user-a", "seed-derived-child");
        byte[] bytes = JdbcApprovalTestFixtures.utf8("%PDF-derived");
        String base64 = Base64.getEncoder().encodeToString(bytes);
        UserMessage message = new UserMessage(
                List.of(
                        TextContent.of("look"),
                        new DocumentContent(base64, "application/pdf", "seed.pdf")),
                T0);
        InitialContextSeed seed = new InitialContextSeed(
                sourceKey, "parent-run", 1L, "parent-tip", List.of(message), null, 1, T0);

        store.createSeededSession(childKey, "Child", Map.of(), seed, List.of());

        List<SessionEntry> entries = store.loadEntries(childKey);
        assertEquals(2, entries.size());
        JsonObject payload = (JsonObject) entries.get(0).payload();
        JsonArray content = (JsonArray) payload.get("content");
        JsonObject block = (JsonObject) content.get(1);
        assertEquals("attachment", ((JsonString) block.get("type")).value());
        String attachmentId = ((JsonString) block.get("attachmentId")).value();
        StoredAttachment loaded = store.findAttachment(childKey, attachmentId).orElseThrow();
        assertArrayEquals(bytes, loaded.content());
        assertEquals("seed.pdf", loaded.reference().fileName());
        assertAttachmentLocation(dataSource, childKey, attachmentId, entries.get(0).id(), 1);

        StoredAttachment mismatched = JdbcApprovalTestFixtures.pdfAttachment(
                "mismatch-seed", JdbcApprovalTestFixtures.utf8("different"), "seed.pdf");
        SessionKey mismatchChild = new SessionKey("tenant-a", "user-a", "seed-mismatch-child");
        JaException mismatchError = assertThrows(
                JaException.class,
                () -> store.createSeededSession(
                        mismatchChild, "Mismatch", Map.of(), seed, List.of(mismatched)));
        assertEquals(JaErrorCode.INVALID_ATTACHMENT, mismatchError.errorCode());
        assertTrue(store.findSession(mismatchChild).isEmpty());
    }

    /** Materialization rejects tampered digests and oversized declared attachment lengths. */
    @Test
    void findAttachmentRejectsTamperedDigestAndOversizedDeclaredLength() throws SQLException {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource("");
        JdbcSessionStore store = JdbcTestSupport.store(dataSource);
        SessionKey key = new SessionKey("tenant-a", "user-a", "attachment-integrity");
        store.createSession(key, "integrity", Map.of());
        byte[] original = JdbcApprovalTestFixtures.bytes(1024, 9);
        StoredAttachment attachment =
                JdbcApprovalTestFixtures.imageAttachment("integrity-att", original);
        store.appendBatch(
                key,
                0L,
                null,
                new EntryBatch(
                        List.of(JdbcApprovalTestFixtures.messageEntry(
                                "entry-integrity", key, null, 1, "payload", T0)),
                        List.of(attachment)));
        assertEquals(
                attachment.reference(),
                store.findAttachment(key, "integrity-att").orElseThrow().reference());

        byte[] tampered = JdbcApprovalTestFixtures.bytes(1024, 10);
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "UPDATE ja_session_attachment SET content_data = ? "
                                + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? "
                                + "AND attachment_id = ?")) {
            statement.setBytes(1, tampered);
            statement.setString(2, key.tenantId());
            statement.setString(3, key.userId());
            statement.setString(4, key.sessionId());
            statement.setString(5, "integrity-att");
            assertEquals(1, statement.executeUpdate());
        }
        assertThrows(
                SessionStorageException.class,
                () -> store.findAttachment(key, "integrity-att"));

        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "UPDATE ja_session_attachment SET content_data = ?, size_bytes = ? "
                                + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? "
                                + "AND attachment_id = ?")) {
            statement.setBytes(1, original);
            statement.setLong(2, 30L * 1024 * 1024);
            statement.setString(3, key.tenantId());
            statement.setString(4, key.userId());
            statement.setString(5, key.sessionId());
            statement.setString(6, "integrity-att");
            assertEquals(1, statement.executeUpdate());
        }
        assertThrows(
                SessionStorageException.class,
                () -> store.findAttachment(key, "integrity-att"));
    }

    /** Completion rejects a reconstructed claim whose caller-supplied resolutions were altered. */
    @Test
    void completeBatchRejectsReconstructedClaimWithAlteredResolutions() {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource("");
        JdbcSessionStore store = JdbcTestSupport.store(dataSource);
        SessionKey key = new SessionKey("tenant-a", "user-a", "altered-resolutions");
        JdbcApprovalTestFixtures.suspend(
                store, key, "batch-altered", "run-altered", 1, T0.plusSeconds(3600));
        store.recordDecision(
                key,
                new ApprovalSubmission(
                        "batch-altered-approval-1", 2L, ApprovalDecision.DENY, "no"),
                "user-1",
                T0.plusSeconds(10));
        StoredApprovalBatch ready = store.findBatch(key, "batch-altered").orElseThrow();
        ApprovalClaim claim = store.claimReadyBatch(
                        key,
                        "batch-altered",
                        ready.batchVersion(),
                        "claim-altered",
                        T0.plusSeconds(20))
                .orElseThrow();
        ApprovalResolution original = claim.resolutions().getFirst();
        ApprovalResolution altered = new ApprovalResolution(
                original.approvalId(),
                ApprovalDecision.APPROVE,
                original.decidedBy(),
                original.reason(),
                original.decidedAt());
        ApprovalClaim forged = new ApprovalClaim(
                claim.batchId(),
                claim.claimId(),
                claim.batchVersion(),
                claim.batch(),
                List.of(altered));
        SessionEntry errorResult = JdbcApprovalTestFixtures.toolResultEntry(
                "tool-altered",
                key,
                claim.batch().assistantEntryId(),
                3,
                "call-batch-altered-0",
                "refund_order",
                true,
                T0.plusSeconds(30));

        assertInvalid(() -> store.completeBatch(key, forged, List.of(errorResult)));
        assertEquals(
                ApprovalBatchStatus.EXECUTING,
                store.findBatch(key, "batch-altered").orElseThrow().state());

        store.completeBatch(key, claim, List.of(errorResult));
        assertEquals(
                ApprovalBatchStatus.COMPLETED,
                store.findBatch(key, "batch-altered").orElseThrow().state());
    }

    /** Unknown capacity is accepted only for proven unbounded types, never bounded VARBINARY. */
    @Test
    void capacityVerificationRejectsUnknownBoundedBinarySize() {
        assertFalse(JdbcSessionSchema.hasSufficientLargeCapacity(
                "VARBINARY", 0, JdbcDialect.H2));
        assertFalse(JdbcSessionSchema.hasSufficientLargeCapacity(
                "BINARY VARYING", -1, JdbcDialect.H2));
        assertFalse(JdbcSessionSchema.hasSufficientLargeCapacity(
                "VARBINARY", 1024, JdbcDialect.H2));
        assertTrue(JdbcSessionSchema.hasSufficientLargeCapacity(
                "VARBINARY", 10L * 1024L * 1024L, JdbcDialect.H2));
        assertTrue(JdbcSessionSchema.hasSufficientLargeCapacity(
                "BLOB", 0, JdbcDialect.H2));
        assertTrue(JdbcSessionSchema.hasSufficientLargeCapacity(
                "BYTEA", 0, JdbcDialect.POSTGRESQL));
        assertTrue(JdbcSessionSchema.hasSufficientLargeCapacity(
                "LONGTEXT", 0, JdbcDialect.MYSQL));
    }

    /** Bounded 2 MiB BLOB and CLOB declarations cannot satisfy the 10 MiB storage contract. */
    @Test
    void verifyRejectsUndersizedBoundedBinaryAndClobColumnsAtTwoMebibytes()
            throws SQLException {
        JdbcDataSource binarySource = JdbcTestSupport.dataSource("");
        JdbcSessionSchema.install(binarySource);
        try (Connection connection = binarySource.getConnection();
                Statement statement = connection.createStatement()) {
            statement.execute(
                    "ALTER TABLE ja_session_attachment ALTER COLUMN content_data "
                            + "SET DATA TYPE BLOB(2097152)");
        }
        SessionStorageException binaryError = assertThrows(
                SessionStorageException.class, () -> JdbcSessionSchema.verify(binarySource));
        assertTrue(binaryError.getMessage().contains("binary attachment"), binaryError.getMessage());
        assertTrue(binaryError.getMessage().contains("content_data"), binaryError.getMessage());

        JdbcDataSource jsonSource = JdbcTestSupport.dataSource("");
        JdbcSessionSchema.install(jsonSource);
        try (Connection connection = jsonSource.getConnection();
                Statement statement = connection.createStatement()) {
            statement.execute(
                    "ALTER TABLE ja_approval_request ALTER COLUMN argument_summary_json "
                            + "SET DATA TYPE CLOB(2097152)");
        }
        SessionStorageException jsonError = assertThrows(
                SessionStorageException.class, () -> JdbcSessionSchema.verify(jsonSource));
        assertTrue(jsonError.getMessage().contains("large JSON"), jsonError.getMessage());
        assertTrue(
                jsonError.getMessage().contains("argument_summary_json"),
                jsonError.getMessage());
    }

    /** Schema verification fails closed when a schema-based connection reports no active schema. */
    @Test
    void verifyFailsClosedWhenConnectionReportsNoActiveSchema() {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource("");
        JdbcSessionSchema.install(dataSource);

        SessionStorageException error = assertThrows(
                SessionStorageException.class,
                () -> JdbcSessionSchema.verify(withoutSchema(dataSource)));

        assertTrue(error.getMessage().contains("schema"), error.getMessage());
    }

    /** Exact identifier resolution ignores a quoted table that only differs in case. */
    @Test
    void verifyResolvesExactPhysicalTableWithoutCaseCollapse() throws SQLException {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource("");
        JdbcSessionSchema.install(dataSource);
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE \"ja_session\" (id VARCHAR(10))");
        }

        assertTrue(JdbcSessionSchema.verify(dataSource));
    }

    /** Suspension externalizes pending steering and follow-up attachments within its transaction. */
    @Test
    void suspendBatchExternalizesPendingQueueAttachmentsInsideTransaction() throws SQLException {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource("");
        JdbcSessionStore store = JdbcTestSupport.store(dataSource);
        SessionKey key = new SessionKey("tenant-a", "user-a", "queue-attachments");
        store.createSession(key, "queue", Map.of());
        SessionEntry userEntry = JdbcApprovalTestFixtures.messageEntry(
                "queue-user", key, null, 1, "hello", T0);
        store.appendEntries(key, 0L, null, List.of(userEntry));
        SuspendedToolBatch base = JdbcApprovalTestFixtures.suspendedBatch(
                key,
                "batch-queue",
                "assistant-queue-attachments-batch-queue",
                "run-queue",
                userEntry.id(),
                2L,
                "assistant-queue-attachments-batch-queue",
                1,
                T0,
                T0.plusSeconds(3600));
        SessionEntry assistantEntry = JdbcApprovalTestFixtures.messageEntry(
                base.assistantEntryId(), key, userEntry.id(), 2, "assistant", T0);
        byte[] imageBytes = JdbcApprovalTestFixtures.bytes(512, 17);
        byte[] pdfBytes = JdbcApprovalTestFixtures.utf8("%PDF-pending-queue");
        String imageBase64 = Base64.getEncoder().encodeToString(imageBytes);
        String pdfBase64 = Base64.getEncoder().encodeToString(pdfBytes);
        UserMessage steering = new UserMessage(
                List.of(TextContent.of("steer"), new ImageContent(imageBase64, "image/png")),
                T0.plusSeconds(1));
        UserMessage followUp = new UserMessage(
                List.of(
                        TextContent.of("follow"),
                        new DocumentContent(pdfBase64, "application/pdf", "queue.pdf")),
                T0.plusSeconds(2));
        RunContinuation continuation = new RunContinuation(
                "run-queue",
                "op-run-queue",
                userEntry.id(),
                1,
                Usage.ZERO,
                Duration.ZERO,
                "route-fp",
                ThinkingLevel.OFF,
                null,
                null,
                0,
                0,
                List.of(steering),
                List.of(followUp));
        SuspendedToolBatch batch = new SuspendedToolBatch(
                base.batchId(),
                base.sessionKey(),
                base.assistantEntryId(),
                base.expectedSessionVersion(),
                base.expectedTipEntryId(),
                base.policyRevision(),
                continuation,
                base.calls(),
                base.approvals(),
                base.createdAt());

        store.suspendBatch(key, 1L, userEntry.id(), assistantEntry, batch);

        StoredApprovalBatch loaded = store.findBatch(key, "batch-queue").orElseThrow();
        assertEquals(continuation, loaded.batch().continuation());
        assertEquals(2, JdbcTestSupport.count(dataSource, JdbcSessionSchema.ATTACHMENT_TABLE));
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT frozen_batch_json, continuation_json FROM ja_approval_batch "
                                + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? "
                                + "AND batch_id = ?")) {
            statement.setString(1, key.tenantId());
            statement.setString(2, key.userId());
            statement.setString(3, key.sessionId());
            statement.setString(4, "batch-queue");
            try (ResultSet row = statement.executeQuery()) {
                assertTrue(row.next());
                String frozen = row.getString("frozen_batch_json");
                String storedContinuation = row.getString("continuation_json");
                assertFalse(frozen.contains(imageBase64));
                assertFalse(frozen.contains(pdfBase64));
                assertFalse(storedContinuation.contains(imageBase64));
                assertFalse(storedContinuation.contains(pdfBase64));
                assertTrue(frozen.contains("\"type\":\"attachment\""));
                assertTrue(storedContinuation.contains("\"type\":\"attachment\""));
            }
        }
    }

    /** Terminal completion rejects a missing durable run row even when a completion marker exists. */
    @Test
    void finishRunRejectsMissingRunRowBeforeIdempotentCompletionReturn() throws SQLException {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource("");
        JdbcSessionStore store = JdbcTestSupport.store(dataSource);
        SessionKey key = new SessionKey("tenant-a", "user-a", "missing-run-finish");
        store.createSession(key, "missing-run", Map.of());
        store.recordCompletedOperation(key, "op-missing", "run-missing");
        StoredRun terminal = new StoredRun(
                key,
                "run-missing",
                RunState.COMPLETED,
                1L,
                "missing-final",
                "missing-final",
                0,
                Usage.ZERO,
                Duration.ZERO,
                null,
                null,
                null,
                null,
                0,
                null,
                null,
                T0,
                T0,
                T0);

        JaException error = assertThrows(
                JaException.class,
                () -> store.finishRun(
                        key,
                        0L,
                        null,
                        EntryBatch.single(JdbcApprovalTestFixtures.messageEntry(
                                "missing-final", key, null, 1, "final", T0)),
                        terminal,
                        "op-missing"));

        assertTrue(error.getMessage().contains("does not exist"), error.getMessage());
        assertEquals(0, JdbcTestSupport.count(dataSource, JdbcSessionSchema.ENTRY_TABLE));
        assertEquals(0L, store.findSession(key).orElseThrow().version());
    }

    /** P1-01: a generation acquired through one JDBC store fences stale writes from another. */
    @Test
    void jdbcOwnershipGenerationFencesStaleWritesAcrossIndependentStores() {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource(";LOCK_TIMEOUT=15000");
        JdbcSessionStore first = JdbcTestSupport.store(dataSource);
        JdbcSessionStore second = new JdbcSessionStore(dataSource);
        SessionKey key = new SessionKey("tenant-a", "user-a", "jdbc-owner-fence");
        String runId = "run-jdbc-owner";
        first.createSession(key, "owned", Map.of());
        SessionEntry initial = JdbcApprovalTestFixtures.messageEntry(
                "entry-jdbc-owner-1", key, null, 1, "one", T0);
        Instant now = Instant.ofEpochMilli(Instant.now().toEpochMilli());
        SessionStore.OperationAppendResult started = first.startRunOwned(
                key,
                0L,
                null,
                EntryBatch.single(initial),
                acceptedRun(key, runId, initial.id()),
                "op-jdbc-owner",
                "owner-a",
                now.plusSeconds(60));
        RunOwnership stale = started.executionOwnership();
        assertFalse(second.claimRunExecutionOwner(
                key, runId, "owner-b", now.plusSeconds(1), now.plusSeconds(120)));
        assertTrue(second.claimRunExecutionOwner(
                key, runId, "owner-b", now.plusSeconds(61), now.plusSeconds(180)));
        StoredRun fenced = first.findRun(key, runId).orElseThrow();
        assertEquals("owner-b", fenced.executionOwner());
        assertEquals(stale.executionGeneration() + 1, fenced.executionGeneration());

        SessionEntry staleEntry = JdbcApprovalTestFixtures.messageEntry(
                "entry-jdbc-owner-2", key, initial.id(), 2, "stale", T0);
        assertThrows(
                SessionConflictException.class,
                () -> first.appendEntriesOwned(
                        key, 1L, initial.id(), List.of(staleEntry), runId, stale));
        StoredRun terminal = acceptedRun(key, runId, initial.id());
        assertThrows(
                SessionConflictException.class,
                () -> first.finishRunOwned(
                        key,
                        1L,
                        initial.id(),
                        EntryBatch.of(List.of()),
                        terminal,
                        "op-jdbc-owner",
                        stale));
        assertEquals(1, first.loadEntries(key).size());
    }

    /** P1-02/P1-04: JDBC renewal and post-tool recovery CAS are durable across two stores. */
    @Test
    void jdbcAtomicCheckpointAndRecoveryCasPreserveAccountingAcrossStores() throws Exception {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource(";LOCK_TIMEOUT=15000");
        JdbcSessionStore first = JdbcTestSupport.store(dataSource);
        JdbcSessionStore second = new JdbcSessionStore(dataSource);
        SessionKey key = new SessionKey("tenant-a", "user-a", "jdbc-post-tool");
        String runId = "run-jdbc-post";
        String batchId = "batch-jdbc-post";
        String operationKey = "op-" + runId;
        Instant claimTime = Instant.ofEpochMilli(Instant.now().toEpochMilli());
        first.createSession(key, "post-tool", Map.of());
        SessionEntry initial = JdbcApprovalTestFixtures.messageEntry(
                "entry-jdbc-post-initial", key, null, 1, "start", T0);
        SessionStore.OperationAppendResult started = first.startRunOwned(
                key,
                0L,
                null,
                EntryBatch.single(initial),
                acceptedRun(key, runId, initial.id()),
                operationKey,
                "owner-a",
                claimTime.plusSeconds(3600));
        SessionEntry assistant = JdbcApprovalTestFixtures.messageEntry(
                "entry-jdbc-post-assistant", key, initial.id(), 2, "calling", T0);
        SuspendedToolBatch batch = JdbcApprovalTestFixtures.suspendedBatch(
                key,
                batchId,
                assistant.id(),
                runId,
                initial.id(),
                2L,
                assistant.id(),
                1,
                T0,
                claimTime.plusSeconds(3600));
        first.suspendBatchOwned(
                key, 1L, initial.id(), assistant, batch, started.executionOwnership());
        first.recordDecision(
                key,
                new ApprovalSubmission(
                        batchId + "-approval-1", 2L, ApprovalDecision.APPROVE, "ok"),
                "alice",
                claimTime);
        StoredApprovalBatch ready = second.findBatch(key, batchId).orElseThrow();
        String claimId = "claim:owner-a:" + UUID.randomUUID() + ":" + claimTime.toEpochMilli();
        ApprovalClaim claim = second.claimReadyBatch(
                        key, batchId, ready.batchVersion(), claimId, claimTime)
                .orElseThrow();
        Instant originalLease = first.findBatchClaimLeaseExpiresAt(key, batchId).orElseThrow();
        Instant renewedLease = claimTime.plusSeconds(3600);
        second.renewBatchClaimLease(key, batchId, claimId, renewedLease);
        assertEquals(renewedLease, first.findBatchClaimLeaseExpiresAt(key, batchId).orElseThrow());

        byte[] queueBytes = "jdbc-queued-attachment".getBytes(StandardCharsets.UTF_8);
        String queueBase64 = Base64.getEncoder().encodeToString(queueBytes);
        UserMessage queued = new UserMessage(
                List.of(new DocumentContent(queueBase64, "text/plain", "queued.txt")), claimTime);
        RunContinuation advanced = new RunContinuation(
                runId,
                operationKey,
                initial.id(),
                2,
                new Usage(4, 2, 0, 0, 0, 6),
                Duration.ofSeconds(7),
                "route-fp",
                ThinkingLevel.OFF,
                null,
                null,
                2,
                0,
                List.of(),
                List.of(queued),
                OutputStrategyMode.TOOL_FALLBACK,
                true);
        SessionEntry toolResult = JdbcApprovalTestFixtures.toolResultEntry(
                "entry-jdbc-post-tool",
                key,
                assistant.id(),
                3,
                "call-" + batchId + "-0",
                "refund_order",
                false,
                claimTime);
        first.completeBatch(key, claim, EntryBatch.single(toolResult), advanced);

        Instant earlyRecovery = originalLease.plusMillis(1);
        assertFalse(first.claimPostToolRecovery(
                key, runId, "owner-early", earlyRecovery, earlyRecovery.plusSeconds(3600)));
        Instant recoveryTime = renewedLease.plusMillis(1);
        CountDownLatch readyToRace = new CountDownLatch(2);
        CountDownLatch startRace = new CountDownLatch(1);
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        int winners;
        try {
            Future<Boolean> one = executor.submit(() -> {
                readyToRace.countDown();
                startRace.await(10, TimeUnit.SECONDS);
                return first.claimPostToolRecovery(
                        key, runId, "owner-recovery-1", recoveryTime, recoveryTime.plusSeconds(3600));
            });
            Future<Boolean> two = executor.submit(() -> {
                readyToRace.countDown();
                startRace.await(10, TimeUnit.SECONDS);
                return second.claimPostToolRecovery(
                        key, runId, "owner-recovery-2", recoveryTime, recoveryTime.plusSeconds(3600));
            });
            assertTrue(readyToRace.await(10, TimeUnit.SECONDS));
            startRace.countDown();
            winners = (one.get(20, TimeUnit.SECONDS) ? 1 : 0)
                    + (two.get(20, TimeUnit.SECONDS) ? 1 : 0);
        } finally {
            startRace.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }
        assertEquals(1, winners);
        assertEquals(
                claim.executionOwnership().executionGeneration() + 1,
                second.findRun(key, runId).orElseThrow().executionGeneration());
        List<SessionEntry> entries = second.loadEntries(key);
        assertEquals(4, entries.size());
        JsonObject payload = (JsonObject) entries.getLast().payload();
        JsonObject continuation = (JsonObject) payload.get("continuation");
        assertEquals(2, ((JsonNumber) continuation.get("turnIndex")).value().intValue());
        assertEquals(2, ((JsonNumber) continuation.get("correctionAttempts")).value().intValue());
        assertEquals(
                "TOOL_FALLBACK",
                ((JsonString) continuation.get("effectiveStrategy")).value());
        assertTrue(((JsonBoolean) continuation.get("nativeFallbackUsed")).value());
        JsonObject queuedMessage = (JsonObject) ((JsonArray) continuation.get("pendingFollowUps"))
                .values()
                .getFirst();
        JsonObject attachmentBlock = (JsonObject) ((JsonArray) queuedMessage.get("content"))
                .values()
                .getFirst();
        assertEquals("attachment", ((JsonString) attachmentBlock.get("type")).value());
        String attachmentId = ((JsonString) attachmentBlock.get("attachmentId")).value();
        assertArrayEquals(queueBytes, second.findAttachment(key, attachmentId).orElseThrow().content());
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT payload_json FROM ja_session_entry WHERE tenant_id = ? "
                                + "AND user_id = ? AND session_id = ?")) {
            statement.setString(1, key.tenantId());
            statement.setString(2, key.userId());
            statement.setString(3, key.sessionId());
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    assertFalse(rows.getString(1).contains(queueBase64));
                }
            }
        }
    }

    /** P1-12: two JDBC stores racing for one child slot have exactly one winner. */
    @Test
    void jdbcChildAdmissionHasExactlyOneWinnerAcrossIndependentStores() throws Exception {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource(";LOCK_TIMEOUT=15000");
        JdbcSessionStore first = JdbcTestSupport.store(dataSource);
        JdbcSessionStore second = new JdbcSessionStore(dataSource);
        SessionKey parentKey = new SessionKey("tenant-a", "user-a", "jdbc-child-parent");
        String parentRunId = "run-jdbc-parent";
        first.createSession(parentKey, "parent", Map.of());
        SessionEntry parentEntry = JdbcApprovalTestFixtures.messageEntry(
                "entry-jdbc-parent", parentKey, null, 1, "parent", T0);
        first.startRun(
                parentKey,
                0L,
                null,
                EntryBatch.single(parentEntry),
                acceptedRun(parentKey, parentRunId, parentEntry.id()),
                "op-jdbc-parent");
        Instant now = Instant.ofEpochMilli(Instant.now().toEpochMilli());
        ChildRunAdmission one = jdbcChildAdmission(
                parentKey, parentRunId, "jdbc-child-one", "run-jdbc-child-1", now);
        ChildRunAdmission two = jdbcChildAdmission(
                parentKey, parentRunId, "jdbc-child-two", "run-jdbc-child-2", now);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        int winners;
        try {
            Future<Optional<SessionStore.OperationAppendResult>> firstResult = executor.submit(() -> {
                ready.countDown();
                start.await(10, TimeUnit.SECONDS);
                return first.admitChildRun(one);
            });
            Future<Optional<SessionStore.OperationAppendResult>> secondResult = executor.submit(() -> {
                ready.countDown();
                start.await(10, TimeUnit.SECONDS);
                return second.admitChildRun(two);
            });
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            winners = (firstResult.get(20, TimeUnit.SECONDS).isPresent() ? 1 : 0)
                    + (secondResult.get(20, TimeUnit.SECONDS).isPresent() ? 1 : 0);
        } finally {
            start.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }
        assertEquals(1, winners);
        assertEquals(1, second.findChildRuns(parentKey, parentRunId).size());
    }

    /** P2: JDBC partition discovery reaches an uncached non-default WAITING tenant. */
    @Test
    void jdbcPartitionDiscoveryIncludesUncachedWaitingTenant() {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource("");
        JdbcSessionStore store = JdbcTestSupport.store(dataSource);
        SessionKey key = new SessionKey("tenant-uncached", "user-uncached", "expiring-session");
        JdbcApprovalTestFixtures.suspend(
                store, key, "batch-uncached", "run-uncached", 1, T0.plusSeconds(60));

        List<SessionSnapshot> partitions = store.listAllSessions(10, 0);
        assertTrue(partitions.stream().anyMatch(snapshot -> snapshot.key().equals(key)));
        List<io.github.kongweiguang.ja.agent.domain.session.ExpiredApprovalRef> expired =
                store.findExpiredApprovals(
                        key.tenantId(), key.userId(), T0.plusSeconds(120), 10);
        assertEquals(1, expired.size());
        assertEquals(key, expired.getFirst().sessionKey());
    }

    /** Wraps an H2 data source so connections report no active schema for fail-closed validation. */
    private static DataSource withoutSchema(DataSource delegate) {
        return new DataSource() {
            @Override
            public Connection getConnection() throws SQLException {
                return withoutSchema(delegate.getConnection());
            }

            @Override
            public Connection getConnection(String username, String password)
                    throws SQLException {
                return withoutSchema(delegate.getConnection(username, password));
            }

            @Override
            public PrintWriter getLogWriter() throws SQLException {
                return delegate.getLogWriter();
            }

            @Override
            public void setLogWriter(PrintWriter out) throws SQLException {
                delegate.setLogWriter(out);
            }

            @Override
            public void setLoginTimeout(int seconds) throws SQLException {
                delegate.setLoginTimeout(seconds);
            }

            @Override
            public int getLoginTimeout() throws SQLException {
                return delegate.getLoginTimeout();
            }

            @Override
            public Logger getParentLogger() {
                return Logger.getGlobal();
            }

            @Override
            public <T> T unwrap(Class<T> iface) throws SQLException {
                throw new SQLException("Connection wrapper does not support unwrap");
            }

            @Override
            public boolean isWrapperFor(Class<?> iface) {
                return false;
            }
        };
    }

    /** Returns a connection proxy that reports a null active schema while delegating all JDBC work. */
    private static Connection withoutSchema(Connection delegate) {
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[] {Connection.class},
                (proxy, method, args) -> {
                    if ("getSchema".equals(method.getName())) {
                        return null;
                    }
                    if ("equals".equals(method.getName())) {
                        return proxy == args[0];
                    }
                    if ("hashCode".equals(method.getName())) {
                        return System.identityHashCode(proxy);
                    }
                    if ("toString".equals(method.getName())) {
                        return "ConnectionWithoutSchema";
                    }
                    try {
                        return method.invoke(delegate, args);
                    } catch (InvocationTargetException error) {
                        throw error.getCause();
                    }
                });
    }

    /** Builds one accepted durable run record for startRun ownership tests. */
    private static StoredRun acceptedRun(SessionKey key, String runId, String firstEntryId) {
        return new StoredRun(
                key,
                runId,
                RunState.ACCEPTED,
                0L,
                firstEntryId,
                null,
                0,
                Usage.ZERO,
                Duration.ZERO,
                null,
                null,
                null,
                null,
                0,
                null,
                null,
                T0,
                T0,
                null);
    }

    /** Builds one prepared child aggregate for the two-store admission race. */
    private static ChildRunAdmission jdbcChildAdmission(
            SessionKey parentKey,
            String parentRunId,
            String childSessionId,
            String childRunId,
            Instant now) {
        SessionKey childKey = new SessionKey(
                parentKey.tenantId(), parentKey.userId(), childSessionId);
        InitialContextSeed seed = new InitialContextSeed(
                parentKey, parentRunId, 0L, null, List.of(), null, 1, now);
        StoredRun initialRun = new StoredRun(
                childKey,
                childRunId,
                RunState.ACCEPTED,
                0L,
                null,
                null,
                0,
                Usage.ZERO,
                Duration.ZERO,
                null,
                null,
                parentKey.sessionId(),
                parentRunId,
                1,
                null,
                null,
                now,
                now,
                null);
        return ChildRunAdmission.prepare(
                parentKey,
                parentRunId,
                1,
                childKey,
                "child",
                Map.of(),
                seed,
                List.of(),
                List.of(UserMessage.text("child task")),
                initialRun,
                "op-" + childRunId,
                "owner-" + childSessionId,
                now.plusSeconds(3600),
                now,
                ChildRunAdmission::decodeBase64);
    }

    /** Reads one persisted attachment ownership row to prove exact entry/block mapping. */
    private static void assertAttachmentLocation(
            JdbcDataSource dataSource,
            SessionKey key,
            String attachmentId,
            String entryId,
            int blockIndex) throws SQLException {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT entry_id, block_index FROM ja_session_attachment "
                                + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? "
                                + "AND attachment_id = ?")) {
            statement.setString(1, key.tenantId());
            statement.setString(2, key.userId());
            statement.setString(3, key.sessionId());
            statement.setString(4, attachmentId);
            try (ResultSet row = statement.executeQuery()) {
                assertTrue(row.next());
                assertEquals(entryId, row.getString("entry_id"));
                assertEquals(blockIndex, row.getInt("block_index"));
            }
        }
    }

    /** Asserts invalid batch closure input carries the dedicated invalid-argument category. */
    private static void assertInvalid(org.junit.jupiter.api.function.Executable executable) {
        JaException error = assertThrows(JaException.class, executable);
        assertEquals(JaErrorCode.INVALID_ARGUMENT, error.errorCode(), error.getMessage());
    }

    /** Asserts an approval lifecycle conflict carries the dedicated APPROVAL_CONFLICT category. */
    private static void assertConflict(org.junit.jupiter.api.function.Executable executable) {
        JaException error = assertThrows(JaException.class, executable);
        assertEquals(JaErrorCode.APPROVAL_CONFLICT, error.errorCode(), error.getMessage());
    }
}
