/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.infrastructure.store;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.session.AttachmentRef;
import io.github.kongweiguang.ja.agent.domain.session.EntryBatch;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.domain.session.StoredAttachment;
import io.github.kongweiguang.ja.ai.domain.model.MediaModality;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies large binary attachments persist, survive JSONL restart, stay session scoped, and delete cleanly.
 *
 * @author kongweiguang
 */
class JsonlAttachmentRecoveryTest {
    private static final java.time.Instant T0 = StoreTestFixtures.T0;

    /** Writes a payload larger than 64 KiB and verifies recovery, isolation, and deletion cleanup. */
    @Test
    void largeAttachmentSurvivesRestartIsScopedAndDeletedWithSession(@TempDir Path directory)
            throws Exception {
        Path root = directory.resolve("store");
        JsonlSessionStore store = new JsonlSessionStore(root);
        SessionKey key = new SessionKey("tenant-a", "user-a", "attachments");
        SessionKey otherSession = new SessionKey("tenant-a", "user-a", "attachments-other");
        store.createSession(key, "attachments", Map.of());
        store.createSession(otherSession, "other", Map.of());

        int size = 70 * 1024 + 137;
        byte[] payload = new byte[size];
        for (int index = 0; index < payload.length; index++) {
            payload[index] = (byte) ((index * 31 + 17) & 0xff);
        }
        StoredAttachment attachment = StoreTestFixtures.attachment(
                "large-attachment-1", MediaModality.PDF, "application/pdf", "report.pdf", payload);
        SessionEntry entry = StoreTestFixtures.messageEntry("e1", key, null, 1L, "with attachment", T0);
        SessionSnapshot created = store.appendBatch(
                key, 0L, null, new EntryBatch(List.of(entry), List.of(attachment)));
        assertEquals(1L, created.version());
        assertEquals("e1", created.tipEntryId());

        Path attachmentDirectory = attachmentDirectories(root).stream().findFirst().orElseThrow();
        try (var files = Files.list(attachmentDirectory)) {
            List<Path> binaries = files.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".bin"))
                    .toList();
            assertEquals(1, binaries.size());
            assertEquals((long) size, Files.size(binaries.getFirst()));
        }

        JsonlSessionStore reopened = new JsonlSessionStore(root);
        assertEquals(created, reopened.findSession(key).orElseThrow());
        assertEquals(1, reopened.loadEntries(key).size());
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

        reopened.deleteSession(key);

        assertTrue(reopened.findSession(key).isEmpty());
        assertTrue(reopened.findAttachment(key, "large-attachment-1").isEmpty());
        assertTrue(attachmentDirectories(root).isEmpty());
        assertTrue(reopened.findSession(otherSession).isPresent());

        JsonlSessionStore afterDelete = new JsonlSessionStore(root);
        assertTrue(afterDelete.findSession(key).isEmpty());
        assertTrue(afterDelete.findAttachment(key, "large-attachment-1").isEmpty());
        assertTrue(afterDelete.findSession(otherSession).isPresent());
        assertNoTempFiles(root);
    }

    /** Returns all per-session attachment directories under the store root. */
    private static List<Path> attachmentDirectories(Path root) throws IOException {
        try (var files = Files.list(root)) {
            return files.filter(Files::isDirectory)
                    .filter(path -> path.getFileName().toString().endsWith(".attachments"))
                    .toList();
        }
    }

    /** Asserts no temporary files remain under the store root. */
    private static void assertNoTempFiles(Path root) throws IOException {
        try (var paths = Files.walk(root)) {
            List<Path> temps = paths.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".tmp"))
                    .toList();
            assertTrue(temps.isEmpty(), "temporary files remain: " + temps);
        }
    }
}
