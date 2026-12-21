/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.store.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalDecision;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalRequest;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalSubmission;
import io.github.kongweiguang.ja.agent.domain.approval.FrozenCallDisposition;
import io.github.kongweiguang.ja.agent.domain.approval.FrozenToolCall;
import io.github.kongweiguang.ja.agent.domain.approval.RunContinuation;
import io.github.kongweiguang.ja.agent.domain.approval.SuspendedToolBatch;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.ApprovalClaim;
import io.github.kongweiguang.ja.agent.domain.session.EntryBatch;
import io.github.kongweiguang.ja.agent.domain.session.EntryType;
import io.github.kongweiguang.ja.agent.domain.session.MessageCodec;
import io.github.kongweiguang.ja.agent.domain.session.OperationKeys;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.domain.session.StoredApprovalBatch;
import io.github.kongweiguang.ja.agent.domain.session.StoredAttachment;
import io.github.kongweiguang.ja.agent.domain.session.StoredRun;
import io.github.kongweiguang.ja.agent.domain.subrun.InitialContextSeed;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.ai.domain.json.JsonNumber;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.DocumentContent;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Exercises full run recovery from startRun through suspended approval, execution, finish, and
 * seeded child sessions.
 *
 * @author kongweiguang
 */
class JdbcRunRecoveryTest {
    /** A complete run lifecycle preserves exact recovery fields, terminal entry, and child runs. */
    @ParameterizedTest
    @ValueSource(strings = {"", ";MODE=PostgreSQL"})
    void startSuspendDecideClaimCompleteFinishAndSeedChildRun(String mode)
            throws SQLException {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource(mode);
        JdbcSessionStore store = JdbcTestSupport.store(dataSource);
        SessionKey parentKey = new SessionKey("tenant-a", "user-a", "parent-run");
        store.createSession(parentKey, "parent", Map.of());
        Instant t0 = JdbcApprovalTestFixtures.T0;
        String runId = "run-main";
        String operationKey = "op-main";
        Usage initialUsage = new Usage(4, 2, 0, 0, 0, 6);
        StoredRun initialRun = new StoredRun(
                parentKey,
                runId,
                RunState.ACCEPTED,
                0L,
                "u1",
                null,
                0,
                initialUsage,
                Duration.ZERO,
                "contract-1",
                "a".repeat(64),
                null,
                null,
                0,
                null,
                null,
                t0,
                t0,
                null);
        SessionEntry userEntry = JdbcApprovalTestFixtures.messageEntry(
                "u1", parentKey, null, 1, "analyse order", t0);
        StoredAttachment userAttachment =
                JdbcApprovalTestFixtures.imageAttachment("run-att-1", new byte[] {1, 2, 3});
        SessionStoreResult started = new SessionStoreResult(store.startRun(
                parentKey,
                0L,
                null,
                new EntryBatch(List.of(userEntry), List.of(userAttachment)),
                initialRun,
                operationKey));
        assertEquals("run-main", started.result().runId());
        assertEquals(1L, started.result().snapshot().version());
        assertEquals(Optional.of(initialRun), store.findRun(parentKey, runId));
        assertArrayEquals(
                new byte[] {1, 2, 3},
                store.findAttachment(parentKey, "run-att-1").orElseThrow().content());

        SessionEntry assistantEntry = JdbcApprovalTestFixtures.messageEntry(
                "a1", parentKey, "u1", 2, "assistant calls tools", t0.plusSeconds(1));
        String batchId = "batch-main";
        String approvalId = batchId + "-approval-1";
        JsonObject refundArguments = JsonObject.builder().put("orderId", "O-1").build();
        ApprovalRequest approval = new ApprovalRequest(
                approvalId,
                batchId,
                parentKey,
                runId,
                0,
                1,
                "c1",
                "refund_order",
                refundArguments,
                "requires approval",
                2L,
                "a1",
                t0.plusSeconds(1),
                t0.plusSeconds(3601));
        List<FrozenToolCall> calls = List.of(
                new FrozenToolCall(
                        0,
                        ToolCall.of("c0", "read_order", refundArguments),
                        refundArguments,
                        FrozenCallDisposition.ALLOW,
                        null,
                        null,
                        "fp-read",
                        "rev-read"),
                new FrozenToolCall(
                        1,
                        ToolCall.of("c1", "refund_order", refundArguments),
                        refundArguments,
                        FrozenCallDisposition.REQUIRE_APPROVAL,
                        approvalId,
                        null,
                        "fp-refund",
                        "rev-refund"),
                new FrozenToolCall(
                        2,
                        ToolCall.of("c2", "delete_invoice", refundArguments),
                        refundArguments,
                        FrozenCallDisposition.IMMEDIATE_ERROR,
                        null,
                        ToolResult.error("Unknown tool: delete_invoice"),
                        "fp-delete",
                        "rev-delete"));
        RunContinuation continuation = new RunContinuation(
                runId,
                operationKey,
                "u1",
                1,
                initialUsage,
                Duration.ofMillis(120),
                "route-fp",
                ThinkingLevel.OFF,
                "contract-1",
                "a".repeat(64),
                0,
                0,
                List.of(new UserMessage(
                        List.of(TextContent.of("steer")),
                        t0.plusSeconds(1))),
                List.of(new UserMessage(
                        List.of(TextContent.of("follow")),
                        t0.plusSeconds(1))));
        SuspendedToolBatch suspendedBatch = new SuspendedToolBatch(
                batchId,
                parentKey,
                "a1",
                2L,
                "a1",
                "policy-v1",
                continuation,
                calls,
                List.of(approval),
                t0.plusSeconds(1));
        SessionSnapshot suspendedSnapshot =
                store.suspendBatch(parentKey, 1L, "u1", assistantEntry, suspendedBatch);
        assertEquals(2L, suspendedSnapshot.version());
        assertEquals("a1", suspendedSnapshot.tipEntryId());

        StoredRun waitingRun = store.findRun(parentKey, runId).orElseThrow();
        assertEquals(RunState.WAITING_APPROVAL, waitingRun.state());
        assertEquals("u1", waitingRun.firstEntryId());
        StoredApprovalBatch open = store.findOpenBatch(parentKey).orElseThrow();
        assertEquals(suspendedBatch, open.batch());
        assertEquals(ApprovalBatchStatus.WAITING, open.state());
        assertEquals(0L, open.batchVersion());

        var decided = store.recordDecision(
                parentKey,
                new ApprovalSubmission(approvalId, 2L, ApprovalDecision.APPROVE, "ok"),
                "reviewer-1",
                t0.plusSeconds(10));
        assertTrue(decided.ready());
        assertEquals(ApprovalBatchStatus.READY, store.findBatch(parentKey, batchId).orElseThrow().state());

        ApprovalClaim claim = store.claimReadyBatch(
                        parentKey,
                        batchId,
                        1L,
                        "claim-main",
                        t0.plusSeconds(20))
                .orElseThrow();
        assertEquals(2L, claim.batchVersion());
        assertEquals(suspendedBatch, claim.batch());
        assertEquals(1, claim.resolutions().size());
        assertEquals(ApprovalDecision.APPROVE, claim.resolutions().getFirst().decision());
        assertEquals(RunState.RUNNING, store.findRun(parentKey, runId).orElseThrow().state());

        SessionEntry tool1 = JdbcApprovalTestFixtures.toolResultEntry(
                "tool-1", parentKey, "a1", 3, "c0", "read_order", false, t0.plusSeconds(30));
        SessionEntry tool2 = JdbcApprovalTestFixtures.toolResultEntry(
                "tool-2", parentKey, "tool-1", 4, "c1", "refund_order", false, t0.plusSeconds(31));
        SessionEntry tool3 = JdbcApprovalTestFixtures.toolResultEntry(
                "tool-3", parentKey, "tool-2", 5, "c2", "delete_invoice", true, t0.plusSeconds(32));
        StoredAttachment toolAttachment =
                JdbcApprovalTestFixtures.imageAttachment("tool-att", new byte[] {9, 8, 7});
        SessionSnapshot completed = store.completeBatch(
                parentKey,
                claim,
                new EntryBatch(
                        List.of(tool1, tool2, tool3), List.of(toolAttachment)));
        assertEquals(5L, completed.version());
        assertEquals("tool-3", completed.tipEntryId());
        StoredApprovalBatch completedBatch = store.findBatch(parentKey, batchId).orElseThrow();
        assertEquals(ApprovalBatchStatus.COMPLETED, completedBatch.state());
        assertEquals(3L, completedBatch.batchVersion());
        assertEquals(claim.claimId(), completedBatch.claimId());
        assertArrayEquals(
                new byte[] {9, 8, 7},
                store.findAttachment(parentKey, "tool-att").orElseThrow().content());

        SessionEntry finalAssistant = JdbcApprovalTestFixtures.messageEntry(
                "final-assistant",
                parentKey,
                "tool-3",
                6,
                "final answer",
                t0.plusSeconds(90));
        StoredAttachment finalAttachment = JdbcApprovalTestFixtures.pdfAttachment(
                "final-att", JdbcApprovalTestFixtures.utf8("%PDF-final"), "final.pdf");
        Usage finalUsage = new Usage(100, 50, 5, 6, 7, 150);
        Instant completedAt = t0.plusSeconds(91);
        StoredRun terminalRun = new StoredRun(
                parentKey,
                runId,
                RunState.COMPLETED,
                2L,
                "u1",
                "final-assistant",
                2,
                finalUsage,
                Duration.ofMillis(250),
                "contract-1",
                "a".repeat(64),
                null,
                null,
                0,
                null,
                null,
                t0,
                t0.plusSeconds(90),
                completedAt);
        SessionSnapshot finished = store.finishRun(
                parentKey,
                5L,
                "tool-3",
                new EntryBatch(List.of(finalAssistant), List.of(finalAttachment)),
                terminalRun,
                operationKey);
        assertEquals(6L, finished.version());
        assertEquals("final-assistant", finished.tipEntryId());
        assertEquals(Optional.of(terminalRun), store.findRun(parentKey, runId));
        assertEquals(
                Optional.of(runId),
                store.findRunIdByOperationKey(parentKey, OperationKeys.completedKey(operationKey)));
        assertEquals(Optional.of(runId), store.findRunIdByOperationKey(parentKey, operationKey));
        assertArrayEquals(
                JdbcApprovalTestFixtures.utf8("%PDF-final"),
                store.findAttachment(parentKey, "final-att").orElseThrow().content());
        SessionSnapshot retriedFinish = store.finishRun(
                parentKey,
                5L,
                "tool-3",
                new EntryBatch(List.of(finalAssistant), List.of(finalAttachment)),
                terminalRun,
                operationKey);
        assertEquals(finished, retriedFinish);
        assertEquals(6, store.loadEntries(parentKey).size());

        SessionKey childKey = new SessionKey("tenant-a", "user-a", "child-run");
        Instant capturedAt = t0.plusSeconds(100).plusNanos(987_654_321L);
        byte[] seedBytes = JdbcApprovalTestFixtures.utf8("seeded attachment");
        StoredAttachment seedAttachment =
                JdbcApprovalTestFixtures.pdfAttachment("seed-att", seedBytes, "seed.pdf");
        DocumentContent seedDocument = new DocumentContent(
                Base64.getEncoder().encodeToString(seedBytes), "application/pdf", "seed.pdf");
        UserMessage firstContext = new UserMessage(
                List.of(TextContent.of("context-1")),
                t0.plusSeconds(97));
        UserMessage secondContext = new UserMessage(
                List.of(TextContent.of("context-2"), seedDocument),
                t0.plusSeconds(98));
        InitialContextSeed seed = new InitialContextSeed(
                parentKey,
                runId,
                finished.version(),
                finished.tipEntryId(),
                List.of(firstContext, secondContext),
                "parent summary",
                1,
                capturedAt);
        SessionSnapshot seeded = store.createSeededSession(
                childKey, "child", Map.of("origin", "seed"), seed, List.of(seedAttachment));
        assertEquals(3L, seeded.version());
        List<SessionEntry> seededEntries = store.loadEntries(childKey);
        assertEquals(3, seededEntries.size());
        assertEquals(EntryType.MESSAGE, seededEntries.get(0).type());
        assertEquals(EntryType.MESSAGE, seededEntries.get(1).type());
        assertEquals(EntryType.CUSTOM, seededEntries.get(2).type());
        assertEquals(seededEntries.get(2).id(), seeded.tipEntryId());
        assertEquals(firstContext, MessageCodec.fromJson(seededEntries.get(0).payload()));
        UserMessage decodedSecondContext = (UserMessage) MessageCodec.fromJson(
                seededEntries.get(1).payload(),
                reference -> {
                    assertEquals(seedAttachment.reference(), reference);
                    return seedDocument;
                });
        assertEquals(secondContext, decodedSecondContext);
        assertNotEquals(seededEntries.get(0).id(), seededEntries.get(1).id());
        JsonObject sourceRecord = (JsonObject) seededEntries.get(2).payload();
        assertEquals("initial_context_seed", sourceRecord.getString("kind"));
        assertEquals(parentKey.sessionId(), sourceRecord.getString("parentSessionId"));
        assertEquals(runId, sourceRecord.getString("parentRunId"));
        assertEquals(6L, jsonLong(sourceRecord, "sourceSessionVersion"));
        assertEquals("final-assistant", sourceRecord.getString("sourceTipEntryId"));
        assertEquals(1L, jsonLong(sourceRecord, "depth"));
        assertEquals(
                seed.capturedAt(),
                Instant.parse(sourceRecord.getString("capturedAt")));
        assertArrayEquals(
                seedBytes,
                store.findAttachment(childKey, "seed-att").orElseThrow().content());

        StoredRun childRun = new StoredRun(
                childKey,
                "run-child",
                RunState.ACCEPTED,
                0L,
                "child-task",
                null,
                0,
                Usage.ZERO,
                Duration.ZERO,
                null,
                null,
                parentKey.sessionId(),
                runId,
                1,
                null,
                null,
                t0.plusSeconds(110),
                t0.plusSeconds(110),
                null);
        SessionStoreResult childStarted = new SessionStoreResult(store.startRun(
                childKey,
                seeded.version(),
                seeded.tipEntryId(),
                EntryBatch.single(JdbcApprovalTestFixtures.messageEntry(
                        "child-task",
                        childKey,
                        seeded.tipEntryId(),
                        seeded.version() + 1,
                        "child task",
                        t0.plusSeconds(111))),
                childRun,
                "op-child"));
        assertEquals("run-child", childStarted.result().runId());
        assertEquals(4L, childStarted.result().snapshot().version());
        assertEquals("child-task", childStarted.result().snapshot().tipEntryId());
        assertEquals(Optional.of(childRun), store.findRun(childKey, "run-child"));
        assertEquals(List.of(childRun), store.findChildRuns(parentKey, runId));
        assertTrue(store.findChildRuns(parentKey, "other-parent").isEmpty());
        assertTrue(store.findChildRuns(
                        new SessionKey("tenant-b", "user-a", parentKey.sessionId()), runId)
                .isEmpty());

        store.deleteSession(parentKey);
        assertTrue(store.findSession(parentKey).isEmpty());
        assertTrue(store.findAttachment(parentKey, "run-att-1").isEmpty());
        SessionSnapshot childSnapshot = store.findSession(childKey).orElseThrow();
        assertEquals(childKey, childSnapshot.key());
        assertEquals("child", childSnapshot.title());
        assertEquals(Map.of("origin", "seed"), childSnapshot.metadata());
        assertEquals(4, store.loadEntries(childKey).size());
        assertArrayEquals(
                seedBytes,
                store.findAttachment(childKey, "seed-att").orElseThrow().content());
        assertEquals(Optional.of(childRun), store.findRun(childKey, "run-child"));
        assertEquals(List.of(childRun), store.findChildRuns(parentKey, runId));

        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT COUNT(*) FROM ja_session_attachment WHERE tenant_id = ? "
                                + "AND user_id = ? AND session_id = ?");
                ResultSet row = executeQuery(statement, parentKey)) {
            assertTrue(row.next());
            assertEquals(0, row.getInt(1));
        }
        assertNull(store.findBatch(parentKey, batchId).orElse(null));
    }

    /** Executes a parameterized count query for parent attachment cleanup assertion. */
    private static ResultSet executeQuery(PreparedStatement statement, SessionKey key)
            throws SQLException {
        statement.setString(1, key.tenantId());
        statement.setString(2, key.userId());
        statement.setString(3, key.sessionId());
        return statement.executeQuery();
    }

    /** Reads one exact JSON integer field from a persisted source record. */
    private static long jsonLong(JsonObject object, String field) {
        return ((JsonNumber) object.get(field)).value().longValueExact();
    }

    /** Small wrapper keeping the started-run assertion readable. */
    private record SessionStoreResult(
            io.github.kongweiguang.ja.agent.domain.session.SessionStore.OperationAppendResult result) {
    }
}
