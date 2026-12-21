/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.infrastructure.store;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalDecision;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalRequest;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalResolution;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalSubmission;
import io.github.kongweiguang.ja.agent.domain.approval.FrozenCallDisposition;
import io.github.kongweiguang.ja.agent.domain.approval.FrozenToolCall;
import io.github.kongweiguang.ja.agent.domain.approval.RunContinuation;
import io.github.kongweiguang.ja.agent.domain.approval.SuspendedToolBatch;
import io.github.kongweiguang.ja.agent.domain.output.OutputStrategyMode;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.ApprovalClaim;
import io.github.kongweiguang.ja.agent.domain.session.AttachmentRef;
import io.github.kongweiguang.ja.agent.domain.session.ChildRunAdmission;
import io.github.kongweiguang.ja.agent.domain.session.DecisionWriteResult;
import io.github.kongweiguang.ja.agent.domain.session.EntryBatch;
import io.github.kongweiguang.ja.agent.domain.session.EntryType;
import io.github.kongweiguang.ja.agent.domain.session.MessageCodec;
import io.github.kongweiguang.ja.agent.domain.session.SessionBusyException;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.RunOwnership;
import io.github.kongweiguang.ja.agent.domain.session.SessionConflictException;
import io.github.kongweiguang.ja.agent.domain.session.SessionNotFoundException;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.domain.session.SessionStorageException;
import io.github.kongweiguang.ja.agent.domain.session.SessionStore;
import io.github.kongweiguang.ja.agent.domain.session.StoredApprovalBatch;
import io.github.kongweiguang.ja.agent.domain.session.StoredAttachment;
import io.github.kongweiguang.ja.agent.domain.session.StoredRun;
import io.github.kongweiguang.ja.agent.domain.subrun.InitialContextSeed;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonBoolean;
import io.github.kongweiguang.ja.ai.domain.json.JsonNumber;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.model.DocumentContent;
import io.github.kongweiguang.ja.ai.domain.model.MediaModality;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression coverage for the root-cause store audit findings (P0-02, P1-01, P1-05, P1-10, P1-13,
 * P1-14, and the P2 duplicate-decision and in-memory deletion races).
 *
 * @author kongweiguang
 */
class StoreRootCauseRegressionTest {
    private static final Instant T0 = StoreTestFixtures.T0;

    @TempDir
    Path directory;

    /** Runs the supplied action against fresh in-memory and JSONL stores. */
    private void forEachStore(StoreAction action) {
        action.run(new InMemorySessionStore());
        action.run(new JsonlSessionStore(directory.resolve("jsonl-" + System.nanoTime())));
    }

    /** P1-01: a second run cannot start while any run in the session remains active. */
    @Test
    void activeRunRejectsSecondStartRunAcrossStoreHandles() {
        forEachStore(store -> {
            SessionKey key = sessionKey("start-run-busy");
            store.createSession(key, "busy", Map.of());
            SessionEntry e1 = textEntry("e1", key, null, 1, "one", T0);
            StoredRun run1 = run(key, "run-1", RunState.ACCEPTED, "e1", T0);
            store.startRun(key, 0L, null, EntryBatch.single(e1), run1, "op-run-1");

            SessionStore.OperationAppendResult retried = store.startRun(
                    key, 0L, null, EntryBatch.single(e1), run1, "op-run-1");
            assertTrue(retried.existingOperation());
            assertEquals("run-1", retried.runId());

            SessionEntry e2 = textEntry("e2", key, "e1", 2, "two", T0);
            StoredRun run2 = run(key, "run-2", RunState.ACCEPTED, "e2", T0);
            SessionBusyException busy = assertThrows(
                    SessionBusyException.class,
                    () -> store.startRun(key, 1L, "e1", EntryBatch.single(e2), run2, "op-run-2"));
            assertEquals(key.sessionId(), busy.sessionId());
            assertEquals(1, store.loadEntries(key).size());
        });

        // JSONL two independent handles on the same root must observe the durable busy record.
        Path root = directory.resolve("two-handles");
        JsonlSessionStore firstHandle = new JsonlSessionStore(root);
        JsonlSessionStore secondHandle = new JsonlSessionStore(root);
        SessionKey key = sessionKey("two-handles");
        firstHandle.createSession(key, "busy", Map.of());
        SessionEntry e1 = textEntry("e1", key, null, 1, "one", T0);
        firstHandle.startRun(
                key,
                0L,
                null,
                EntryBatch.single(e1),
                run(key, "run-1", RunState.RUNNING, "e1", T0),
                "op-run-1");
        SessionEntry e2 = textEntry("e2", key, "e1", 2, "two", T0);
        assertThrows(
                SessionBusyException.class,
                () -> secondHandle.startRun(
                        key,
                        1L,
                        "e1",
                        EntryBatch.single(e2),
                        run(key, "run-2", RunState.ACCEPTED, "e2", T0),
                        "op-run-2"));
    }

    /** P0-02: an approved decision claimed after expiresAt executes as an effective expired denial. */
    @Test
    void expiredApproveIsDowngradedToExpiredResolutionOnClaim() {
        forEachStore(store -> {
            SessionKey key = sessionKey("expired-claim");
            String batchId = "batch-expired-claim";
            Instant expiresAt = T0.plusSeconds(60);
            Fixture fixture = suspend(store, key, batchId, 2, expiresAt);
            String approval1 = StoreTestFixtures.approvalId(batchId, 0);
            String approval2 = StoreTestFixtures.approvalId(batchId, 1);

            store.recordDecision(
                    key,
                    new ApprovalSubmission(approval1, 2L, ApprovalDecision.APPROVE, "ok"),
                    "alice",
                    T0.plusSeconds(5));
            store.recordDecision(
                    key,
                    new ApprovalSubmission(approval2, 2L, ApprovalDecision.EXPIRED, "deadline"),
                    "system:expiry",
                    expiresAt);
            StoredApprovalBatch ready = store.findBatch(key, batchId).orElseThrow();
            assertEquals(ApprovalBatchStatus.READY, ready.state());
            assertEquals(ApprovalStatus.APPROVED, ready.approvals().get(0).status());

            ApprovalClaim claim = store.claimReadyBatch(
                            key, batchId, ready.batchVersion(), "claim-expired", expiresAt.plusSeconds(1))
                    .orElseThrow();
            assertEquals(2, claim.resolutions().size());
            ApprovalResolution downgraded = claim.resolutions().get(0);
            assertEquals(ApprovalDecision.EXPIRED, downgraded.decision());
            assertEquals("system:expiry", downgraded.decidedBy());
            assertEquals("Approval expired before execution", downgraded.reason());
            ApprovalResolution preserved = claim.resolutions().get(1);
            assertEquals(ApprovalDecision.EXPIRED, preserved.decision());
            assertEquals("system:expiry", preserved.decidedBy());
            assertEquals("deadline", preserved.reason());
            StoredApprovalBatch stored = store.findBatch(key, batchId).orElseThrow();
            assertEquals(ApprovalBatchStatus.EXECUTING, stored.state());
            assertEquals(ApprovalStatus.APPROVED, stored.approvals().get(0).status());
            assertEquals(ApprovalDecision.APPROVE, stored.approvals().get(0).resolution().decision());
        });
    }

