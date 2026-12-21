/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.store.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchView;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalDecision;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalRequest;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalResolution;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalSubmission;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalView;
import io.github.kongweiguang.ja.agent.domain.approval.FrozenCallDisposition;
import io.github.kongweiguang.ja.agent.domain.approval.FrozenToolCall;
import io.github.kongweiguang.ja.agent.domain.approval.RunContinuation;
import io.github.kongweiguang.ja.agent.domain.approval.SuspendedToolBatch;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.ApprovalClaim;
import io.github.kongweiguang.ja.agent.domain.session.AttachmentRef;
import io.github.kongweiguang.ja.agent.domain.session.DecisionWriteResult;
import io.github.kongweiguang.ja.agent.domain.session.EntryBatch;
import io.github.kongweiguang.ja.agent.domain.session.EntryType;
import io.github.kongweiguang.ja.agent.domain.session.ExpiredApprovalRef;
import io.github.kongweiguang.ja.agent.domain.session.MessageCodec;
import io.github.kongweiguang.ja.agent.domain.session.OperationKeys;
import io.github.kongweiguang.ja.agent.domain.session.SessionConflictException;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.domain.session.SessionStore;
import io.github.kongweiguang.ja.agent.domain.session.StoredApprovalBatch;
import io.github.kongweiguang.ja.agent.domain.session.StoredAttachment;
import io.github.kongweiguang.ja.agent.domain.session.StoredRun;
import io.github.kongweiguang.ja.agent.domain.subrun.InitialContextSeed;
import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonNumber;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.DocumentContent;
import io.github.kongweiguang.ja.ai.domain.model.MediaModality;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/**
 * Reusable contract matrix shared by every {@link SessionStore} implementation.
 *
 * <p>Concrete store tests extend this class and implement {@link #createStore()} to return a fresh,
 * isolated, fully initialized store for each test. The matrix defines atomic run lifecycle,
 * approval decisions, single-winner claiming, cancellation, expiry scanning, attachment batches,
 * open-batch guards, and seeded-session semantics consistently across memory, JSONL, and JDBC.
 *
 * @author kongweiguang
 */
abstract class JdbcApprovalContractSupport {
    private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
    private static final Instant T0_NANOS = Instant.parse("2026-01-01T00:00:00.123456789Z");

    private SessionStore contractStore;

    /** Creates a fresh isolated store for one test method, including schema setup when needed. */
    protected abstract SessionStore createStore();

    /** Initializes the contract store before every inherited test. */
    @BeforeEach
    void initializeApprovalContractStore() {
        contractStore = createStore();
    }

    /** Returns the fresh store created for the current test method. */
    protected final SessionStore store() {
        return contractStore;
    }

    /** Verifies appendBatch stores entries and attachments atomically and scopes lookups by key. */
    @Test
    void appendBatchStoresAttachmentsAtomicallyAndFindAttachmentIsTenantScoped() {
        SessionKey key = key("attachments");
        SessionKey otherTenant = new SessionKey("tenant-b", "user-a", "attachments");
        SessionKey otherSession = key("attachments-other");
        store().createSession(key, "session", Map.of());
        store().createSession(otherSession, "session", Map.of());
        byte[] imageBytes = {1, 2, 3, 4};
        byte[] pdfBytes = "%PDF-1.4".getBytes(StandardCharsets.UTF_8);
        StoredAttachment image = imageAttachment("att-image", imageBytes);
        StoredAttachment pdf = pdfAttachment("att-pdf", pdfBytes, "report.pdf");
        EntryBatch batch = new EntryBatch(
                List.of(messageEntry("e1", key, null, 1, "first", T0)),
                List.of(image, pdf));

        SessionSnapshot snapshot = store().appendBatch(key, 0L, null, batch);

        assertEquals(1L, snapshot.version());
        assertEquals("e1", snapshot.tipEntryId());
        assertEquals(1, store().loadEntries(key).size());
        StoredAttachment loadedImage = store().findAttachment(key, "att-image").orElseThrow();
        assertArrayEquals(imageBytes, loadedImage.content());
        assertEquals(image.reference(), loadedImage.reference());
        byte[] mutated = loadedImage.content();
        mutated[0] = 99;
        assertArrayEquals(imageBytes, store().findAttachment(key, "att-image").orElseThrow().content());
        assertEquals(pdf.reference(), store().findAttachment(key, "att-pdf").orElseThrow().reference());
        assertTrue(store().findAttachment(otherTenant, "att-image").isEmpty());
        assertTrue(store().findAttachment(otherSession, "att-image").isEmpty());
        assertTrue(store().findAttachment(key, "missing").isEmpty());
    }

    /** Verifies appendBatchWithOperation stores attachments and treats retries as read-only. */
    @Test
    void appendBatchWithOperationStoresAttachmentsAndRetriesIdempotently() {
        SessionKey key = key("batch-operation");
        store().createSession(key, "session", Map.of());
        byte[] bytes = {4, 3, 2, 1};
        StoredAttachment attachment = imageAttachment("op-att-1", bytes);
        EntryBatch firstBatch = new EntryBatch(
                List.of(messageEntry("op-e1", key, null, 1, "first", T0)),
                List.of(attachment));

        SessionStore.OperationAppendResult first =
                store().appendBatchWithOperation(key, 0L, null, firstBatch, "op-batch-1", "run-op-1");

        assertFalse(first.existingOperation());
        assertEquals("run-op-1", first.runId());
        assertEquals(1L, first.snapshot().version());
        assertEquals("op-e1", first.snapshot().tipEntryId());
        assertEquals(Optional.of("run-op-1"), store().findRunIdByOperationKey(key, "op-batch-1"));
        assertArrayEquals(bytes, store().findAttachment(key, "op-att-1").orElseThrow().content());

        EntryBatch retryBatch = new EntryBatch(
                List.of(messageEntry("op-e2", key, "op-e1", 2, "duplicate", T0)),
                List.of(imageAttachment("op-att-2", new byte[] {7})));
        SessionStore.OperationAppendResult retried =
                store().appendBatchWithOperation(key, 0L, null, retryBatch, "op-batch-1", "run-op-2");

        assertTrue(retried.existingOperation());
        assertEquals("run-op-1", retried.runId());
        assertEquals(first.snapshot(), retried.snapshot());
        assertEquals(1, store().loadEntries(key).size());
        assertTrue(store().findAttachment(key, "op-att-2").isEmpty());
    }

    /** Verifies startRun, findRun, finishRun idempotency, completion markers, and child-run queries. */
    @Test
    void startRunFinishRunAndFindChildRunsFollowAtomicLifecycle() {
        SessionKey key = key("runs");
        store().createSession(key, "session", Map.of());
        byte[] initialBytes = {1, 1, 1};
        EntryBatch initialBatch = new EntryBatch(
                List.of(messageEntry("e1", key, null, 1, "initial", T0)),
                List.of(imageAttachment("run-att-1", initialBytes)));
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
                T0_NANOS,
                T0_NANOS,
                null);

