/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.infrastructure.store;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchView;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalDecision;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalResolution;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalSubmission;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalView;
import io.github.kongweiguang.ja.agent.domain.approval.RunContinuation;
import io.github.kongweiguang.ja.agent.domain.approval.SuspendedToolBatch;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.ApprovalClaim;
import io.github.kongweiguang.ja.agent.domain.session.AttachmentRef;
import io.github.kongweiguang.ja.agent.domain.session.DecisionWriteResult;
import io.github.kongweiguang.ja.agent.domain.session.EntryBatch;
import io.github.kongweiguang.ja.agent.domain.session.OperationKeys;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.domain.session.SessionStore;
import io.github.kongweiguang.ja.agent.domain.session.StoredApprovalBatch;
import io.github.kongweiguang.ja.agent.domain.session.StoredAttachment;
import io.github.kongweiguang.ja.agent.domain.session.StoredRun;
import io.github.kongweiguang.ja.agent.domain.subrun.InitialContextSeed;
import io.github.kongweiguang.ja.ai.domain.model.DocumentContent;
import io.github.kongweiguang.ja.ai.domain.model.ImageContent;
import io.github.kongweiguang.ja.ai.domain.model.MediaModality;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies suspended approval state, frozen continuation, decisions, and resume survive JSONL restart.
 *
 * @author kongweiguang
 */
class JsonlApprovalRestartTest {
    private static final Instant T0 = StoreTestFixtures.T0;