    /** P1-05: incomplete, unrelated, reordered, or non-error tool results never mutate the batch. */
    @Test
    void batchClosureValidatorRejectsInvalidCompletionAndCancellation() {
        forEachStore(store -> {
            SessionKey cancelKey = sessionKey("closure-cancel");
            String cancelBatchId = "batch-closure-cancel";
            Fixture cancelFixture = suspend(store, cancelKey, cancelBatchId, 2, T0.plusSeconds(3600));
            List<List<SessionEntry>> invalidCancels = List.of(
                    List.of(),
                    List.of(toolResultEntry(
                            "c1",
                            cancelKey,
                            cancelFixture.assistantId(),
                            3,
                            callId(cancelBatchId, 0),
                            "refund_order",
                            "one",
                            true,
                            T0.plusSeconds(20))),
                    List.of(
                            textEntry(
                                    "c2",
                                    cancelKey,
                                    cancelFixture.assistantId(),
                                    3,
                                    "not a tool result",
                                    T0.plusSeconds(20)),
                            toolResultEntry(
                                    "c3",
                                    cancelKey,
                                    "c2",
                                    4,
                                    callId(cancelBatchId, 1),
                                    "refund_order",
                                    "two",
                                    true,
                                    T0.plusSeconds(21))),
                    List.of(
                            toolResultEntry(
                                    "c4",
                                    cancelKey,
                                    cancelFixture.assistantId(),
                                    3,
                                    callId(cancelBatchId, 1),
                                    "refund_order",
                                    "out of order",
                                    true,
                                    T0.plusSeconds(20)),
                            toolResultEntry(
                                    "c5",
                                    cancelKey,
                                    "c4",
                                    4,
                                    callId(cancelBatchId, 0),
                                    "refund_order",
                                    "out of order",
                                    true,
                                    T0.plusSeconds(21))),
                    List.of(
                            toolResultEntry(
                                    "c6",
                                    cancelKey,
                                    cancelFixture.assistantId(),
                                    3,
                                    callId(cancelBatchId, 0),
                                    "refund_order",
                                    "must be error",
                                    false,
                                    T0.plusSeconds(20)),
                            toolResultEntry(
                                    "c7",
                                    cancelKey,
                                    "c6",
                                    4,
                                    callId(cancelBatchId, 1),
                                    "refund_order",
                                    "two",
                                    true,
                                    T0.plusSeconds(21))),
                    List.of(
                            toolResultEntry(
                                    "c8",
                                    cancelKey,
                                    cancelFixture.assistantId(),
                                    3,
                                    callId(cancelBatchId, 0),
                                    "wrong_tool_name",
                                    "one",
                                    true,
                                    T0.plusSeconds(20)),
                            toolResultEntry(
                                    "c9",
                                    cancelKey,
                                    "c8",
                                    4,
                                    callId(cancelBatchId, 1),
                                    "refund_order",
                                    "two",
                                    true,
                                    T0.plusSeconds(21))));
            for (List<SessionEntry> entries : invalidCancels) {
                assertThrows(
                        JaException.class,
                        () -> store.cancelWaitingBatch(
                                cancelKey,
                                cancelBatchId,
                                0L,
                                entries,
                                T0.plusSeconds(22)));
                StoredApprovalBatch unchanged = store.findBatch(cancelKey, cancelBatchId).orElseThrow();
                assertEquals(ApprovalBatchStatus.WAITING, unchanged.state());
                assertEquals(0L, unchanged.batchVersion());
                assertEquals(2, store.loadEntries(cancelKey).size());
            }
        });

        forEachStore(store -> {
            SessionKey key = sessionKey("closure-complete");
            String batchId = "batch-closure-complete";
            Fixture fixture = suspend(store, key, batchId, 2, T0.plusSeconds(3600));
            String approval1 = StoreTestFixtures.approvalId(batchId, 0);
            String approval2 = StoreTestFixtures.approvalId(batchId, 1);
            store.recordDecision(
                    key,
                    new ApprovalSubmission(approval1, 2L, ApprovalDecision.APPROVE, "ok"),
                    "alice",
                    T0.plusSeconds(5));
            store.recordDecision(
                    key,
                    new ApprovalSubmission(approval2, 2L, ApprovalDecision.DENY, "no"),
                    "bob",
                    T0.plusSeconds(6));
            StoredApprovalBatch ready = store.findBatch(key, batchId).orElseThrow();
            ApprovalClaim claim = store.claimReadyBatch(
                            key, batchId, ready.batchVersion(), "claim-closure", T0.plusSeconds(30))
                    .orElseThrow();

            byte[] attachmentBytes = "must-not-persist".getBytes(StandardCharsets.UTF_8);
            StoredAttachment orphanCandidate = StoreTestFixtures.attachment(
                    "invalid-closure-att",
                    MediaModality.IMAGE,
                    "image/png",
                    null,
                    attachmentBytes);
            List<EntryBatch> invalid = List.of(
                    new EntryBatch(List.of(), List.of()),
                    new EntryBatch(
                            List.of(toolResultEntry(
                                    "t1",
                                    key,
                                    fixture.assistantId(),
                                    3,
                                    callId(batchId, 0),
                                    "refund_order",
                                    "one",
                                    false,
                                    T0.plusSeconds(40))),
                            List.of(orphanCandidate)),
                    new EntryBatch(
                            List.of(
                                    textEntry(
                                            "t2",
                                            key,
                                            fixture.assistantId(),
                                            3,
                                            "text result",
                                            T0.plusSeconds(40)),
                                    toolResultEntry(
                                            "t3",
                                            key,
                                            "t2",
                                            4,
                                            callId(batchId, 1),
                                            "refund_order",
                                            "two",
                                            true,
                                            T0.plusSeconds(41))),
                            List.of()),
                    new EntryBatch(
                            List.of(
                                    toolResultEntry(
                                            "t4",
                                            key,
                                            fixture.assistantId(),
                                            3,
                                            callId(batchId, 1),
                                            "refund_order",
                                            "swapped",
                                            true,
                                            T0.plusSeconds(40)),
                                    toolResultEntry(
                                            "t5",
                                            key,
                                            "t4",
                                            4,
                                            callId(batchId, 0),
                                            "refund_order",
                                            "swapped",
                                            true,
                                            T0.plusSeconds(41))),
                            List.of()),
                    new EntryBatch(
                            List.of(
                                    toolResultEntry(
                                            "t6",
                                            key,
                                            fixture.assistantId(),
                                            3,
                                            callId(batchId, 0),
                                            "refund_order",
                                            "one",
                                            false,
                                            T0.plusSeconds(40)),
                                    toolResultEntry(
                                            "t7",
                                            key,
                                            "t6",
                                            4,
                                            callId(batchId, 1),
                                            "refund_order",
                                            "denied call must be error",
                                            false,
                                            T0.plusSeconds(41))),
                            List.of()),
                    new EntryBatch(
                            List.of(
                                    toolResultEntry(
                                            "t8",
                                            key,
                                            fixture.assistantId(),
                                            3,
                                            callId(batchId, 0),
                                            "wrong_name",
                                            "one",
                                            false,
                                            T0.plusSeconds(40)),
                                    toolResultEntry(
                                            "t9",
                                            key,
                                            "t8",
                                            4,
                                            callId(batchId, 1),
                                            "refund_order",
                                            "two",
                                            true,
                                            T0.plusSeconds(41))),
                            List.of()));
            for (EntryBatch batch : invalid) {
                assertThrows(JaException.class, () -> store.completeBatch(key, claim, batch));
                StoredApprovalBatch unchanged = store.findBatch(key, batchId).orElseThrow();
                assertEquals(ApprovalBatchStatus.EXECUTING, unchanged.state());
                assertEquals(2, store.loadEntries(key).size());
                assertTrue(store.findAttachment(key, "invalid-closure-att").isEmpty());
            }

            EntryBatch valid = new EntryBatch(
                    List.of(
                            toolResultEntry(
                                    "ok-1",
                                    key,
                                    fixture.assistantId(),
                                    3,
                                    callId(batchId, 0),
                                    "refund_order",
                                    "one",
                                    false,
                                    T0.plusSeconds(40)),
                            toolResultEntry(
                                    "ok-2",
                                    key,
                                    "ok-1",
                                    4,
                                    callId(batchId, 1),
                                    "refund_order",
                                    "denied",
                                    true,
                                    T0.plusSeconds(41))),
                    List.of());
            SessionSnapshot completed = store.completeBatch(key, claim, valid);
            assertEquals(4L, completed.version());
            assertEquals(ApprovalBatchStatus.COMPLETED, store.findBatch(key, batchId).orElseThrow().state());
        });

        // IMMEDIATE_ERROR disposition must also force an error tool result.
        forEachStore(store -> {
            SessionKey key = sessionKey("closure-immediate");
            String batchId = "batch-closure-immediate";
            store.createSession(key, "immediate", Map.of());
            SessionEntry user = textEntry("u1", key, null, 1, "hello", T0);
            store.appendEntries(key, 0L, null, List.of(user));
            String assistantId = "assistant-immediate";
            SessionEntry assistant =
                    textEntry(assistantId, key, "u1", 2, "calling", T0);
            ApprovalRequest request = new ApprovalRequest(
                    "approval-immediate",
                    batchId,
                    key,
                    "run-immediate",
                    0,
                    1,
                    "call-immediate-2",
                    "second_tool",
                    JsonObject.builder().put("x", 1L).build(),
                    "approval needed",
                    2L,
                    assistantId,
                    T0,
                    T0.plusSeconds(3600));
            FrozenToolCall rejected = new FrozenToolCall(
                    0,
                    ToolCall.of("call-immediate-1", "first_tool", JsonObject.builder().build()),
                    JsonObject.builder().build(),
                    FrozenCallDisposition.IMMEDIATE_ERROR,
                    null,
                    ToolResult.error("rejected preflight"),
                    "tool-fp-1",
                    "tool-rev-1");
            FrozenToolCall approval = new FrozenToolCall(
                    1,
                    ToolCall.of(
                            "call-immediate-2",
                            "second_tool",
                            JsonObject.builder().put("x", 1L).build()),
                    JsonObject.builder().put("x", 1L).build(),
                    FrozenCallDisposition.REQUIRE_APPROVAL,
                    "approval-immediate",
                    null,
                    "tool-fp-2",
                    "tool-rev-2");
            SuspendedToolBatch batch = new SuspendedToolBatch(
                    batchId,
                    key,
                    assistantId,
                    2L,
                    assistantId,
                    "policy-v1",
                    continuation("run-immediate"),
                    List.of(rejected, approval),
                    List.of(request),
                    T0);
            store.suspendBatch(key, 1L, "u1", assistant, batch);
            store.recordDecision(
                    key,
                    new ApprovalSubmission(
                            "approval-immediate", 2L, ApprovalDecision.APPROVE, "ok"),
                    "alice",
                    T0.plusSeconds(5));
            StoredApprovalBatch ready = store.findBatch(key, batchId).orElseThrow();
            ApprovalClaim claim = store.claimReadyBatch(
                            key, batchId, ready.batchVersion(), "claim-immediate", T0.plusSeconds(30))
                    .orElseThrow();
            EntryBatch missingError = new EntryBatch(
                    List.of(
                            toolResultEntry(
                                    "i1",
                                    key,
                                    assistantId,
                                    3,
                                    "call-immediate-1",
                                    "first_tool",
                                    "should be error",
                                    false,
                                    T0.plusSeconds(40)),
                            toolResultEntry(
                                    "i2",
                                    key,
                                    "i1",
                                    4,
                                    "call-immediate-2",
                                    "second_tool",
                                    "ok",
                                    false,
                                    T0.plusSeconds(41))),
                    List.of());
            assertThrows(JaException.class, () -> store.completeBatch(key, claim, missingError));
            EntryBatch valid = new EntryBatch(
                    List.of(
                            toolResultEntry(
                                    "i3",
                                    key,
                                    assistantId,
                                    3,
                                    "call-immediate-1",
                                    "first_tool",
                                    "rejected",
                                    true,
                                    T0.plusSeconds(40)),
                            toolResultEntry(
                                    "i4",
                                    key,
                                    "i3",
                                    4,
                                    "call-immediate-2",
                                    "second_tool",
                                    "ok",
                                    false,
                                    T0.plusSeconds(41))),
                    List.of());
            assertNotNull(store.completeBatch(key, claim, valid));
        });
    }

