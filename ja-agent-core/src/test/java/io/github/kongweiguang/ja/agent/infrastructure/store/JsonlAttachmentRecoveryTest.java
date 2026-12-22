/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.infrastructure.store;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.execution.ExecutionPhase;
import io.github.kongweiguang.ja.agent.domain.governance.RunAccounting;
import io.github.kongweiguang.ja.agent.domain.run.ExecutionFence;
import io.github.kongweiguang.ja.agent.domain.run.RunKey;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.AttachmentRef;
import io.github.kongweiguang.ja.agent.domain.session.CommitResult;
import io.github.kongweiguang.ja.agent.domain.session.EntryBatch;
import io.github.kongweiguang.ja.agent.domain.session.RunCommit;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.StartRunCommand;
import io.github.kongweiguang.ja.agent.domain.session.StoredAttachment;
import io.github.kongweiguang.ja.agent.domain.session.StoredRun;
import io.github.kongweiguang.ja.ai.domain.model.MediaModality;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies large binary attachments persist, survive JSONL restart, stay session scoped, and delete cleanly.
 *
 * @author kongweiguang
 */
class JsonlAttachmentRecoveryTest {
    private static final Instant T0 = StoreContractTests.T0;

    /** Writes a payload larger than 64 KiB and verifies recovery, isolation, and deletion cleanup. */
    @Test
    void largeAttachmentSurvivesRestartIsScopedAndDeletedWithSession(@TempDir Path directory)
            throws Exception {
        Path root = directory.resolve("store");
        JsonlSessionStore store = new JsonlSessionStore(root);
        SessionKey key = new SessionKey("tenant-a", "user-a", "attachments");
        SessionKey otherSession = new SessionKey("tenant-a", "user-a", "attachments-other");
        store.create(key, "attachments", Map.of());
        store.create(otherSession, "other", Map.of());

        int size = 70 * 1024 + 137;
        byte[] payload = new byte[size];
        for (int index = 0; index < payload.length; index++) {
            payload[index] = (byte) ((index * 31 + 17) & 0xff);
        }
        StoredAttachment attachment = StoreContractTests.attachment(
                "large-attachment-1", MediaModality.PDF, "application/pdf", "report.pdf", payload);
        SessionEntry entry = StoreContractTests.userEntry("e1", key, null, 1L, "with attachment", T0);
        RunKey runKey = RunKey.of(key, "run-att");
        ExecutionFence fence = StoreContractTests.fence("owner-1", 1L, T0.plusSeconds(60));
        StoredRun run = new StoredRun(
                runKey, RunState.RUNNING, ExecutionPhase.PREPARE_TURN, 0L, fence, "e1", null,
                StoreContractTests.profileSnapshot(key), RunAccounting.ZERO, null, null, null, null, 0,
                null, null, null, T0, T0, null);
        CommitResult started = store.start(new StartRunCommand(
                key, 0L, null, new EntryBatch(List.of(entry), List.of(attachment)), run,
                StoreContractTests.checkpoint(runKey, 0L, ExecutionPhase.PREPARE_TURN, "e1", null),
                "op-att", "fp-att", fence, List.of(StoreContractTests.milestone("run_started", "e1"))));
        assertEquals(1L, started.session().version());
        assertEquals("e1", started.session().tipEntryId());

        // Complete the run so the session becomes idle and eligible for deletion.
        store.commit(new RunCommit.FinishRun(
                runKey,
                started.run().revision(),
                "e1",
                fence,
                EntryBatch.of(List.of()),
                StoreContractTests.terminalCopy(started.run(), RunState.COMPLETED, T0.plusSeconds(5)),
                null,
                null,
                null,
                List.of(StoreContractTests.milestone("run_completed", "e1"))));

        Path attachmentDirectory = attachmentDirectories(root).stream().findFirst().orElseThrow();
        try (Stream<Path> files = Files.list(attachmentDirectory)) {
            List<Path> binaries = files.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".bin"))
                    .toList();
            assertEquals(1, binaries.size());
            assertEquals((long) size, Files.size(binaries.getFirst()));
        }

        JsonlSessionStore reopened = new JsonlSessionStore(root);
        assertEquals(1, reopened.readActive(key).activeEntries().size());
        StoredAttachment recovered = reopened.findAttachment(key, "large-attachment-1").orElseThrow();
        AttachmentRef expectedReference = attachment.reference();
        assertEquals(expectedReference, recovered.reference());
        assertArrayEquals(payload, recovered.content());
        byte[] mutated = recovered.content();
        mutated[0] ^= 0x7f;
        assertArrayEquals(payload, reopened.findAttachment(key, "large-attachment-1").orElseThrow().content());

        assertTrue(reopened.findAttachment(otherSession, "large-attachment-1").isEmpty());
        assertTrue(reopened.findAttachment(
                        new SessionKey("tenant-b", "user-a", "attachments"),
                        "large-attachment-1")
                .isEmpty());
        assertTrue(reopened.findAttachment(key, "missing-attachment").isEmpty());

        reopened.delete(key);

        assertTrue(reopened.find(key).isEmpty());
        assertTrue(reopened.findAttachment(key, "large-attachment-1").isEmpty());
        assertTrue(attachmentDirectories(root).isEmpty());
        assertTrue(reopened.find(otherSession).isPresent());

        JsonlSessionStore afterDelete = new JsonlSessionStore(root);
        assertTrue(afterDelete.find(key).isEmpty());
        assertTrue(afterDelete.findAttachment(key, "large-attachment-1").isEmpty());
        assertTrue(afterDelete.find(otherSession).isPresent());
        assertNoTempFiles(root);
    }

    /** Returns all per-session attachment directories under the store root. */
    private static List<Path> attachmentDirectories(Path root) throws IOException {
        try (Stream<Path> files = Files.list(root)) {
            return files.filter(Files::isDirectory)
                    .filter(path -> path.getFileName().toString().endsWith(".attachments"))
                    .toList();
        }
    }

    /** Asserts no temporary files remain under the store root. */
    private static void assertNoTempFiles(Path root) throws IOException {
        try (Stream<Path> paths = Files.walk(root)) {
            List<Path> temps = paths.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".tmp"))
                    .toList();
            assertTrue(temps.isEmpty(), "temporary files remain: " + temps);
        }
    }
}