    /** Regression #12: queued attachments persist as scoped refs, never inline Base64 in JSONL. */
    @Test
    void suspendedQueueAttachmentsPersistAsScopedReferences(@TempDir Path directory) throws Exception {
        Path root = directory.resolve("queue-attachments");
        JsonlSessionStore store = new JsonlSessionStore(root);
        SessionKey key = new SessionKey("tenant-a", "user-a", "queue-attachments");
        store.createSession(key, "queue", java.util.Map.of());
        SessionEntry userEntry = StoreTestFixtures.messageEntry("user-1", key, null, 1L, "hello", T0);
        store.appendEntries(key, 0L, null, List.of(userEntry));
        String assistantId = "assistant-1";
        SessionEntry assistantEntry = StoreTestFixtures.messageEntry(
                assistantId, key, userEntry.id(), 2L, "calling tool", T0.plusSeconds(1));
        String png = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=";
        RunContinuation continuation = new RunContinuation(
                "run-queue",
                "op-queue",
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
                List.of(new UserMessage(
                        List.of(TextContent.of("look"), new ImageContent(png, "image/png")),
                        T0.plusSeconds(2))),
                List.of());
        SuspendedToolBatch batch = StoreTestFixtures.suspendedBatch(
                key,
                "batch-queue",
                assistantId,
                2L,
                assistantId,
                "run-queue",
                1,
                T0.plusSeconds(3600),
                continuation);
        store.suspendBatch(key, 1L, userEntry.id(), assistantEntry, batch);

        Path sessionFile;
        try (var files = Files.walk(root)) {
            sessionFile = files.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".jsonl"))
                    .findFirst()
                    .orElseThrow();
        }
        String jsonl = Files.readString(sessionFile);
        assertFalse(jsonl.contains("base64Data"));
        assertTrue(jsonl.contains("\"type\":\"attachment\""));

        JsonlSessionStore reopened = new JsonlSessionStore(root);
        StoredApprovalBatch restored = reopened.findOpenBatch(key).orElseThrow();
        UserMessage restoredSteering =
                restored.batch().continuation().pendingSteering().getFirst();
        ImageContent restoredImage = restoredSteering.content().stream()
                .filter(ImageContent.class::isInstance)
                .map(ImageContent.class::cast)
                .findFirst()
                .orElseThrow();
        assertEquals(png, restoredImage.base64Data());
        try (var files = Files.walk(root)) {
            assertEquals(1, files.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".bin"))
                    .count());
        }

        // Subsequent decision/claim/completion lines must keep refs externalized and reuse payloads.
        String approvalId = StoreTestFixtures.approvalId("batch-queue", 0);
        reopened.recordDecision(
                key,
                new ApprovalSubmission(approvalId, 2L, ApprovalDecision.APPROVE, "ok"),
                "alice",
                T0.plusSeconds(10));
        StoredApprovalBatch ready = reopened.findBatch(key, "batch-queue").orElseThrow();
        ApprovalClaim claim = reopened.claimReadyBatch(
                        key, "batch-queue", ready.batchVersion(), "claim-queue", T0.plusSeconds(20))
                .orElseThrow();
        SessionEntry toolResult = toolResultEntry(
                "tool-queue",
                key,
                assistantId,
                3L,
                "call-batch-queue-1",
                "refund_order",
                "ok",
                false,
                T0.plusSeconds(30));
        reopened.completeBatch(key, claim, EntryBatch.single(toolResult));

        String jsonlAfterCompletion = Files.readString(sessionFile);
        assertFalse(jsonlAfterCompletion.contains("base64Data"));
        JsonlSessionStore finalReopen = new JsonlSessionStore(root);
        StoredApprovalBatch completed = finalReopen.findBatch(key, "batch-queue").orElseThrow();
        assertEquals(ApprovalBatchStatus.COMPLETED, completed.state());
        ImageContent completedImage = completed.batch().continuation().pendingSteering().getFirst()
                .content().stream()
                .filter(ImageContent.class::isInstance)
                .map(ImageContent.class::cast)
                .findFirst()
                .orElseThrow();
        assertEquals(png, completedImage.base64Data());
        try (var files = Files.walk(root)) {
            assertEquals(1, files.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".bin"))
                    .count());
        }
    }

    /** Suspends a two-approval batch, restarts after one decision, and resumes to tool completion. */
    @Test
    void suspendDecideOneOfTwoReopenAndResume(@TempDir Path directory) {
        Path root = directory.resolve("store");
        JsonlSessionStore store = new JsonlSessionStore(root);
        SessionKey key = new SessionKey("tenant-a", "user-a", "restart-session");
        store.createSession(key, "restart", java.util.Map.of("origin", "restart-test"));
        SessionEntry userEntry = StoreTestFixtures.messageEntry(
                "user-1", key, null, 1L, "hello", T0);
        store.appendEntries(key, 0L, null, List.of(userEntry));
        String assistantId = "assistant-1";
        SessionEntry assistantEntry = StoreTestFixtures.messageEntry(
                assistantId, key, userEntry.id(), 2L, "calling tool", T0.plusSeconds(1));
        RunContinuation continuation = new RunContinuation(
                "run-restart",
                "op-restart",
                "user-1",
                2,
                new Usage(10, 20, 3, 4, 5, 30),
                Duration.ofMillis(1234),
                "route-fingerprint",
                ThinkingLevel.MEDIUM,
                "contract-1",
                "f".repeat(64),
                1,
                2,
                List.of(StoreTestFixtures.textMessage("steer", T0.plusSeconds(2))),
                List.of(StoreTestFixtures.textMessage("follow", T0.plusSeconds(3))));
        SuspendedToolBatch batch = StoreTestFixtures.suspendedBatch(
                key,
                "batch-restart",
                assistantId,
                2L,
                assistantId,
                "run-restart",
                2,
                T0.plusSeconds(3600),
                continuation);

        SessionSnapshot suspended = store.suspendBatch(key, 1L, userEntry.id(), assistantEntry, batch);
        assertEquals(2L, suspended.version());
        assertEquals(assistantId, suspended.tipEntryId());

        JsonlSessionStore firstRestart = new JsonlSessionStore(root);
        assertEquals(suspended, firstRestart.findSession(key).orElseThrow());
        assertEquals(2, firstRestart.loadEntries(key).size());
        StoredApprovalBatch reopenedBatch = firstRestart.findOpenBatch(key).orElseThrow();
        assertEquals(batch, reopenedBatch.batch());
        assertEquals(continuation, reopenedBatch.batch().continuation());
        assertEquals(1, reopenedBatch.batch().continuation().pendingSteering().size());
        assertEquals(1, reopenedBatch.batch().continuation().pendingFollowUps().size());
        assertEquals(0L, reopenedBatch.batchVersion());
        assertNull(reopenedBatch.claimId());
        assertAllPending(reopenedBatch);

        DecisionWriteResult firstDecision = firstRestart.recordDecision(
                key,
                new ApprovalSubmission(
                        StoreTestFixtures.approvalId("batch-restart", 0),
                        2L,
                        ApprovalDecision.APPROVE,
                        "ok"),
                "alice",
                T0.plusSeconds(10));
        assertFalse(firstDecision.duplicate());
        assertFalse(firstDecision.ready());
        ApprovalBatchView firstView = firstDecision.batch();
        assertEquals(1L, firstView.batchVersion());
        assertEquals(ApprovalStatus.APPROVED, approvalView(firstView.approvals(), 0).status());
        assertEquals("alice", approvalView(firstView.approvals(), 0).resolution().decidedBy());

        JsonlSessionStore secondRestart = new JsonlSessionStore(root);
        StoredApprovalBatch afterOne = secondRestart.findBatch(key, "batch-restart").orElseThrow();
        assertEquals(io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchStatus.WAITING, afterOne.state());
        assertEquals(1L, afterOne.batchVersion());
        ApprovalView first = afterOne.approvals().getFirst();
        assertEquals(ApprovalStatus.APPROVED, first.status());
        assertNotNull(first.resolution());
        assertEquals(ApprovalDecision.APPROVE, first.resolution().decision());
        assertEquals("alice", first.resolution().decidedBy());
        assertEquals("ok", first.resolution().reason());
        assertEquals(T0.plusSeconds(10), first.resolution().decidedAt());
        ApprovalView second = afterOne.approvals().get(1);
        assertEquals(ApprovalStatus.PENDING, second.status());
        assertNull(second.resolution());
        assertEquals(batch, afterOne.batch());
        assertEquals(continuation, afterOne.batch().continuation());
        assertEquals(2L, secondRestart.findSession(key).orElseThrow().version());
        assertEquals(
                "steer",
                ((io.github.kongweiguang.ja.ai.domain.model.TextContent)
                                continuation.pendingSteering().getFirst().content().getFirst())
                        .text());

        DecisionWriteResult secondDecision = secondRestart.recordDecision(
                key,
                new ApprovalSubmission(
                        StoreTestFixtures.approvalId("batch-restart", 1),
                        2L,
                        ApprovalDecision.DENY,
                        "not allowed"),
                "bob",
                T0.plusSeconds(20));
        assertFalse(secondDecision.duplicate());
        assertTrue(secondDecision.ready());
        assertEquals(2L, secondDecision.batch().batchVersion());

        JsonlSessionStore thirdRestart = new JsonlSessionStore(root);
        StoredApprovalBatch ready = thirdRestart.findBatch(key, "batch-restart").orElseThrow();
        assertEquals(
                io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchStatus.READY, ready.state());
        assertEquals(2L, ready.batchVersion());
        assertEquals(ApprovalStatus.APPROVED, ready.approvals().get(0).status());
        assertEquals(ApprovalStatus.DENIED, ready.approvals().get(1).status());
        assertEquals(continuation, ready.batch().continuation());

        ApprovalClaim claim = thirdRestart.claimReadyBatch(
                        key, "batch-restart", 2L, "claim-restart", T0.plusSeconds(30))
                .orElseThrow();
        assertEquals("claim-restart", claim.claimId());
        assertEquals(3L, claim.batchVersion());
        assertEquals(batch, claim.batch());
        assertEquals(
                List.of(
                        StoreTestFixtures.approvalId("batch-restart", 0),
                        StoreTestFixtures.approvalId("batch-restart", 1)),
                claim.resolutions().stream().map(ApprovalResolution::approvalId).toList());
        assertEquals(
                List.of(ApprovalDecision.APPROVE, ApprovalDecision.DENY),
                claim.resolutions().stream().map(ApprovalResolution::decision).toList());

        JsonlSessionStore fourthRestart = new JsonlSessionStore(root);
        StoredApprovalBatch executing = fourthRestart.findBatch(key, "batch-restart").orElseThrow();
        assertEquals(
                io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchStatus.EXECUTING,
                executing.state());
        assertEquals(3L, executing.batchVersion());
        assertEquals("claim-restart", executing.claimId());
        assertEquals(continuation, executing.batch().continuation());

        SessionEntry tool1 = toolResultEntry(
                "tool-1",
                key,
                assistantId,
                3L,
                "call-batch-restart-1",
                "refund_order",
                "tool-result-1",
                false,
                T0.plusSeconds(40));
        SessionEntry tool2 = toolResultEntry(
                "tool-2",
                key,
                "tool-1",
                4L,
                "call-batch-restart-2",
                "refund_order",
                "tool-result-2",
                true,
                T0.plusSeconds(41));
        byte[] resultBytes = "tool-result-attachment".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        StoredAttachment toolAttachment = StoreTestFixtures.attachment(
                "tool-att",
                MediaModality.IMAGE,
                "image/png",
                null,
                resultBytes);
        SessionSnapshot completed = fourthRestart.completeBatch(
                key, claim, new EntryBatch(List.of(tool1, tool2), List.of(toolAttachment)));
        assertEquals(4L, completed.version());
        assertEquals("tool-2", completed.tipEntryId());

        JsonlSessionStore fifthRestart = new JsonlSessionStore(root);
        assertEquals(completed, fifthRestart.findSession(key).orElseThrow());
        assertEquals(4, fifthRestart.loadEntries(key).size());
        StoredApprovalBatch finished = fifthRestart.findBatch(key, "batch-restart").orElseThrow();
        assertEquals(
                io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchStatus.COMPLETED,
                finished.state());
        assertEquals(4L, finished.batchVersion());
        assertEquals("claim-restart", finished.claimId());
        assertTrue(fifthRestart.findOpenBatch(key).isEmpty());
        AttachmentRef reference = toolAttachment.reference();
        StoredAttachment recoveredAttachment =
                fifthRestart.findAttachment(key, "tool-att").orElseThrow();
        assertEquals(reference, recoveredAttachment.reference());
        assertArrayEquals(resultBytes, recoveredAttachment.content());
    }

    /** Verifies run start/finish records, completion markers, and seeded session state survive restart. */
    @Test
    void runLifecycleAndSeededSessionSurviveRestart(@TempDir Path directory) {
        Path root = directory.resolve("store");
        JsonlSessionStore store = new JsonlSessionStore(root);
        SessionKey key = new SessionKey("tenant-a", "user-a", "run-restart");
        store.createSession(key, "run", java.util.Map.of());
        SessionEntry firstEntry = StoreTestFixtures.messageEntry("e1", key, null, 1L, "start", T0);
        byte[] runBytes = "run-attachment".getBytes(StandardCharsets.UTF_8);
        StoredAttachment runAttachment = StoreTestFixtures.attachment(
                "run-att", MediaModality.IMAGE, "image/png", null, runBytes);
        StoredRun initialRun = new StoredRun(
                key,
                "run-1",
                RunState.ACCEPTED,
                0L,
                "e1",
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
        SessionStore.OperationAppendResult started = store.startRun(
                key,
                0L,
                null,
                new EntryBatch(List.of(firstEntry), List.of(runAttachment)),
                initialRun,
                "op-run");
        assertEquals("run-1", started.runId());

        JsonlSessionStore reopened = new JsonlSessionStore(root);
        assertEquals(initialRun, reopened.findRun(key, "run-1").orElseThrow());
        assertArrayEquals(
                runBytes,
                reopened.findAttachment(key, "run-att").orElseThrow().content());
        assertTrue(reopened.findRun(new SessionKey("tenant-b", "user-a", "run-restart"), "run-1").isEmpty());

        SessionEntry finalEntry = StoreTestFixtures.messageEntry(
                "e2", key, "e1", 2L, "done", T0.plusSeconds(1));
        StoredRun terminalRun = new StoredRun(
                key,
                "run-1",
                RunState.COMPLETED,
                1L,
                "e1",
                "e2",
                1,
                new Usage(1, 2, 0, 0, 0, 3),
                Duration.ofMillis(50),
                null,
                null,
                null,
                null,
                0,
                null,
                null,
                T0,
                T0.plusSeconds(1),
                T0.plusSeconds(2));
        SessionSnapshot finished = reopened.finishRun(
                key, 1L, "e1", EntryBatch.single(finalEntry), terminalRun, "op-run");

        JsonlSessionStore afterFinish = new JsonlSessionStore(root);
        assertEquals(finished, afterFinish.findSession(key).orElseThrow());
        assertEquals(terminalRun, afterFinish.findRun(key, "run-1").orElseThrow());
        assertEquals(Optional.of("run-1"), afterFinish.findRunIdByOperationKey(key, "op-run"));
        assertEquals(
                Optional.of("run-1"),
                afterFinish.findRunIdByOperationKey(key, OperationKeys.completedKey("op-run")));
        assertEquals(
                finished,
                afterFinish.finishRun(
                        key, 1L, "e1", EntryBatch.single(finalEntry), terminalRun, "op-run"));

        SessionKey childKey = new SessionKey("tenant-a", "user-a", "seeded-restart");
        byte[] seededBytes = "seeded-attachment".getBytes(StandardCharsets.UTF_8);
        DocumentContent inheritedAttachment = new DocumentContent(
                java.util.Base64.getEncoder().encodeToString(seededBytes),
                "application/pdf",
                "seed.pdf");
        InitialContextSeed seed = new InitialContextSeed(
                key,
                "run-1",
                2L,
                "e2",
                List.of(new UserMessage(
                        List.of(TextContent.of("inherited"), inheritedAttachment), T0)),
                null,
                1,
                T0.plusSeconds(3));
        StoredAttachment seededAttachment = StoreTestFixtures.attachment(
                "seed-att", MediaModality.PDF, "application/pdf", "seed.pdf", seededBytes);
        SessionSnapshot seeded = afterFinish.createSeededSession(
                childKey, "Child", java.util.Map.of("origin", "seed"), seed, List.of(seededAttachment));

        JsonlSessionStore afterSeed = new JsonlSessionStore(root);
        assertEquals(seeded, afterSeed.findSession(childKey).orElseThrow());
        assertEquals(2, afterSeed.loadEntries(childKey).size());
        assertArrayEquals(
                seededBytes,
                afterSeed.findAttachment(childKey, "seed-att").orElseThrow().content());
    }

    /** Builds one canonical tool-result message entry in original call order. */
    private static SessionEntry toolResultEntry(
            String id,
            SessionKey key,
            String parentId,
            long revision,
            String toolCallId,
            String toolName,
            String text,
            boolean isError,
            Instant createdAt) {
        ToolResultMessage message = new ToolResultMessage(
                toolCallId,
                toolName,
                List.of(TextContent.of(text)),
                isError,
                createdAt,
                Duration.ZERO);
        return SessionEntry.message(id, key.sessionId(), parentId, revision, message, createdAt);
    }

    /** Asserts every approval view in a freshly suspended batch starts pending without resolution. */
    private static void assertAllPending(StoredApprovalBatch batch) {
        assertEquals(2, batch.approvals().size());
        for (ApprovalView view : batch.approvals()) {
            assertEquals(ApprovalStatus.PENDING, view.status());
            assertNull(view.resolution());
        }
    }

    /** Finds one approval view by original approval index. */
    private static ApprovalView approvalView(List<ApprovalView> views, int index) {
        return views.get(index);
    }
}