    /** P1-10: attachment construction and JSONL materialization verify exact length and SHA-256. */
    @Test
    void storedAttachmentRejectsDigestLengthAndTamperedFileMismatch() throws Exception {
        byte[] content = "authentic".getBytes(StandardCharsets.UTF_8);
        AttachmentRef goodRef = new AttachmentRef(
                "bad-sha",
                MediaModality.IMAGE,
                "image/png",
                null,
                content.length,
                StoreTestFixtures.sha256Hex(content));
        AttachmentRef wrongDigest = new AttachmentRef(
                "bad-sha",
                MediaModality.IMAGE,
                "image/png",
                null,
                content.length,
                "0".repeat(64));
        JaException digestError = assertThrows(
                JaException.class, () -> new StoredAttachment(wrongDigest, content));
        assertEquals(JaErrorCode.INVALID_ATTACHMENT, digestError.errorCode());

        AttachmentRef wrongLength = new AttachmentRef(
                "bad-length",
                MediaModality.IMAGE,
                "image/png",
                null,
                content.length + 1L,
                StoreTestFixtures.sha256Hex(content));
        JaException lengthError = assertThrows(
                JaException.class, () -> new StoredAttachment(wrongLength, content));
        assertEquals(JaErrorCode.INVALID_ATTACHMENT, lengthError.errorCode());
        assertArrayEquals(content, new StoredAttachment(goodRef, content).content());

        Path root = directory.resolve("tampered-store");
        JsonlSessionStore store = new JsonlSessionStore(root);
        SessionKey key = sessionKey("tampered");
        store.createSession(key, "tampered", Map.of());
        StoredAttachment attachment = StoreTestFixtures.attachment(
                "tamper-att",
                MediaModality.IMAGE,
                "image/png",
                null,
                content);
        store.appendBatch(
                key,
                0L,
                null,
                new EntryBatch(
                        List.of(textEntry("e1", key, null, 1, "with data", T0)),
                        List.of(attachment)));
        Path binary;
        try (var files = Files.walk(root)) {
            binary = files.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".bin"))
                    .findFirst()
                    .orElseThrow();
        }
        byte[] tampered = Files.readAllBytes(binary);
        tampered[0] ^= 0x7f;
        Files.write(binary, tampered);
        JaException tamperedError = assertThrows(
                JaException.class, () -> store.findAttachment(key, "tamper-att"));
        assertEquals(JaErrorCode.INVALID_ATTACHMENT, tamperedError.errorCode());

        Files.write(binary, new byte[0]);
        JaException truncatedError = assertThrows(
                JaException.class, () -> store.findAttachment(key, "tamper-att"));
        assertEquals(JaErrorCode.INVALID_ATTACHMENT, truncatedError.errorCode());
    }

    /** P2: identical decisions remain idempotent after claim and completion; conflicts still reject. */
    @Test
    void duplicateDecisionAfterClaimAndCompletionIsIdempotent() {
        forEachStore(store -> {
            SessionKey key = sessionKey("duplicate-decision");
            String batchId = "batch-duplicate-decision";
            Fixture fixture = suspend(store, key, batchId, 1, T0.plusSeconds(3600));
            String approvalId = StoreTestFixtures.approvalId(batchId, 0);
            store.recordDecision(
                    key,
                    new ApprovalSubmission(approvalId, 2L, ApprovalDecision.APPROVE, "ok"),
                    "alice",
                    T0.plusSeconds(5));
            StoredApprovalBatch ready = store.findBatch(key, batchId).orElseThrow();
            ApprovalClaim claim = store.claimReadyBatch(
                            key, batchId, ready.batchVersion(), "claim-duplicate", T0.plusSeconds(30))
                    .orElseThrow();

            DecisionWriteResult executingDuplicate = store.recordDecision(
                    key,
                    new ApprovalSubmission(approvalId, 2L, ApprovalDecision.APPROVE, "ignored"),
                    "alice",
                    T0.plusSeconds(31));
            assertTrue(executingDuplicate.duplicate());
            assertFalse(executingDuplicate.ready());
            assertEquals(2L, executingDuplicate.batch().batchVersion());
            assertEquals(
                    ApprovalBatchStatus.EXECUTING,
                    store.findBatch(key, batchId).orElseThrow().state());

            JaException conflict = assertThrows(
                    JaException.class,
                    () -> store.recordDecision(
                            key,
                            new ApprovalSubmission(
                                    approvalId, 2L, ApprovalDecision.DENY, "changed"),
                            "alice",
                            T0.plusSeconds(32)));
            assertEquals(JaErrorCode.APPROVAL_CONFLICT, conflict.errorCode());

            SessionEntry result = toolResultEntry(
                    "tool-1",
                    key,
                    fixture.assistantId(),
                    3,
                    callId(batchId, 0),
                    "refund_order",
                    "result",
                    false,
                    T0.plusSeconds(40));
            store.completeBatch(key, claim, EntryBatch.single(result));
            DecisionWriteResult completedDuplicate = store.recordDecision(
                    key,
                    new ApprovalSubmission(approvalId, 2L, ApprovalDecision.APPROVE, "again"),
                    "alice",
                    T0.plusSeconds(42));
            assertTrue(completedDuplicate.duplicate());
            assertFalse(completedDuplicate.ready());
            assertEquals(3L, completedDuplicate.batch().batchVersion());
            assertThrows(
                    JaException.class,
                    () -> store.recordDecision(
                            key,
                            new ApprovalSubmission(
                                    approvalId, 2L, ApprovalDecision.DENY, "changed"),
                            "alice",
                            T0.plusSeconds(43)));
        });
    }

    /** P1-13: seeded attachments become references without inline Base64 or orphan payloads. */
    @Test
    void createSeededSessionStoresAttachmentRefsAndRejectsUnreferencedAttachments() {
        forEachStore(store -> {
            byte[] bytes = "seeded-bytes".getBytes(StandardCharsets.UTF_8);
            String base64 = Base64.getEncoder().encodeToString(bytes);
            SessionKey sourceKey = new SessionKey("tenant-a", "user-a", "seed-parent");
            InitialContextSeed seed = new InitialContextSeed(
                    sourceKey,
                    "parent-run",
                    1L,
                    "parent-tip",
                    List.of(new UserMessage(
                            List.of(
                                    TextContent.of("look"),
                                    new DocumentContent(base64, "application/pdf", "seed.pdf")),
                            T0)),
                    null,
                    1,
                    T0.plusSeconds(1));
            SessionKey childKey = new SessionKey("tenant-a", "user-a", "seed-child-refs");
            store.createSeededSession(childKey, "Child", Map.of(), seed, List.of());
            List<SessionEntry> entries = store.loadEntries(childKey);
            assertEquals(2, entries.size());
            JsonObject payload = (JsonObject) entries.get(0).payload();
            JsonArray content = (JsonArray) payload.get("content");
            JsonObject block = (JsonObject) content.values().get(1);
            assertEquals("attachment", ((JsonString) block.get("type")).value());
            assertNull(block.get("base64Data"));
            List<AttachmentRef> refs = MessageCodec.extractAttachmentRefs(payload);
            assertEquals(1, refs.size());
            AttachmentRef reference = refs.getFirst();
            assertEquals(MediaModality.PDF, reference.modality());
            assertEquals("application/pdf", reference.mimeType());
            assertEquals("seed.pdf", reference.fileName());
            assertArrayEquals(
                    bytes, store.findAttachment(childKey, reference.attachmentId()).orElseThrow().content());

            // A caller-supplied matching attachment must be referenced by the encoded entries.
            StoredAttachment explicit = StoreTestFixtures.attachment(
                    "explicit-seed",
                    MediaModality.PDF,
                    "application/pdf",
                    "seed.pdf",
                    bytes);
            SessionKey explicitChild = new SessionKey("tenant-a", "user-a", "seed-child-explicit");
            store.createSeededSession(explicitChild, "Child", Map.of(), seed, List.of(explicit));
            List<SessionEntry> explicitEntries = store.loadEntries(explicitChild);
            List<AttachmentRef> explicitRefs =
                    MessageCodec.extractAttachmentRefs(explicitEntries.get(0).payload());
            assertEquals(1, explicitRefs.size());
            assertEquals("explicit-seed", explicitRefs.getFirst().attachmentId());
            assertArrayEquals(
                    bytes,
                    store.findAttachment(explicitChild, "explicit-seed")
                            .orElseThrow()
                            .content());

            // Passing a body which no seeded entry references must be rejected before persistence.
            InitialContextSeed textOnly = new InitialContextSeed(
                    sourceKey,
                    "parent-run",
                    1L,
                    "parent-tip",
                    List.of(new UserMessage(List.of(TextContent.of("plain")), T0)),
                    null,
                    1,
                    T0.plusSeconds(1));
            SessionKey orphanChild = new SessionKey("tenant-a", "user-a", "seed-child-orphan");
            JaException orphanError = assertThrows(
                    JaException.class,
                    () -> store.createSeededSession(
                            orphanChild, "Orphan", Map.of(), textOnly, List.of(explicit)));
            assertEquals(JaErrorCode.INVALID_ATTACHMENT, orphanError.errorCode());
            assertTrue(store.findSession(orphanChild).isEmpty());

            // The same rule rejects a supplied body that does not match the encoded content.
            StoredAttachment mismatched = StoreTestFixtures.attachment(
                    "mismatched-seed",
                    MediaModality.PDF,
                    "application/pdf",
                    "seed.pdf",
                    "different".getBytes(StandardCharsets.UTF_8));
            SessionKey mismatchChild = new SessionKey("tenant-a", "user-a", "seed-child-mismatch");
            assertThrows(
                    JaException.class,
                    () -> store.createSeededSession(
                            mismatchChild, "Mismatch", Map.of(), seed, List.of(mismatched)));
            assertTrue(store.findSession(mismatchChild).isEmpty());
        });
    }

    /** P2: in-memory deletion serializes with mutations and never allows detached-state mutation. */
    @Test
    @SuppressWarnings("unchecked")
    void inMemoryDeleteRaceNeverMutatesDetachedState() throws Exception {
        InMemorySessionStore store = new InMemorySessionStore();
        SessionKey key = sessionKey("delete-race");
        store.createSession(key, "race", Map.of());
        SessionEntry first = textEntry("e1", key, null, 1, "one", T0);
        store.appendEntries(key, 0L, null, List.of(first));

        Field sessionsField = InMemorySessionStore.class.getDeclaredField("sessions");
        sessionsField.setAccessible(true);
        ConcurrentHashMap<SessionKey, SessionState> sessions =
                (ConcurrentHashMap<SessionKey, SessionState>) sessionsField.get(store);
        SessionState state = sessions.get(key);
        assertNotNull(state);

        AtomicReference<Throwable> deleteFailure = new AtomicReference<>();
        AtomicReference<Throwable> appendFailure = new AtomicReference<>();
        AtomicReference<SessionSnapshot> appendSnapshot = new AtomicReference<>();
        Thread deleteThread = new Thread(
                () -> {
                    try {
                        store.deleteSession(key);
                    } catch (Throwable error) {
                        deleteFailure.set(error);
                    }
                },
                "delete-race-delete");
        Thread appendThread = new Thread(
                () -> {
                    try {
                        appendSnapshot.set(store.appendEntries(
                                key,
                                1L,
                                "e1",
                                List.of(textEntry("e2", key, "e1", 2, "two", T0.plusSeconds(1)))));
                    } catch (Throwable error) {
                        appendFailure.set(error);
                    }
                },
                "delete-race-append");
        synchronized (state) {
            deleteThread.start();
            awaitBlocked(deleteThread);
            appendThread.start();
            awaitBlocked(appendThread);
        }
        deleteThread.join(5000);
        appendThread.join(5000);
        assertFalse(deleteThread.isAlive());
        assertFalse(appendThread.isAlive());
        assertNull(deleteFailure.get());
        assertNull(appendSnapshot.get());
        assertInstanceOf(SessionNotFoundException.class, appendFailure.get());
        assertTrue(store.findSession(key).isEmpty());
        assertFalse(sessions.containsKey(key));
        assertThrows(
                SessionNotFoundException.class,
                () -> store.appendEntries(
                        key,
                        0L,
                        null,
                        List.of(textEntry("e3", key, null, 1, "three", T0))));
    }

    /** Regression #5: forged claim resolutions diverging from stored decisions are rejected. */
    @Test
    void completeBatchRejectsForgedClaimResolutions() {
        forEachStore(store -> {
            SessionKey key = sessionKey("forged-resolutions");
            String batchId = "batch-forged-resolutions";
            Fixture fixture = suspend(store, key, batchId, 1, T0.plusSeconds(3600));
            String approvalId = StoreTestFixtures.approvalId(batchId, 0);
            store.recordDecision(
                    key,
                    new ApprovalSubmission(approvalId, 2L, ApprovalDecision.DENY, "denied"),
                    "alice",
                    T0.plusSeconds(5));
            StoredApprovalBatch ready = store.findBatch(key, batchId).orElseThrow();
            ApprovalClaim claim = store.claimReadyBatch(
                            key, batchId, ready.batchVersion(), "claim-forged", T0.plusSeconds(30))
                    .orElseThrow();
            ApprovalResolution forgedResolution = new ApprovalResolution(
                    approvalId,
                    ApprovalDecision.APPROVE,
                    "mallory",
                    "forged approval",
                    claim.resolutions().getFirst().decidedAt());
            ApprovalClaim forged = new ApprovalClaim(
                    claim.batchId(),
                    claim.claimId(),
                    claim.batchVersion(),
                    claim.batch(),
                    List.of(forgedResolution));
            SessionEntry result = toolResultEntry(
                    "forged-result",
                    key,
                    fixture.assistantId(),
                    3,
                    callId(batchId, 0),
                    "refund_order",
                    "denied result",
                    true,
                    T0.plusSeconds(40));

            JaException error = assertThrows(
                    JaException.class,
                    () -> store.completeBatch(key, forged, EntryBatch.single(result)));
            assertEquals(JaErrorCode.APPROVAL_CONFLICT, error.errorCode());
            assertEquals(
                    ApprovalBatchStatus.EXECUTING,
                    store.findBatch(key, batchId).orElseThrow().state());
            assertEquals(2, store.loadEntries(key).size());
        });
    }

    /** P1-01: a durable generation acquired by one JSONL store fences every stale writer. */
    @Test
    void jsonlOwnershipGenerationFencesStaleWritesAcrossIndependentStores() throws Exception {
        Path root = directory.resolve("ownership-fencing");
        JsonlSessionStore first = new JsonlSessionStore(root);
        JsonlSessionStore second = new JsonlSessionStore(root);
        SessionKey key = sessionKey("ownership-fencing");
        String runId = "run-owner";
        first.createSession(key, "owned", Map.of());
        SessionEntry initial = textEntry("entry-owner-1", key, null, 1, "one", T0);
        Instant now = Instant.now();
        SessionStore.OperationAppendResult started = first.startRunOwned(
                key,
                0L,
                null,
                EntryBatch.single(initial),
                run(key, runId, RunState.ACCEPTED, initial.id(), T0),
                "op-owner",
                "owner-a",
                now.plusSeconds(60));
        RunOwnership stale = started.executionOwnership();
        assertNotNull(stale);
        assertFalse(second.claimRunExecutionOwner(
                key, runId, "owner-b", now.plusSeconds(1), now.plusSeconds(120)));
        assertTrue(second.claimRunExecutionOwner(
                key, runId, "owner-b", now.plusSeconds(61), now.plusSeconds(180)));

        StoredRun fenced = first.findRun(key, runId).orElseThrow();
        assertEquals("owner-b", fenced.executionOwner());
        assertEquals(stale.executionGeneration() + 1, fenced.executionGeneration());
        SessionEntry staleEntry = textEntry("entry-owner-2", key, initial.id(), 2, "stale", T0);
        assertThrows(
                SessionConflictException.class,
                () -> first.appendEntriesOwned(
                        key, 1L, initial.id(), List.of(staleEntry), runId, stale));
        StoredRun terminal = run(key, runId, RunState.COMPLETED, initial.id(), now);
        assertThrows(
                SessionConflictException.class,
                () -> first.finishRunOwned(
                        key,
                        1L,
                        initial.id(),
                        EntryBatch.of(List.of()),
                        terminal,
                        "op-owner",
                        stale));
        assertEquals(1, first.loadEntries(key).size());
    }

    /**
     * P1-02/P1-04/P1-09: renewal, atomic checkpointing, and recovery CAS work across JSONL stores.
     */
    @Test
    void jsonlAtomicCheckpointAndRecoveryCasPreserveExactAccountingAcrossStores() throws Exception {
        Path root = directory.resolve("post-tool-cas");
        JsonlSessionStore first = new JsonlSessionStore(root);
        JsonlSessionStore second = new JsonlSessionStore(root);
        SessionKey key = sessionKey("post-tool-cas");
        String runId = "run-post-tool";
        String batchId = "batch-post-tool";
        String operationKey = "op-" + runId;
        Instant claimTime = Instant.ofEpochMilli(Instant.now().toEpochMilli());
        first.createSession(key, "post-tool", Map.of());
        SessionEntry initial = textEntry("entry-post-initial", key, null, 1, "start", T0);
        SessionStore.OperationAppendResult started = first.startRunOwned(
                key,
                0L,
                null,
                EntryBatch.single(initial),
                run(key, runId, RunState.ACCEPTED, initial.id(), T0),
                operationKey,
                "owner-a",
                claimTime.plusSeconds(3600));
        RunContinuation frozen = new RunContinuation(
                runId,
                operationKey,
                initial.id(),
                0,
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
        SessionEntry assistant = textEntry(
                "entry-post-assistant", key, initial.id(), 2, "calling", T0);
        SuspendedToolBatch batch = StoreTestFixtures.suspendedBatch(
                key,
                batchId,
                assistant.id(),
                2L,
                assistant.id(),
                runId,
                1,
                claimTime.plusSeconds(3600),
                frozen);
        first.suspendBatchOwned(
                key, 1L, initial.id(), assistant, batch, started.executionOwnership());
        first.recordDecision(
                key,
                new ApprovalSubmission(
                        StoreTestFixtures.approvalId(batchId, 0),
                        2L,
                        ApprovalDecision.APPROVE,
                        "ok"),
                "alice",
                claimTime);
        StoredApprovalBatch ready = second.findBatch(key, batchId).orElseThrow();
        String claimId = "claim:owner-a:" + UUID.randomUUID() + ":" + claimTime.toEpochMilli();
        ApprovalClaim claim = second.claimReadyBatch(
                        key, batchId, ready.batchVersion(), claimId, claimTime)
                .orElseThrow();
        assertNotNull(claim.executionOwnership());
        Instant originalLease = first.findBatchClaimLeaseExpiresAt(key, batchId).orElseThrow();
        Instant renewedLease = claimTime.plusSeconds(3600);
        second.renewBatchClaimLease(key, batchId, claimId, renewedLease);
        assertEquals(renewedLease, first.findBatchClaimLeaseExpiresAt(key, batchId).orElseThrow());
        assertTrue(renewedLease.isAfter(originalLease));

        byte[] queueBytes = "queued-attachment".getBytes(StandardCharsets.UTF_8);
        String queueBase64 = Base64.getEncoder().encodeToString(queueBytes);
        UserMessage queued = new UserMessage(
                List.of(new DocumentContent(queueBase64, "text/plain", "queued.txt")), claimTime);
        Usage usage = new Usage(4, 2, 0, 0, 0, 6);
        RunContinuation advanced = new RunContinuation(
                runId,
                operationKey,
                initial.id(),
                1,
                usage,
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
        SessionEntry toolResult = toolResultEntry(
                "entry-post-tool",
                key,
                assistant.id(),
                3,
                callId(batchId, 0),
                "refund_order",
                "done",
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
        assertEquals(1, entries.stream()
                .filter(entry -> entry.payload() instanceof JsonObject object
                        && object.get("type") instanceof JsonString type
                        && "tool-result".equals(type.value()))
                .count());
        SessionEntry checkpoint = entries.getLast();
        JsonObject payload = (JsonObject) checkpoint.payload();
        JsonObject continuation = (JsonObject) payload.get("continuation");
        assertEquals(1, ((JsonNumber) continuation.get("turnIndex")).value().intValue());
        assertEquals(2, ((JsonNumber) continuation.get("correctionAttempts")).value().intValue());
        assertEquals(
                "TOOL_FALLBACK",
                ((JsonString) continuation.get("effectiveStrategy")).value());
        assertTrue(((JsonBoolean) continuation.get("nativeFallbackUsed")).value());
        assertEquals("PT7S", ((JsonString) continuation.get("activeDuration")).value());
        assertEquals(
                6,
                ((JsonNumber) ((JsonObject) continuation.get("totalUsage")).get("totalTokens"))
                        .value()
                        .intValue());
        JsonObject queuedMessage = (JsonObject) ((JsonArray) continuation.get("pendingFollowUps"))
                .values()
                .getFirst();
        JsonObject attachmentBlock = (JsonObject) ((JsonArray) queuedMessage.get("content"))
                .values()
                .getFirst();
        assertEquals("attachment", ((JsonString) attachmentBlock.get("type")).value());
        String attachmentId = ((JsonString) attachmentBlock.get("attachmentId")).value();
        assertArrayEquals(queueBytes, second.findAttachment(key, attachmentId).orElseThrow().content());
        StringBuilder rawLogs = new StringBuilder();
        try (var paths = Files.list(root)) {
            for (Path path : paths.filter(path -> path.toString().endsWith(".jsonl")).toList()) {
                rawLogs.append(Files.readString(path));
            }
        }
        assertFalse(rawLogs.toString().contains(queueBase64));
    }

    /** P1-01: admission and ordinary creation cannot overwrite the same in-memory session. */
    @Test
    void inMemoryChildAdmissionConflictsWithConcurrentSessionCreation() throws Exception {
        InMemorySessionStore store = new InMemorySessionStore();
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        try {
            for (int attempt = 0; attempt < 100; attempt++) {
                String suffix = Integer.toString(attempt);
                SessionKey parentKey = sessionKey("admission-race-parent-" + suffix);
                SessionKey childKey = sessionKey("admission-race-child-" + suffix);
                ChildRunAdmission admission = childAdmission(
                        parentKey,
                        "parent-run-" + suffix,
                        childKey.sessionId(),
                        "child-run-" + suffix,
                        Instant.now());
                CountDownLatch ready = new CountDownLatch(2);
                CountDownLatch start = new CountDownLatch(1);
                AtomicReference<SessionSnapshot> created = new AtomicReference<>();
                AtomicReference<SessionConflictException> createConflict = new AtomicReference<>();
                AtomicReference<Optional<SessionStore.OperationAppendResult>> admitted =
                        new AtomicReference<>();
                AtomicReference<SessionConflictException> admissionConflict = new AtomicReference<>();

                Future<?> createResult = executor.submit(() -> {
                    ready.countDown();
                    start.await(10, TimeUnit.SECONDS);
                    try {
                        created.set(store.createSession(childKey, "manual", Map.of()));
                    } catch (SessionConflictException conflict) {
                        createConflict.set(conflict);
                    }
                    return null;
                });
                Future<?> admissionResult = executor.submit(() -> {
                    ready.countDown();
                    start.await(10, TimeUnit.SECONDS);
                    try {
                        admitted.set(store.admitChildRun(admission));
                    } catch (SessionConflictException conflict) {
                        admissionConflict.set(conflict);
                    }
                    return null;
                });

                assertTrue(ready.await(10, TimeUnit.SECONDS), "race contenders did not become ready");
                start.countDown();
                createResult.get(20, TimeUnit.SECONDS);
                admissionResult.get(20, TimeUnit.SECONDS);

                boolean creationSucceeded = created.get() != null;
                boolean admissionSucceeded = admitted.get() != null && admitted.get().isPresent();
                assertTrue(
                        (creationSucceeded ^ (createConflict.get() != null)),
                        "session creation must either publish or throw a conflict");
                assertTrue(
                        (admissionSucceeded ^ (admissionConflict.get() != null)),
                        "child admission must either publish or throw a conflict");
                assertTrue(creationSucceeded ^ admissionSucceeded, "exactly one operation must succeed");
                assertNotNull(
                        creationSucceeded ? admissionConflict.get() : createConflict.get(),
                        "the losing operation must throw SessionConflictException");
                SessionSnapshot winner = creationSucceeded
                        ? created.get()
                        : admitted.get().orElseThrow().snapshot();
                assertEquals(winner, store.findSession(childKey).orElseThrow());
            }
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    /** P1-12: two independent JSONL stores cannot both consume the last child slot. */
    @Test
    void jsonlChildAdmissionHasExactlyOneWinnerAcrossIndependentStores() throws Exception {
        Path root = directory.resolve("child-admission");
        JsonlSessionStore first = new JsonlSessionStore(root);
        JsonlSessionStore second = new JsonlSessionStore(root);
        SessionKey parentKey = sessionKey("child-parent");
        String parentRunId = "run-parent";
        first.createSession(parentKey, "parent", Map.of());
        SessionEntry parentEntry = textEntry("entry-parent", parentKey, null, 1, "parent", T0);
        first.startRun(
                parentKey,
                0L,
                null,
                EntryBatch.single(parentEntry),
                run(parentKey, parentRunId, RunState.RUNNING, parentEntry.id(), T0),
                "op-parent");
        Instant now = Instant.now();
        ChildRunAdmission one = childAdmission(parentKey, parentRunId, "child-one", "run-child-1", now);
        ChildRunAdmission two = childAdmission(parentKey, parentRunId, "child-two", "run-child-2", now);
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

    /** P1-14: a post-rename directory failure must not delete bodies referenced by the new log. */
    @Test
    void postRenameDirectoryFailurePreservesPublishedAttachmentBodies() throws Exception {
        Path root = directory.resolve("post-rename-attachments");
        JsonlSessionStore store = new JsonlSessionStore(root);
        SessionKey key = sessionKey("post-rename");
        store.createSession(key, "durable", Map.of());
        byte[] bytes = "attachment-body".getBytes(StandardCharsets.UTF_8);
        String digest = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(bytes));
        AttachmentRef reference = new AttachmentRef(
                "att-post-rename",
                MediaModality.TEXT_DOCUMENT,
                "text/plain",
                "note.txt",
                bytes.length,
                digest);
        StoredAttachment attachment = new StoredAttachment(reference, bytes);
        UserMessage message = new UserMessage(
                List.of(new DocumentContent(
                        Base64.getEncoder().encodeToString(bytes), "text/plain", "note.txt")),
                T0);
        JsonObject payload = MessageCodec.toJson(message, ignored -> reference);
        SessionEntry entry = new SessionEntry(
                "entry-with-attachment",
                key.sessionId(),
                null,
                1L,
                EntryType.MESSAGE,
                payload,
                T0);
        AtomicInteger directorySyncs = new AtomicInteger();
        JsonlSessionStore failingStore = new JsonlSessionStore(root, ignored -> {
            if (directorySyncs.incrementAndGet() == 2) {
                throw new IOException("simulated post-rename directory sync failure");
            }
        });

        assertThrows(
                SessionStorageException.class,
                () -> failingStore.appendBatch(
                        key,
                        0L,
                        null,
                        new EntryBatch(List.of(entry), List.of(attachment))));

        assertEquals(2, directorySyncs.get());
        assertEquals(1, store.loadEntries(key).size());
        assertArrayEquals(
                bytes,
                store.findAttachment(key, reference.attachmentId()).orElseThrow().content());
    }

    /** Waits until a thread reaches a monitor/contention wait or terminates. */
    private static void awaitBlocked(Thread thread) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(2).toNanos();
        while (System.nanoTime() < deadline) {
            Thread.State state = thread.getState();
            if (state == Thread.State.BLOCKED
                    || state == Thread.State.WAITING
                    || state == Thread.State.TERMINATED) {
                return;
            }
            Thread.sleep(5L);
        }
        throw new AssertionError("Thread did not block in time: " + thread.getName()
                + " state=" + thread.getState());
    }

    /** Creates one session with a two-entry base and a frozen suspended batch. */
    private static Fixture suspend(
            SessionStore store,
            SessionKey key,
            String batchId,
            int approvalCount,
            Instant expiresAt) {
        store.createSession(key, "session-" + key.sessionId(), Map.of());
        String userId = "user-" + batchId;
        SessionEntry user = textEntry(userId, key, null, 1, "hello", T0);
        store.appendEntries(key, 0L, null, List.of(user));
        String assistantId = "assistant-" + batchId;
        SessionEntry assistant = textEntry(assistantId, key, userId, 2, "calling", T0);
        SuspendedToolBatch batch = StoreTestFixtures.suspendedBatch(
                key, batchId, assistantId, 2L, assistantId, "run-" + batchId, approvalCount, expiresAt);
        store.suspendBatch(key, 1L, userId, assistant, batch);
        return new Fixture(batch, assistantId);
    }

    /** Builds one minimal continuation checkpoint. */
    private static RunContinuation continuation(String runId) {
        return new RunContinuation(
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
    }

    /** Builds one valid durable run record. */
    private static StoredRun run(
            SessionKey key, String runId, RunState state, String firstEntryId, Instant createdAt) {
        return new StoredRun(
                key,
                runId,
                state,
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
                createdAt,
                createdAt,
                null);
    }

    /** Builds one complete child aggregate competing for a single parent-run admission slot. */
    private static ChildRunAdmission childAdmission(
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

    /** Builds one session key in the default test partition. */
    private static SessionKey sessionKey(String sessionId) {
        return new SessionKey("tenant-a", "user-a", sessionId);
    }

    /** Builds one canonical text message session entry. */
    private static SessionEntry textEntry(
            String id, SessionKey key, String parentId, long revision, String text, Instant createdAt) {
        return SessionEntry.message(
                id,
                key.sessionId(),
                parentId,
                revision,
                new UserMessage(List.of(TextContent.of(text)), createdAt),
                createdAt);
    }

    /** Builds one canonical tool-result message entry. */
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

    /** Returns the deterministic frozen tool-call identity for a batch index. */
    private static String callId(String batchId, int index) {
        return "call-" + batchId + "-" + (index + 1);
    }

    /** Action executed against one fresh store implementation. */
    @FunctionalInterface
    private interface StoreAction {
        void run(SessionStore store);
    }

    /** Suspended batch fixture pairing the frozen batch and assistant entry identity. */
    private record Fixture(SuspendedToolBatch batch, String assistantId) {
    }
}
