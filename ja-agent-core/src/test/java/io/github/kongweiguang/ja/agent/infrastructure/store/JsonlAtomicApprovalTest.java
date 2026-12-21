/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.infrastructure.store;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalDecision;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalSubmission;
import io.github.kongweiguang.ja.agent.domain.approval.SuspendedToolBatch;
import io.github.kongweiguang.ja.agent.domain.session.EntryBatch;
import io.github.kongweiguang.ja.agent.domain.session.SessionConflictException;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.domain.session.StoredAttachment;
import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.model.MediaModality;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies failed or rejected JSONL transactions never leave partial entries, bad batches, or temp files.
 *
 * @author kongweiguang
 */
class JsonlAtomicApprovalTest {
    private static final java.time.Instant T0 = StoreTestFixtures.T0;

    /** Rejected suspend, cancel, and direct writes leave the persisted log byte-for-byte unchanged. */
    @Test
    void failedApprovalTransactionsLeavePersistedLogUnchanged(@TempDir Path directory) throws Exception {
        Path root = directory.resolve("store");
        JsonlSessionStore store = new JsonlSessionStore(root);
        SessionKey key = new SessionKey("tenant-a", "user-a", "atomic-session");
        store.createSession(key, "atomic", Map.of());
        SessionEntry userEntry = StoreTestFixtures.messageEntry("u1", key, null, 1L, "hello", T0);
        store.appendEntries(key, 0L, null, List.of(userEntry));
        Path dataFile = singleSessionFile(root);
        byte[] before = Files.readAllBytes(dataFile);

        String assistantId = "a1";
        SessionEntry assistantEntry = StoreTestFixtures.messageEntry(
                assistantId, key, userEntry.id(), 2L, "assistant", T0.plusSeconds(1));
        SuspendedToolBatch batch = StoreTestFixtures.suspendedBatch(
                key,
                "batch-atomic",
                assistantId,
                2L,
                assistantId,
                "run-atomic",
                2,
                T0.plusSeconds(3600));

        assertThrows(
                SessionConflictException.class,
                () -> store.suspendBatch(key, 1L, "wrong-tip", assistantEntry, batch));
        assertArrayEquals(before, Files.readAllBytes(dataFile));
        assertNoTempFiles(root);

        SessionEntry badRevision = StoreTestFixtures.messageEntry(
                assistantId, key, userEntry.id(), 9L, "assistant", T0.plusSeconds(1));
        JaException invalidEntry = assertThrows(
                JaException.class,
                () -> store.suspendBatch(key, 1L, userEntry.id(), badRevision, batch));
        assertEquals(JaErrorCode.INVALID_ARGUMENT, invalidEntry.errorCode());
        assertArrayEquals(before, Files.readAllBytes(dataFile));

        JsonlSessionStore afterFailedSuspend = new JsonlSessionStore(root);
        assertEquals(1L, afterFailedSuspend.findSession(key).orElseThrow().version());
        assertEquals(1, afterFailedSuspend.loadEntries(key).size());
        assertTrue(afterFailedSuspend.findOpenBatch(key).isEmpty());

        store.suspendBatch(key, 1L, userEntry.id(), assistantEntry, batch);
        byte[] suspendedBytes = Files.readAllBytes(dataFile);
        assertThrows(
                JaException.class,
                () -> store.appendEntries(
                        key,
                        2L,
                        assistantId,
                        List.of(StoreTestFixtures.messageEntry(
                                "blocked", key, assistantId, 3L, "blocked", T0.plusSeconds(2)))));
        assertArrayEquals(suspendedBytes, Files.readAllBytes(dataFile));

        assertApprovalConflict(() -> store.cancelWaitingBatch(
                key,
                "batch-atomic",
                99L,
                List.of(StoreTestFixtures.messageEntry(
                        "cancel", key, assistantId, 3L, "cancel", T0.plusSeconds(3))),
                T0.plusSeconds(4)));
        assertArrayEquals(suspendedBytes, Files.readAllBytes(dataFile));
        assertNoTempFiles(root);

        JsonlSessionStore afterFailedCancel = new JsonlSessionStore(root);
        SessionSnapshot snapshot = afterFailedCancel.findSession(key).orElseThrow();
        assertEquals(2L, snapshot.version());
        assertEquals(assistantId, snapshot.tipEntryId());
        assertEquals(2, afterFailedCancel.loadEntries(key).size());
        assertEquals(
                ApprovalBatchStatus.WAITING,
                afterFailedCancel.findOpenBatch(key).orElseThrow().state());
    }