        SessionStore.OperationAppendResult started =
                store().startRun(key, 0L, null, initialBatch, initialRun, "op-run-1");

        assertFalse(started.existingOperation());
        assertEquals("run-1", started.runId());
        assertEquals(1L, started.snapshot().version());
        assertEquals("e1", started.snapshot().tipEntryId());
        assertEquals(Optional.of("run-1"), store().findRun(key, "run-1").map(StoredRun::runId));
        assertEquals(initialRun, store().findRun(key, "run-1").orElseThrow());
        assertEquals(Optional.of("run-1"), store().findRunIdByOperationKey(key, "op-run-1"));
        assertArrayEquals(initialBytes, store().findAttachment(key, "run-att-1").orElseThrow().content());
        assertTrue(store().findRun(new SessionKey("tenant-b", "user-a", "runs"), "run-1").isEmpty());

        EntryBatch duplicateBatch = EntryBatch.single(
                messageEntry("duplicate", key, "e1", 2, "must not append", T0));
        SessionStore.OperationAppendResult retriedStart =
                store().startRun(key, 0L, null, duplicateBatch, initialRun, "op-run-1");

        assertTrue(retriedStart.existingOperation());
        assertEquals("run-1", retriedStart.runId());
        assertEquals(started.snapshot(), retriedStart.snapshot());
        assertEquals(1, store().loadEntries(key).size());

        Instant completedAt = T0.plusSeconds(2);
        EntryBatch finalBatch = new EntryBatch(
                List.of(messageEntry("e2", key, "e1", 2, "final", T0.plusSeconds(1))),
                List.of(imageAttachment("run-att-2", new byte[] {2, 2, 2})));
        Usage usage = new Usage(10, 5, 1, 2, 3, 15);
        StoredRun terminalRun = new StoredRun(
                key,
                "run-1",
                RunState.COMPLETED,
                1L,
                "e1",
                "e2",
                1,
                usage,
                Duration.ofMillis(250),
                null,
                null,
                null,
                null,
                0,
                null,
                null,
                initialRun.createdAt(),
                T0.plusSeconds(1),
                completedAt);

        SessionSnapshot finished =
                store().finishRun(key, 1L, "e1", finalBatch, terminalRun, "op-run-1");

        assertEquals(2L, finished.version());
        assertEquals("e2", finished.tipEntryId());
        assertEquals(terminalRun, store().findRun(key, "run-1").orElseThrow());
        assertEquals(
                Optional.of("run-1"),
                store().findRunIdByOperationKey(key, OperationKeys.completedKey("op-run-1")));
        assertEquals(Optional.of("run-1"), store().findRunIdByOperationKey(key, "op-run-1"));
        assertArrayEquals(
                new byte[] {2, 2, 2},
                store().findAttachment(key, "run-att-2").orElseThrow().content());
        assertEquals(2, store().loadEntries(key).size());

        SessionSnapshot retriedFinish =
                store().finishRun(key, 1L, "e1", finalBatch, terminalRun, "op-run-1");

        assertEquals(finished, retriedFinish);
        assertEquals(2, store().loadEntries(key).size());

        SessionKey childKey = key("child-session");
        store().createSession(childKey, "child", Map.of());
        StoredRun childRun = childRun(
                childKey, "run-child-1", "child-e1", key.sessionId(), "run-1", T0.plusSeconds(3));
        store().startRun(
                childKey,
                0L,
                null,
                EntryBatch.single(messageEntry("child-e1", childKey, null, 1, "task", T0)),
                childRun,
                "op-child-1");

        SessionKey decoyChildKey = key("child-session-decoy");
        store().createSession(decoyChildKey, "child", Map.of());
        store().startRun(
                decoyChildKey,
                0L,
                null,
                EntryBatch.single(messageEntry("decoy-e1", decoyChildKey, null, 1, "task", T0)),
                childRun(
                        decoyChildKey,
                        "run-decoy",
                        "decoy-e1",
                        key.sessionId(),
                        "other-parent",
                        T0.plusSeconds(4)),
                "op-child-decoy");

        SessionKey otherTenantChildKey = new SessionKey("tenant-b", "user-a", "child-other-tenant");
        store().createSession(otherTenantChildKey, "child", Map.of());
        StoredRun otherTenantChild = childRun(
                otherTenantChildKey,
                "run-child-other-tenant",
                "other-tenant-e1",
                key.sessionId(),
                "run-1",
                T0.plusSeconds(5));
        store().startRun(
                otherTenantChildKey,
                0L,
                null,
                EntryBatch.single(messageEntry(
                        "other-tenant-e1", otherTenantChildKey, null, 1, "task", T0)),
                otherTenantChild,
                "op-child-other-tenant");

        assertEquals(List.of(childRun), store().findChildRuns(key, "run-1"));
        assertEquals(
                List.of(otherTenantChild),
                store().findChildRuns(
                        new SessionKey("tenant-b", "user-a", key.sessionId()), "run-1"));
        assertTrue(store().findChildRuns(key, "missing-parent").isEmpty());
    }

    /** Verifies suspendBatch atomicity, open-batch views, mutation guards, and rollback on CAS failure. */
    @Test
    void suspendBatchCommitsAtomicallyAndBlocksDirectSessionMutations() {
        Suspension suspension = suspend("suspended", "batch-open", 2, T0.plusSeconds(3600));
        SessionKey key = suspension.key();
        String assistantId = suspension.batch().assistantEntryId();

        StoredApprovalBatch stored = store().findOpenBatch(key).orElseThrow();
        assertEquals(suspension.batch(), stored.batch());
        assertEquals(ApprovalBatchStatus.WAITING, stored.state());
        assertEquals(0L, stored.batchVersion());
        assertNull(stored.claimId());
        assertEquals(2, stored.approvals().size());
        for (int index = 0; index < stored.approvals().size(); index++) {
            ApprovalView view = stored.approvals().get(index);
            assertEquals(suspension.batch().approvals().get(index), view.request());
            assertEquals(ApprovalStatus.PENDING, view.status());
            assertNull(view.resolution());
        }
        assertEquals(stored, store().findBatch(key, "batch-open").orElseThrow());
        assertTrue(store().findBatch(new SessionKey("tenant-b", "user-a", key.sessionId()), "batch-open")
                .isEmpty());
        assertEquals(2, store().loadEntries(key).size());
        assertEquals(2L, store().findSession(key).orElseThrow().version());
        assertEquals(assistantId, store().findSession(key).orElseThrow().tipEntryId());

        assertApprovalConflict(() -> store().appendEntries(
                key,
                2L,
                assistantId,
                List.of(messageEntry("blocked-1", key, assistantId, 3, "blocked", T0))));
        assertApprovalConflict(() -> store().appendBatch(
                key,
                2L,
                assistantId,
                EntryBatch.single(messageEntry("blocked-2", key, assistantId, 3, "blocked", T0))));
        assertApprovalConflict(() -> store().switchTip(key, 2L, suspension.userEntry().id()));
        assertApprovalConflict(() -> store().updateMetadata(key, 2L, "changed", Map.of("x", "y")));
        assertApprovalConflict(() -> store().deleteSession(key));

        assertEquals(suspension.snapshot(), store().findSession(key).orElseThrow());
        assertEquals(2, store().loadEntries(key).size());
        assertEquals(ApprovalBatchStatus.WAITING, store().findOpenBatch(key).orElseThrow().state());

        SessionKey rollbackKey = key("suspend-rollback");
        store().createSession(rollbackKey, "rollback", Map.of());
        SessionEntry userEntry = messageEntry("rollback-user", rollbackKey, null, 1, "user", T0);
        store().appendEntries(rollbackKey, 0L, null, List.of(userEntry));
        SessionEntry assistantEntry =
                messageEntry("rollback-assistant", rollbackKey, userEntry.id(), 2, "assistant", T0);
        SuspendedToolBatch rollbackBatch = suspendedBatch(
                rollbackKey,
                "batch-rollback",
                assistantEntry.id(),
                2L,
                assistantEntry.id(),
                "run-rollback",
                1,
                T0.plusSeconds(3600));

        assertThrows(
                SessionConflictException.class,
                () -> store().suspendBatch(
                        rollbackKey, 1L, "wrong-tip", assistantEntry, rollbackBatch));

        assertTrue(store().findOpenBatch(rollbackKey).isEmpty());
        assertTrue(store().findSession(rollbackKey).isPresent());
        assertEquals(1L, store().findSession(rollbackKey).orElseThrow().version());
        assertEquals(1, store().loadEntries(rollbackKey).size());
    }

    /** Verifies decision CAS, duplicate idempotency, conflicts, and expiry behavior. */
    @Test
    void recordDecisionEnforcesCasIdempotencyConflictAndExpiry() {
        Suspension suspension = suspend("decisions", "batch-dec", 2, T0.plusSeconds(3600));
        SessionKey key = suspension.key();
        String batchId = suspension.batch().batchId();
        String approval1 = approvalId(batchId, 0);
        String approval2 = approvalId(batchId, 1);
        Instant firstTime = Instant.parse("2026-01-01T00:00:10.987654321Z");

        DecisionWriteResult first = store().recordDecision(
                key,
                new ApprovalSubmission(approval1, 2L, ApprovalDecision.APPROVE, "ok"),
                "user-42",
                firstTime);

        assertFalse(first.duplicate());
        assertFalse(first.ready());
        ApprovalBatchView firstView = first.batch();
        assertEquals(batchId, firstView.batchId());
        assertEquals("run-" + batchId, firstView.runId());
        assertEquals(1L, firstView.batchVersion());
        assertEquals(2L, firstView.expectedSessionVersion());
        assertEquals(Instant.parse("2026-01-01T00:00:10.987Z"), firstView.serverTime());
        ApprovalResolution firstResolution = approvalView(firstView, approval1).resolution();
        assertNotNull(firstResolution);
        assertEquals(ApprovalStatus.APPROVED, approvalView(firstView, approval1).status());
        assertEquals(ApprovalDecision.APPROVE, firstResolution.decision());
        assertEquals("user-42", firstResolution.decidedBy());
        assertEquals("ok", firstResolution.reason());
        assertEquals(Instant.parse("2026-01-01T00:00:10.987Z"), firstResolution.decidedAt());
        assertEquals(ApprovalStatus.PENDING, approvalView(firstView, approval2).status());
        assertEquals(2L, store().findSession(key).orElseThrow().version());
        StoredApprovalBatch afterFirst = store().findBatch(key, batchId).orElseThrow();
        assertEquals(ApprovalBatchStatus.WAITING, afterFirst.state());
        assertEquals(1L, afterFirst.batchVersion());

        DecisionWriteResult duplicate = store().recordDecision(
                key,
                new ApprovalSubmission(approval1, 2L, ApprovalDecision.APPROVE, "ignored"),
                "user-42",
                firstTime.plusSeconds(5));

        assertTrue(duplicate.duplicate());
        assertFalse(duplicate.ready());
        assertEquals(1L, duplicate.batch().batchVersion());
        assertEquals("ok", approvalView(duplicate.batch(), approval1).resolution().reason());
        assertEquals(
                Instant.parse("2026-01-01T00:00:10.987Z"),
                approvalView(duplicate.batch(), approval1).resolution().decidedAt());
        assertEquals(1L, store().findBatch(key, batchId).orElseThrow().batchVersion());

        assertApprovalConflict(() -> store().recordDecision(
                key,
                new ApprovalSubmission(approval1, 2L, ApprovalDecision.DENY, "no"),
                "user-42",
                firstTime.plusSeconds(6)));
        assertApprovalConflict(() -> store().recordDecision(
                key,
                new ApprovalSubmission(approval2, 1L, ApprovalDecision.APPROVE, "stale"),
                "user-42",
                firstTime.plusSeconds(6)));
        assertEquals(1L, store().findBatch(key, batchId).orElseThrow().batchVersion());
        assertEquals(
                ApprovalStatus.PENDING,
                approvalView(store().findBatch(key, batchId).orElseThrow().approvals(), approval2).status());

        DecisionWriteResult second = store().recordDecision(
                key,
                new ApprovalSubmission(approval2, 2L, ApprovalDecision.DENY, "not allowed"),
                "user-7",
                firstTime.plusSeconds(10));

        assertFalse(second.duplicate());
        assertTrue(second.ready());
        assertEquals(2L, second.batch().batchVersion());
        assertEquals(ApprovalStatus.DENIED, approvalView(second.batch(), approval2).status());
        assertEquals(ApprovalStatus.APPROVED, approvalView(second.batch(), approval1).status());
        StoredApprovalBatch ready = store().findBatch(key, batchId).orElseThrow();
        assertEquals(ApprovalBatchStatus.READY, ready.state());
        assertEquals(2L, ready.batchVersion());

        DecisionWriteResult duplicateReady = store().recordDecision(
                key,
                new ApprovalSubmission(approval2, 2L, ApprovalDecision.DENY, "changed reason"),
                "user-7",
                firstTime.plusSeconds(12));

        assertTrue(duplicateReady.duplicate());
        assertTrue(duplicateReady.ready());
        assertEquals(2L, duplicateReady.batch().batchVersion());
        assertEquals(
                "not allowed",
                approvalView(duplicateReady.batch(), approval2).resolution().reason());

        Suspension expired = suspend("expired", "batch-exp", 1, T0.plusSeconds(60));
        String expiredApproval = approvalId("batch-exp", 0);
        Instant deadline = T0.plusSeconds(60);

        assertApprovalExpired(() -> store().recordDecision(
                expired.key(),
                new ApprovalSubmission(expiredApproval, 2L, ApprovalDecision.APPROVE, "late"),
                "user-42",
                deadline));

        StoredApprovalBatch stillWaiting =
                store().findBatch(expired.key(), "batch-exp").orElseThrow();
        assertEquals(ApprovalBatchStatus.WAITING, stillWaiting.state());
        assertEquals(0L, stillWaiting.batchVersion());
        assertEquals(
                ApprovalStatus.PENDING,
                approvalView(stillWaiting.approvals(), expiredApproval).status());

        DecisionWriteResult expiredResult = store().recordDecision(
                expired.key(),
                new ApprovalSubmission(expiredApproval, 2L, ApprovalDecision.EXPIRED, "deadline"),
                "runtime",
                deadline.plusSeconds(1));

        assertFalse(expiredResult.duplicate());
        assertTrue(expiredResult.ready());
        ApprovalView expiredView = approvalView(expiredResult.batch(), expiredApproval);
        assertEquals(ApprovalStatus.EXPIRED, expiredView.status());
        assertNotNull(expiredView.resolution());
        assertEquals(ApprovalDecision.EXPIRED, expiredView.resolution().decision());
        assertEquals("runtime", expiredView.resolution().decidedBy());
        assertEquals(
                ApprovalBatchStatus.READY,
                store().findBatch(expired.key(), "batch-exp").orElseThrow().state());
    }

    /** Verifies concurrent claims have exactly one winner and transition READY to EXECUTING. */
    @Test
    void claimReadyBatchHasSingleWinnerUnderConcurrency() throws Exception {
        Suspension suspension = suspend("claim", "batch-claim", 2, T0.plusSeconds(3600));
        SessionKey key = suspension.key();
        String batchId = suspension.batch().batchId();
        markBatchApprovedAndReady(suspension, 2L, 2L);
        assertEquals(ApprovalBatchStatus.READY, store().findBatch(key, batchId).orElseThrow().state());
        long readyVersion = store().findBatch(key, batchId).orElseThrow().batchVersion();
        assertEquals(2L, readyVersion);

        int attempts = 8;
        ExecutorService pool = Executors.newFixedThreadPool(attempts);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Optional<ApprovalClaim>>> futures = new ArrayList<>();
            for (int index = 0; index < attempts; index++) {
                String claimId = "claim-" + index;
                futures.add(pool.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    return store().claimReadyBatch(
                            key, batchId, readyVersion, claimId, T0.plusSeconds(20));
                }));
            }
            start.countDown();
            List<ApprovalClaim> winners = new ArrayList<>();
            for (Future<Optional<ApprovalClaim>> future : futures) {
                future.get(15, TimeUnit.SECONDS).ifPresent(winners::add);
            }

            assertEquals(1, winners.size());
            ApprovalClaim claim = winners.getFirst();
            assertNotNull(claim.claimId());
            assertEquals(batchId, claim.batchId());
            assertEquals(3L, claim.batchVersion());
            assertEquals(suspension.batch(), claim.batch());
            assertEquals(2, claim.resolutions().size());
            assertEquals(approvalId(batchId, 0), claim.resolutions().get(0).approvalId());
            assertEquals(ApprovalDecision.APPROVE, claim.resolutions().get(0).decision());
            assertEquals(approvalId(batchId, 1), claim.resolutions().get(1).approvalId());
            assertEquals(ApprovalDecision.APPROVE, claim.resolutions().get(1).decision());

            StoredApprovalBatch executing = store().findBatch(key, batchId).orElseThrow();
            assertEquals(ApprovalBatchStatus.EXECUTING, executing.state());
            assertEquals(3L, executing.batchVersion());
            assertEquals(claim.claimId(), executing.claimId());
            assertTrue(store().findOpenBatch(key).isPresent());
            assertTrue(store().claimReadyBatch(
                            key, batchId, 3L, "late-1", T0.plusSeconds(21))
                    .isEmpty());
            assertTrue(store().claimReadyBatch(
                            key, batchId, 2L, "late-2", T0.plusSeconds(21))
                    .isEmpty());
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    /** Verifies completeBatch commits results and attachments, closes the batch, and lifts guards. */
    @Test
    void completeBatchCommitsToolResultsAtomicallyAndClosesBatch() {
        Suspension suspension = suspend("complete", "batch-complete", 2, T0.plusSeconds(3600));
        SessionKey key = suspension.key();
        String batchId = suspension.batch().batchId();
        ApprovalClaim claim = approveAllAndClaim(suspension, "claim-complete");
        assertEquals(ApprovalBatchStatus.EXECUTING, store().findBatch(key, batchId).orElseThrow().state());
        String assistantId = suspension.batch().assistantEntryId();

        SessionEntry tool1 = toolResultEntry(
                "tool-1",
                key,
                assistantId,
                3,
                "call-batch-complete-1",
                "refund_order",
                false,
                T0.plusSeconds(40));
        SessionEntry tool2 = toolResultEntry(
                "tool-2",
                key,
                "tool-1",
                4,
                "call-batch-complete-2",
                "refund_order",
                false,
                T0.plusSeconds(41));
        byte[] toolBytes = {9, 8, 7};
        StoredAttachment toolAttachment = imageAttachment("tool-att", toolBytes);
        EntryBatch toolBatch = new EntryBatch(List.of(tool1, tool2), List.of(toolAttachment));

        ApprovalClaim wrongClaim = new ApprovalClaim(
                claim.batchId(), "wrong-claim", claim.batchVersion(), claim.batch(), claim.resolutions());
        assertApprovalConflict(() -> store().completeBatch(key, wrongClaim, toolBatch));
        assertEquals(
                ApprovalBatchStatus.EXECUTING,
                store().findBatch(key, batchId).orElseThrow().state());
        assertEquals(2, store().loadEntries(key).size());

        SessionSnapshot completed = store().completeBatch(key, claim, toolBatch);

        assertEquals(4L, completed.version());
        assertEquals("tool-2", completed.tipEntryId());
        assertEquals(4, store().loadEntries(key).size());
        StoredApprovalBatch stored = store().findBatch(key, batchId).orElseThrow();
        assertEquals(ApprovalBatchStatus.COMPLETED, stored.state());
        assertEquals(4L, stored.batchVersion());
        assertEquals(claim.claimId(), stored.claimId());
        assertTrue(store().findOpenBatch(key).isEmpty());
        assertArrayEquals(toolBytes, store().findAttachment(key, "tool-att").orElseThrow().content());

        SessionSnapshot retried = store().completeBatch(key, claim, toolBatch);

        assertEquals(completed, retried);
        assertEquals(4, store().loadEntries(key).size());

        SessionSnapshot after = store().appendEntries(
                key,
                4L,
                "tool-2",
                List.of(messageEntry("after", key, "tool-2", 5, "after", T0.plusSeconds(50))));
        assertEquals(5L, after.version());
        assertEquals("after", after.tipEntryId());
    }

    /** Verifies cancelWaitingBatch preserves decided audit facts while closing pending and batch. */
    @Test
    void cancelWaitingBatchCancelsPendingApprovalsAndClosesBatch() {
        Suspension suspension = suspend("cancel", "batch-cancel", 2, T0.plusSeconds(3600));
        SessionKey key = suspension.key();
        String batchId = suspension.batch().batchId();
        String approval1 = approvalId(batchId, 0);
        String approval2 = approvalId(batchId, 1);
        DecisionWriteResult decided = store().recordDecision(
                key,
                new ApprovalSubmission(approval1, 2L, ApprovalDecision.APPROVE, "ok"),
                "user-42",
                T0.plusSeconds(5));
        assertEquals(1L, decided.batch().batchVersion());
        assertEquals(ApprovalBatchStatus.WAITING, store().findBatch(key, batchId).orElseThrow().state());
        String assistantId = suspension.batch().assistantEntryId();
        SessionEntry cancel1 = toolResultEntry(
                "cancel-1",
                key,
                assistantId,
                3,
                "call-batch-cancel-1",
                "refund_order",
                true,
                T0.plusSeconds(20));
        SessionEntry cancel2 = toolResultEntry(
                "cancel-2",
                key,
                "cancel-1",
                4,
                "call-batch-cancel-2",
                "refund_order",
                true,
                T0.plusSeconds(21));

        SessionSnapshot cancelled = store().cancelWaitingBatch(
                key, batchId, 1L, List.of(cancel1, cancel2), T0.plusSeconds(22));

        assertEquals(4L, cancelled.version());
        assertEquals("cancel-2", cancelled.tipEntryId());
        StoredApprovalBatch stored = store().findBatch(key, batchId).orElseThrow();
        assertEquals(ApprovalBatchStatus.CANCELLED, stored.state());
        assertEquals(2L, stored.batchVersion());
        assertNull(stored.claimId());
        ApprovalView first = approvalView(stored.approvals(), approval1);
        assertEquals(ApprovalStatus.APPROVED, first.status());
        assertNotNull(first.resolution());
        ApprovalView second = approvalView(stored.approvals(), approval2);
        assertEquals(ApprovalStatus.CANCELLED, second.status());
        assertNull(second.resolution());
        assertTrue(store().findOpenBatch(key).isEmpty());

        SessionSnapshot after = store().appendEntries(
                key,
                4L,
                "cancel-2",
                List.of(messageEntry("after-cancel", key, "cancel-2", 5, "after", T0.plusSeconds(30))));
        assertEquals(5L, after.version());

        Suspension stale = suspend("cancel-stale", "batch-cancel-stale", 1, T0.plusSeconds(3600));
        assertApprovalConflict(() -> store().cancelWaitingBatch(
                stale.key(),
                "batch-cancel-stale",
                5L,
                List.of(messageEntry(
                        "stale-cancel",
                        stale.key(),
                        stale.batch().assistantEntryId(),
                        3,
                        "stale",
                        T0.plusSeconds(30))),
                T0.plusSeconds(31)));
        StoredApprovalBatch staleStored =
                store().findBatch(stale.key(), "batch-cancel-stale").orElseThrow();
        assertEquals(ApprovalBatchStatus.WAITING, staleStored.state());
        assertEquals(0L, staleStored.batchVersion());
        assertEquals(2, store().loadEntries(stale.key()).size());
    }

    /** Verifies ambiguous execution ownership is persisted and blocks further automatic progression. */
    @Test
    void markBatchOutcomeUnknownBlocksCompletionClaimAndDirectWrites() {
        Suspension suspension = suspend("unknown", "batch-unknown", 1, T0.plusSeconds(3600));
        SessionKey key = suspension.key();
        String batchId = suspension.batch().batchId();
        ApprovalClaim claim = approveAllAndClaim(suspension, "claim-unknown");

        store().markBatchOutcomeUnknown(key, batchId, claim.claimId(), T0.plusSeconds(40));

        StoredApprovalBatch unknown = store().findBatch(key, batchId).orElseThrow();
        assertEquals(ApprovalBatchStatus.OUTCOME_UNKNOWN, unknown.state());
        assertEquals(claim.claimId(), unknown.claimId());
        assertEquals(3L, unknown.batchVersion());
        assertTrue(store().findOpenBatch(key).isPresent());

        store().markBatchOutcomeUnknown(key, batchId, claim.claimId(), T0.plusSeconds(41));
        StoredApprovalBatch repeated = store().findBatch(key, batchId).orElseThrow();
        assertEquals(ApprovalBatchStatus.OUTCOME_UNKNOWN, repeated.state());
        assertEquals(3L, repeated.batchVersion());

        assertTrue(store().claimReadyBatch(key, batchId, 3L, "new-claim", T0.plusSeconds(42))
                .isEmpty());
        SessionEntry resultEntry = toolResultEntry(
                "tool-result",
                key,
                suspension.batch().assistantEntryId(),
                3,
                "call-batch-unknown-1",
                "refund_order",
                true,
                T0.plusSeconds(43));
        assertApprovalConflict(() -> store().completeBatch(
                key, claim, EntryBatch.single(resultEntry)));
        assertApprovalConflict(() -> store().markBatchOutcomeUnknown(
                key, batchId, "other-claim", T0.plusSeconds(44)));
        assertApprovalConflict(() -> store().appendEntries(
                key,
                2L,
                suspension.batch().assistantEntryId(),
                List.of(messageEntry(
                        "blocked-unknown",
                        key,
                        suspension.batch().assistantEntryId(),
                        3,
                        "blocked",
                        T0.plusSeconds(45)))));
        assertEquals(2, store().loadEntries(key).size());
        assertEquals(
                ApprovalBatchStatus.OUTCOME_UNKNOWN,
                store().findBatch(key, batchId).orElseThrow().state());
        assertEquals(3L, store().findBatch(key, batchId).orElseThrow().batchVersion());
    }

    /** Verifies expiry scanning respects partitions, pending status, boundary time, ordering, and limit. */
    @Test
    void findExpiredApprovalsReturnsDuePendingApprovalsInDeterministicOrder() {
        Suspension firstDue = suspend("expire-30", "batch-exp-30", 1, T0.plusSeconds(30));
        Suspension boundary = suspend("expire-60", "batch-exp-60", 2, T0.plusSeconds(60));
        String decidedApproval = approvalId("batch-exp-60", 0);
        store().recordDecision(
                boundary.key(),
                new ApprovalSubmission(decidedApproval, 2L, ApprovalDecision.APPROVE, "ok"),
                "user-1",
                T0.plusSeconds(10));
        suspend("expire-120", "batch-exp-120", 1, T0.plusSeconds(120));
        suspend(
                new SessionKey("tenant-b", "user-a", "expire-other-tenant"),
                "batch-exp-other-tenant",
                1,
                T0.plusSeconds(10));
        suspend(
                new SessionKey("tenant-a", "user-b", "expire-other-user"),
                "batch-exp-other-user",
                1,
                T0.plusSeconds(10));
        Instant now = T0.plusSeconds(60);
        List<ExpiredApprovalRef> expected = List.of(
                new ExpiredApprovalRef(firstDue.key(), "batch-exp-30", approvalId("batch-exp-30", 0)),
                new ExpiredApprovalRef(boundary.key(), "batch-exp-60", approvalId("batch-exp-60", 1)));

        List<ExpiredApprovalRef> expired =
                store().findExpiredApprovals("tenant-a", "user-a", now, 10);

        assertEquals(expected, expired);
        assertEquals(List.of(expected.getFirst()), store().findExpiredApprovals("tenant-a", "user-a", now, 1));
        assertTrue(store().findExpiredApprovals("tenant-a", "user-a", now, 0).isEmpty());
        assertTrue(store().findExpiredApprovals("tenant-a", "user-a", T0.plusSeconds(29), 10)
                .isEmpty());
        JaException negativeLimit = assertThrows(
                JaException.class,
                () -> store().findExpiredApprovals("tenant-a", "user-a", now, -1));
        assertEquals(JaErrorCode.INVALID_ARGUMENT, negativeLimit.errorCode());
        StoredApprovalBatch stillWaiting =
                store().findBatch(boundary.key(), "batch-exp-60").orElseThrow();
        assertEquals(ApprovalBatchStatus.WAITING, stillWaiting.state());
        assertEquals(1L, stillWaiting.batchVersion());
        assertEquals(
                ApprovalStatus.PENDING,
                approvalView(stillWaiting.approvals(), approvalId("batch-exp-60", 1)).status());
    }

    /** Verifies seeded session creation, source metadata, attachments, partition isolation, and conflicts. */
    @Test
    void createSeededSessionFreezesContextAndRejectsInvalidTargets() {
        SessionKey sourceKey = new SessionKey("tenant-a", "user-a", "parent-seed");
        SessionKey childKey = new SessionKey("tenant-a", "user-a", "child-seed");
        byte[] attachmentBytes = "seeded attachment".getBytes(StandardCharsets.UTF_8);
        StoredAttachment attachment =
                pdfAttachment("seed-att-1", attachmentBytes, "seed.pdf");
        DocumentContent seededDocument = new DocumentContent(
                Base64.getEncoder().encodeToString(attachmentBytes),
                "application/pdf",
                "seed.pdf");
        UserMessage first = textMessage("first", T0);
        UserMessage second = new UserMessage(
                List.of(TextContent.of("second"), seededDocument), T0.plusMillis(500));
        Instant capturedAt = Instant.parse("2026-01-01T00:00:05.987654321Z");
        InitialContextSeed seed = new InitialContextSeed(
                sourceKey,
                "parent-run-1",
                7L,
                "source-tip",
                List.of(first, second),
                "parent summary",
                1,
                capturedAt);

        SessionSnapshot snapshot = store().createSeededSession(
                childKey, "Child", Map.of("origin", "seed"), seed, List.of(attachment));

        assertEquals(childKey, snapshot.key());
        assertEquals("Child", snapshot.title());
        assertEquals(Map.of("origin", "seed"), snapshot.metadata());
        assertEquals(3L, snapshot.version());
        List<SessionEntry> entries = store().loadEntries(childKey);
        assertEquals(3, entries.size());
        assertEquals(EntryType.MESSAGE, entries.get(0).type());
        assertEquals(EntryType.MESSAGE, entries.get(1).type());
        assertEquals(EntryType.CUSTOM, entries.get(2).type());
        assertEquals(1L, entries.get(0).revision());
        assertNull(entries.get(0).parentId());
        assertEquals(2L, entries.get(1).revision());
        assertEquals(entries.get(0).id(), entries.get(1).parentId());
        assertEquals(3L, entries.get(2).revision());
        assertEquals(entries.get(1).id(), entries.get(2).parentId());
        assertEquals(entries.get(2).id(), snapshot.tipEntryId());
        assertEquals(first, MessageCodec.fromJson(entries.get(0).payload()));
        UserMessage decodedSecond = (UserMessage) MessageCodec.fromJson(
                entries.get(1).payload(),
                reference -> {
                    assertEquals(attachment.reference(), reference);
                    return seededDocument;
                });
        assertEquals(second, decodedSecond);
        assertNotEquals(entries.get(0).id(), entries.get(1).id());
        JsonObject sourceRecord = (JsonObject) entries.get(2).payload();
        assertEquals("initial_context_seed", sourceRecord.getString("kind"));
        assertEquals(sourceKey.sessionId(), sourceRecord.getString("parentSessionId"));
        assertEquals("parent-run-1", sourceRecord.getString("parentRunId"));
        assertEquals(7L, jsonLong(sourceRecord, "sourceSessionVersion"));
        assertEquals("source-tip", sourceRecord.getString("sourceTipEntryId"));
        assertEquals(1L, jsonLong(sourceRecord, "depth"));
        assertEquals(seed.capturedAt(), Instant.parse(sourceRecord.getString("capturedAt")));
        assertArrayEquals(
                attachmentBytes,
                store().findAttachment(childKey, "seed-att-1").orElseThrow().content());

        SessionKey crossTenant = new SessionKey("tenant-b", "user-a", "child-cross-tenant");
        JaException tenantError = assertThrows(
                JaException.class,
                () -> store().createSeededSession(
                        crossTenant, "Cross", Map.of(), seed, List.of()));
        assertEquals(JaErrorCode.INVALID_ARGUMENT, tenantError.errorCode());
        assertTrue(store().findSession(crossTenant).isEmpty());

        SessionKey crossUser = new SessionKey("tenant-a", "user-b", "child-cross-user");
        JaException userError = assertThrows(
                JaException.class,
                () -> store().createSeededSession(crossUser, "Cross", Map.of(), seed, List.of()));
        assertEquals(JaErrorCode.INVALID_ARGUMENT, userError.errorCode());
        assertTrue(store().findSession(crossUser).isEmpty());

        JaException sameSession = assertThrows(
                JaException.class,
                () -> store().createSeededSession(
                        new SessionKey("tenant-a", "user-a", sourceKey.sessionId()),
                        "Same",
                        Map.of(),
                        seed,
                        List.of()));
        assertEquals(JaErrorCode.INVALID_ARGUMENT, sameSession.errorCode());

        SessionKey existingKey = new SessionKey("tenant-a", "user-a", "existing-child");
        store().createSession(existingKey, "Existing", Map.of());
        store().appendEntries(
                existingKey,
                0L,
                null,
                List.of(messageEntry("existing-1", existingKey, null, 1, "keep", T0)));
        InitialContextSeed existingSeed = new InitialContextSeed(
                new SessionKey("tenant-a", "user-a", "parent-for-existing"),
                "parent-run-2",
                1L,
                "tip-1",
                List.of(textMessage("inherited", T0)),
                null,
                1,
                capturedAt);

        assertThrows(
                SessionConflictException.class,
                () -> store().createSeededSession(
                        existingKey, "Overwrite", Map.of("origin", "new"), existingSeed, List.of()));
        assertEquals("Existing", store().findSession(existingKey).orElseThrow().title());
        assertEquals(1L, store().findSession(existingKey).orElseThrow().version());
        assertEquals(1, store().loadEntries(existingKey).size());
        assertEquals("existing-1", store().loadEntries(existingKey).getFirst().id());
        assertThrows(
                SessionConflictException.class,
                () -> store().createSeededSession(
                        childKey, "Child again", Map.of(), seed, List.of()));
    }

    /** Verifies value objects enforce defensive copies, validation, millisecond truncation, and redaction. */
    @Test
    void domainValueObjectsDefendCopiesAndValidatePersistenceBounds() {
        byte[] content = {1, 2, 3};
        StoredAttachment attachment = imageAttachment("value-att", content);
        content[0] = 99;
        assertArrayEquals(new byte[] {1, 2, 3}, attachment.content());
        byte[] accessorCopy = attachment.content();
        accessorCopy[1] = 88;
        assertArrayEquals(new byte[] {1, 2, 3}, attachment.content());
        assertEquals(attachment, imageAttachment("value-att", new byte[] {1, 2, 3}));
        assertEquals(attachment.hashCode(), imageAttachment("value-att", new byte[] {1, 2, 3}).hashCode());
        assertFalse(attachment.toString().contains("1, 2, 3"));
        assertTrue(attachment.toString().contains("contentLength=3"));
        assertThrows(
                IllegalArgumentException.class,
                () -> new AttachmentRef(
                        "bad-digest", MediaModality.IMAGE, "image/png", null, 1, "abc"));
        assertThrows(
                IllegalArgumentException.class,
                () -> new AttachmentRef(
                        "bad-hex", MediaModality.IMAGE, "image/png", null, 1, "g".repeat(64)));
        assertThrows(
                IllegalArgumentException.class,
                () -> new AttachmentRef(
                        "negative", MediaModality.IMAGE, "image/png", null, -1, "a".repeat(64)));

        StoredRun run = new StoredRun(
                key("run-value"),
                "run-value",
                RunState.COMPLETED,
                2L,
                "entry-1",
                "entry-2",
                3,
                Usage.ZERO,
                Duration.ofMillis(5),
                null,
                null,
                null,
                null,
                0,
                null,
                null,
                T0_NANOS,
                Instant.parse("2026-01-01T00:00:01.987654321Z"),
                Instant.parse("2026-01-01T00:00:02.111222333Z"));
        assertEquals(Instant.parse("2026-01-01T00:00:00.123Z"), run.createdAt());
        assertEquals(Instant.parse("2026-01-01T00:00:01.987Z"), run.updatedAt());
        assertEquals(Instant.parse("2026-01-01T00:00:02.111Z"), run.completedAt());
        assertThrows(
                IllegalArgumentException.class,
                () -> new StoredRun(
                        key("run-value"),
                        "run-value",
                        RunState.COMPLETED,
                        -1L,
                        "entry-1",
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
                        null));
        List<SessionEntry> mutableEntries = new ArrayList<>();
        mutableEntries.add(messageEntry("entry-copy", key("copy"), null, 1, "copy", T0));
        EntryBatch entryBatch = EntryBatch.of(mutableEntries);
        mutableEntries.clear();
        assertEquals(1, entryBatch.entries().size());
        assertTrue(entryBatch.attachments().isEmpty());
        assertThrows(
                UnsupportedOperationException.class,
                () -> entryBatch.entries().clear());
    }

    /** Creates a session, appends one user entry, and suspends a batch with the requested approvals. */
    private Suspension suspend(
            String sessionId, String batchId, int approvalCount, Instant expiresAt) {
        return suspend(key(sessionId), batchId, approvalCount, expiresAt);
    }

    /** Creates one suspended-batch fixture under the supplied full session key. */
    private Suspension suspend(
            SessionKey key, String batchId, int approvalCount, Instant expiresAt) {
        store().createSession(key, "session-" + key.sessionId(), Map.of());
        String userEntryId = "user-" + key.sessionId() + "-" + batchId;
        SessionEntry userEntry = messageEntry(userEntryId, key, null, 1, "hello", T0);
        store().appendEntries(key, 0L, null, List.of(userEntry));
        String assistantId = "assistant-" + key.sessionId() + "-" + batchId;
        SessionEntry assistantEntry = messageEntry(assistantId, key, userEntryId, 2, "assistant", T0);
        SuspendedToolBatch batch = suspendedBatch(
                key, batchId, assistantId, 2L, assistantId, "run-" + batchId, approvalCount, expiresAt);
        SessionSnapshot snapshot =
                store().suspendBatch(key, 1L, userEntryId, assistantEntry, batch);
        return new Suspension(key, batch, userEntry, assistantEntry, snapshot);
    }

    /** Records APPROVE decisions for every approval so the batch becomes READY. */
    private void markBatchApprovedAndReady(
            Suspension suspension, long expectedSessionVersion, long expectedBatchVersion) {
        String batchId = suspension.batch().batchId();
        for (int index = 0; index < suspension.batch().approvals().size(); index++) {
            store().recordDecision(
                    suspension.key(),
                    new ApprovalSubmission(
                            approvalId(batchId, index),
                            expectedSessionVersion,
                            ApprovalDecision.APPROVE,
                            "ok"),
                    "user-1",
                    T0.plusSeconds(10 + index));
        }
        StoredApprovalBatch ready =
                store().findBatch(suspension.key(), batchId).orElseThrow();
        assertEquals(ApprovalBatchStatus.READY, ready.state());
        assertEquals(expectedBatchVersion, ready.batchVersion());
    }

    /** Approves every frozen approval and claims the READY batch for execution. */
    private ApprovalClaim approveAllAndClaim(Suspension suspension, String claimId) {
        String batchId = suspension.batch().batchId();
        for (int index = 0; index < suspension.batch().approvals().size(); index++) {
            store().recordDecision(
                    suspension.key(),
                    new ApprovalSubmission(
                            approvalId(batchId, index),
                            2L,
                            ApprovalDecision.APPROVE,
                            "ok"),
                    "user-1",
                    T0.plusSeconds(10 + index));
        }
        StoredApprovalBatch ready =
                store().findBatch(suspension.key(), batchId).orElseThrow();
        return store().claimReadyBatch(
                        suspension.key(),
                        batchId,
                        ready.batchVersion(),
                        claimId,
                        T0.plusSeconds(30))
                .orElseThrow();
    }

    /** Builds one valid frozen batch with deterministic requests and frozen calls. */
    private static SuspendedToolBatch suspendedBatch(
            SessionKey key,
            String batchId,
            String assistantEntryId,
            long expectedSessionVersion,
            String expectedTipEntryId,
            String runId,
            int approvalCount,
            Instant expiresAt) {
        List<ApprovalRequest> approvals = new ArrayList<>();
        List<FrozenToolCall> calls = new ArrayList<>();
        for (int index = 0; index < approvalCount; index++) {
            String approvalId = approvalId(batchId, index);
            String callId = "call-" + batchId + "-" + (index + 1);
            JsonObject arguments = JsonObject.builder().put("orderId", "O-" + (index + 1)).build();
            approvals.add(new ApprovalRequest(
                    approvalId,
                    batchId,
                    key,
                    runId,
                    0,
                    index,
                    callId,
                    "refund_order",
                    arguments,
                    "requires approval",
                    expectedSessionVersion,
                    expectedTipEntryId,
                    T0,
                    expiresAt));
            calls.add(new FrozenToolCall(
                    index,
                    ToolCall.of(callId, "refund_order", arguments),
                    arguments,
                    FrozenCallDisposition.REQUIRE_APPROVAL,
                    approvalId,
                    null,
                    "tool-fp",
                    "tool-rev"));
        }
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
                expectedSessionVersion,
                expectedTipEntryId,
                "policy-v1",
                continuation,
                calls,
                approvals,
                T0);
    }

    /** Builds one child-run record with deterministic identities and timestamps. */
    private static StoredRun childRun(
            SessionKey childKey,
            String runId,
            String firstEntryId,
            String parentSessionId,
            String parentRunId,
            Instant createdAt) {
        return new StoredRun(
                childKey,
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
                parentSessionId,
                parentRunId,
                1,
                null,
                null,
                createdAt,
                createdAt,
                null);
    }

    /** Builds one deterministic approval identity for a batch and zero-based approval index. */
    private static String approvalId(String batchId, int index) {
        return batchId + "-approval-" + (index + 1);
    }

    /** Builds one key in the default contract tenant/user partition. */
    private static SessionKey key(String sessionId) {
        return new SessionKey("tenant-a", "user-a", sessionId);
    }

    /** Builds a deterministic text message for entry payload fixtures. */
    private static UserMessage textMessage(String text, Instant timestamp) {
        return new UserMessage(List.of(TextContent.of(text)), timestamp);
    }

    /** Builds one canonical tool-result message entry correlated to a frozen tool call. */
    private static SessionEntry toolResultEntry(
            String id,
            SessionKey key,
            String parentId,
            long revision,
            String toolCallId,
            String toolName,
            boolean isError,
            Instant createdAt) {
        return JdbcApprovalTestFixtures.toolResultEntry(
                id, key, parentId, revision, toolCallId, toolName, isError, createdAt);
    }

    /** Builds one canonical text message session entry with fixed revision and timestamp. */
    private static SessionEntry messageEntry(
            String id,
            SessionKey key,
            String parentId,
            long revision,
            String text,
            Instant createdAt) {
        return SessionEntry.message(
                id, key.sessionId(), parentId, revision, textMessage(text, createdAt), createdAt);
    }

    /** Builds one stored image attachment with a valid computed SHA-256 digest. */
    private static StoredAttachment imageAttachment(String id, byte[] content) {
        return new StoredAttachment(
                new AttachmentRef(
                        id,
                        MediaModality.IMAGE,
                        "image/png",
                        null,
                        content.length,
                        sha256Hex(content)),
                content);
    }

    /** Builds one stored PDF attachment with a valid computed SHA-256 digest. */
    private static StoredAttachment pdfAttachment(String id, byte[] content, String fileName) {
        return new StoredAttachment(
                new AttachmentRef(
                        id,
                        MediaModality.PDF,
                        "application/pdf",
                        fileName,
                        content.length,
                        sha256Hex(content)),
                content);
    }

    /** Computes a lowercase hexadecimal SHA-256 digest accepted by AttachmentRef. */
    private static String sha256Hex(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException error) {
            throw new AssertionError(error);
        }
    }

    /** Reads one exact integer field from a persisted source record. */
    private static long jsonLong(JsonObject object, String field) {
        return ((JsonNumber) object.get(field)).value().longValueExact();
    }

    /** Finds one approval view by identity in a batch view. */
    private static ApprovalView approvalView(ApprovalBatchView batch, String approvalId) {
        return approvalView(batch.approvals(), approvalId);
    }

    /** Finds one approval view by identity in an immutable view list. */
    private static ApprovalView approvalView(List<ApprovalView> approvals, String approvalId) {
        return approvals.stream()
                .filter(view -> view.request().approvalId().equals(approvalId))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing approval view: " + approvalId));
    }

    /** Asserts an approval lifecycle conflict carries the dedicated APPROVAL_CONFLICT code. */
    private static void assertApprovalConflict(Executable executable) {
        JaException error = assertThrows(JaException.class, executable);
        assertEquals(JaErrorCode.APPROVAL_CONFLICT, error.errorCode(), error.getMessage());
        assertEquals("A0409", error.code());
    }

    /** Asserts an expired approval failure carries the dedicated APPROVAL_EXPIRED code. */
    private static void assertApprovalExpired(Executable executable) {
        JaException error = assertThrows(JaException.class, executable);
        assertEquals(JaErrorCode.APPROVAL_EXPIRED, error.errorCode(), error.getMessage());
        assertEquals("A0410", error.code());
    }

    /** Immutable suspended-batch fixture shared by contract tests. */
    private record Suspension(
            SessionKey key,
            SuspendedToolBatch batch,
            SessionEntry userEntry,
            SessionEntry assistantEntry,
            SessionSnapshot snapshot) {
    }
}