    /** Unsafe attachment identities fail atomically without appending entries or creating payload files. */
    @Test
    void unsafeAttachmentRejectedWithoutPartialBatchOrPayloadFiles(@TempDir Path directory)
            throws Exception {
        Path root = directory.resolve("store");
        JsonlSessionStore store = new JsonlSessionStore(root);
        SessionKey key = new SessionKey("tenant-a", "user-a", "unsafe-attachment");
        store.createSession(key, "atomic", Map.of());
        SessionEntry first = StoreTestFixtures.messageEntry("e1", key, null, 1L, "one", T0);
        store.appendEntries(key, 0L, null, List.of(first));
        Path dataFile = singleSessionFile(root);
        byte[] before = Files.readAllBytes(dataFile);

        StoredAttachment unsafe = new StoredAttachment(
                new io.github.kongweiguang.ja.agent.domain.session.AttachmentRef(
                        "../escape",
                        MediaModality.TEXT_DOCUMENT,
                        "text/plain",
                        "escape.txt",
                        3L,
                        StoreTestFixtures.sha256Hex(new byte[] {1, 2, 3})),
                new byte[] {1, 2, 3});
        SessionEntry second = StoreTestFixtures.messageEntry(
                "e2", key, first.id(), 2L, "two", T0.plusSeconds(1));
        EntryBatch batch = new EntryBatch(List.of(second), List.of(unsafe));

        JaException error = assertThrows(
                JaException.class,
                () -> store.appendBatch(key, 1L, first.id(), batch));
        assertEquals(JaErrorCode.INVALID_ARGUMENT, error.errorCode());
        assertArrayEquals(before, Files.readAllBytes(dataFile));
        assertTrue(attachmentDirectories(root).isEmpty());
        assertFalse(Files.exists(directory.resolve("escape")), "must not escape the session store root");
        assertNoTempFiles(root);

        JsonlSessionStore reopened = new JsonlSessionStore(root);
        assertEquals(1L, reopened.findSession(key).orElseThrow().version());
        assertEquals(1, reopened.loadEntries(key).size());
        JaException unsafeRead = assertThrows(
                JaException.class,
                () -> reopened.findAttachment(key, "../escape"));
        assertEquals(JaErrorCode.INVALID_ARGUMENT, unsafeRead.errorCode());
    }

    /** Orphan log temp files are cleaned without disturbing the committed session state. */
    @Test
    void orphanTempFilesAreCleanedBeforeNextCommit(@TempDir Path directory) throws Exception {
        Path root = directory.resolve("store");
        JsonlSessionStore store = new JsonlSessionStore(root);
        SessionKey key = new SessionKey("tenant-a", "user-a", "temp-cleanup");
        store.createSession(key, "cleanup", Map.of());
        SessionEntry first = StoreTestFixtures.messageEntry("e1", key, null, 1L, "one", T0);
        store.appendEntries(key, 0L, null, List.of(first));
        Path dataFile = singleSessionFile(root);
        Path orphan = root.resolve(dataFile.getFileName() + ".orphan.tmp");
        Files.write(orphan, new byte[] {1, 2, 3});
        assertTrue(Files.exists(orphan));

        SessionEntry second = StoreTestFixtures.messageEntry(
                "e2", key, first.id(), 2L, "two", T0.plusSeconds(1));
        store.appendEntries(key, 1L, first.id(), List.of(second));

        assertFalse(Files.exists(orphan));
        assertNoTempFiles(root);
        JsonlSessionStore reopened = new JsonlSessionStore(root);
        assertEquals(2L, reopened.findSession(key).orElseThrow().version());
        assertEquals(2, reopened.loadEntries(key).size());
    }

    /** Finds the single session log file in a fresh store root. */
    private static Path singleSessionFile(Path root) throws IOException {
        try (var files = Files.list(root)) {
            return files.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".jsonl"))
                    .findFirst()
                    .orElseThrow();
        }
    }

    /** Returns any attachment directories currently present under the store root. */
    private static List<Path> attachmentDirectories(Path root) throws IOException {
        try (var files = Files.list(root)) {
            return files.filter(Files::isDirectory)
                    .filter(path -> path.getFileName().toString().endsWith(".attachments"))
                    .toList();
        }
    }

    /** Asserts no temporary files remain anywhere under the store root. */
    private static void assertNoTempFiles(Path root) throws IOException {
        try (var paths = Files.walk(root)) {
            List<Path> temps = paths.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".tmp"))
                    .toList();
            assertTrue(temps.isEmpty(), "temporary files remain: " + temps);
        }
    }

    /** Asserts an approval lifecycle conflict carries the dedicated error code. */
    private static void assertApprovalConflict(org.junit.jupiter.api.function.Executable executable) {
        JaException error = assertThrows(JaException.class, executable);
        assertEquals(JaErrorCode.APPROVAL_CONFLICT, error.errorCode());
        assertEquals("A0409", error.code());
    }
}
