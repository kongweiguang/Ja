/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.store.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.session.AttachmentRef;
import io.github.kongweiguang.ja.agent.domain.session.AttachmentWriter;
import io.github.kongweiguang.ja.agent.domain.session.EntryBatch;
import io.github.kongweiguang.ja.agent.domain.session.EntryType;
import io.github.kongweiguang.ja.agent.domain.session.MessageCodec;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.StoredAttachment;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.AttachmentContent;
import io.github.kongweiguang.ja.ai.domain.model.ImageContent;
import io.github.kongweiguang.ja.ai.domain.model.MediaModality;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Verifies large binary attachment storage, metadata references, tenant isolation, and cascades.
 *
 * @author kongweiguang
 */
class JdbcAttachmentStoreTest {
    /** A decoded image over 64 KiB is externalized to the attachment table and materialized back. */
    @ParameterizedTest
    @ValueSource(strings = {"", ";MODE=PostgreSQL"})
    void largeBinaryAttachmentRoundTripsThroughMessageReference(String mode) {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource(mode);
        JdbcSessionStore store = JdbcTestSupport.store(dataSource);
        SessionKey key = new SessionKey("tenant-a", "user-a", "attachments");
        store.createSession(key, "attachments", Map.of());
        byte[] raw = JdbcApprovalTestFixtures.bytes(80_000, 3);
        ImageContent image = new ImageContent(Base64.getEncoder().encodeToString(raw), "image/png");
        UserMessage message = new UserMessage(
                List.of(TextContent.of("inspect"), image), JdbcApprovalTestFixtures.T0);
        List<StoredAttachment> collected = new ArrayList<>();
        AttachmentWriter writer = content -> {
            byte[] bytes = decode(content);
            AttachmentRef reference = new AttachmentRef(
                    "att-large",
                    content.modality(),
                    contentMime(content),
                    null,
                    bytes.length,
                    JdbcApprovalTestFixtures.sha256Hex(bytes));
            collected.add(new StoredAttachment(reference, bytes));
            return reference;
        };
        JsonObject payload = MessageCodec.toJson(message, writer);
        List<AttachmentRef> refs = MessageCodec.extractAttachmentRefs(payload);
        assertEquals(1, refs.size());
        assertEquals("att-large", refs.getFirst().attachmentId());
        SessionEntry entry = new SessionEntry(
                "entry-attachment",
                key.sessionId(),
                null,
                1L,
                EntryType.MESSAGE,
                payload,
                JdbcApprovalTestFixtures.T0);

        store.appendBatch(
                key, 0L, null, new EntryBatch(List.of(entry), List.copyOf(collected)));

        StoredAttachment loaded = store.findAttachment(key, "att-large").orElseThrow();
        assertEquals(refs.getFirst(), loaded.reference());
        assertArrayEquals(raw, loaded.content());
        assertEquals(1, store.loadEntries(key).size());
        assertEquals(
                payload,
                store.loadEntries(key).getFirst().payload());
        assertAttachmentRowLocation(dataSource, key, "att-large", "entry-attachment", 1);
        UserMessage decoded = (UserMessage) MessageCodec.fromJson(payload, reference -> {
            assertEquals(refs.getFirst(), reference);
            return new ImageContent(
                    Base64.getEncoder().encodeToString(loaded.content()), "image/png");
        });
        assertEquals(message, decoded);
    }

    /** Equal attachment ids in other tenants or sessions stay invisible and independently storable. */
    @ParameterizedTest
    @ValueSource(strings = {"", ";MODE=PostgreSQL"})
    void attachmentLookupIsStrictlyScopedByTenantUserAndSession(String mode) throws SQLException {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource(mode);
        JdbcSessionStore store = JdbcTestSupport.store(dataSource);
        SessionKey keyA = new SessionKey("tenant-a", "user-a", "session-shared");
        SessionKey keyB = new SessionKey("tenant-b", "user-a", "session-shared");
        SessionKey otherSession = new SessionKey("tenant-a", "user-a", "session-other");
        byte[] bytesA = JdbcApprovalTestFixtures.bytes(70_000, 1);
        byte[] bytesB = JdbcApprovalTestFixtures.bytes(70_000, 2);
        StoredAttachment attachmentA =
                JdbcApprovalTestFixtures.imageAttachment("shared-attachment", bytesA);
        StoredAttachment attachmentB =
                JdbcApprovalTestFixtures.imageAttachment("shared-attachment", bytesB);
        store.createSession(keyA, "A", Map.of());
        store.createSession(keyB, "B", Map.of());
        store.createSession(otherSession, "other", Map.of());
        store.appendBatch(
                keyA,
                0L,
                null,
                new EntryBatch(
                        List.of(JdbcApprovalTestFixtures.messageEntry(
                                "e1", keyA, null, 1, "a", JdbcApprovalTestFixtures.T0)),
                        List.of(attachmentA)));
        store.appendBatch(
                keyB,
                0L,
                null,
                new EntryBatch(
                        List.of(JdbcApprovalTestFixtures.messageEntry(
                                "e1", keyB, null, 1, "b", JdbcApprovalTestFixtures.T0)),
                        List.of(attachmentB)));

        assertArrayEquals(bytesA, store.findAttachment(keyA, "shared-attachment").orElseThrow().content());
        assertArrayEquals(bytesB, store.findAttachment(keyB, "shared-attachment").orElseThrow().content());
        assertTrue(store.findAttachment(otherSession, "shared-attachment").isEmpty());
        assertTrue(store.findAttachment(
                        new SessionKey("tenant-c", "user-a", "session-shared"),
                        "shared-attachment")
                .isEmpty());
        assertTrue(store.findAttachment(keyA, "missing").isEmpty());

        store.deleteSession(keyA);
        assertTrue(store.findAttachment(keyA, "shared-attachment").isEmpty());
        assertArrayEquals(bytesB, store.findAttachment(keyB, "shared-attachment").orElseThrow().content());
        assertEquals(1, JdbcTestSupport.count(dataSource, JdbcSessionSchema.ATTACHMENT_TABLE));
    }

    /** Deleting the owning entry through the database foreign key cascades attachment rows. */
    @ParameterizedTest
    @ValueSource(strings = {"", ";MODE=PostgreSQL"})
    void deletingEntryCascadesAttachmentRow(String mode) throws SQLException {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource(mode);
        JdbcSessionStore store = JdbcTestSupport.store(dataSource);
        SessionKey key = new SessionKey("tenant-a", "user-a", "attachment-cascade");
        store.createSession(key, "cascade", Map.of());
        StoredAttachment attachment = JdbcApprovalTestFixtures.pdfAttachment(
                "pdf-cascade", JdbcApprovalTestFixtures.bytes(70_000, 8), "report.pdf");
        SessionEntry entry = JdbcApprovalTestFixtures.messageEntry(
                "entry-cascade", key, null, 1, "cascade", JdbcApprovalTestFixtures.T0);
        store.appendBatch(
                key, 0L, null, new EntryBatch(List.of(entry), List.of(attachment)));
        assertEquals(1, JdbcTestSupport.count(dataSource, JdbcSessionSchema.ATTACHMENT_TABLE));
        assertTrue(store.findAttachment(key, "pdf-cascade").isPresent());

        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "DELETE FROM ja_session_entry WHERE tenant_id = ? AND user_id = ? "
                                + "AND session_id = ? AND id = ?")) {
            statement.setString(1, key.tenantId());
            statement.setString(2, key.userId());
            statement.setString(3, key.sessionId());
            statement.setString(4, "entry-cascade");
            assertEquals(1, statement.executeUpdate());
        }

        assertEquals(0, JdbcTestSupport.count(dataSource, JdbcSessionSchema.ATTACHMENT_TABLE));
        assertTrue(store.findAttachment(key, "pdf-cascade").isEmpty());
        assertFalse(store.findSession(key).isEmpty());
    }

    /** Reads the attachment ownership columns to prove block mapping was persisted. */
    private static void assertAttachmentRowLocation(
            JdbcDataSource dataSource,
            SessionKey key,
            String attachmentId,
            String entryId,
            int blockIndex) {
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
        } catch (SQLException error) {
            throw new AssertionError(error);
        }
    }

    /** Decodes inline attachment content for the test writer. */
    private static byte[] decode(AttachmentContent content) {
        if (content instanceof ImageContent image) {
            return Base64.getDecoder().decode(image.base64Data());
        }
        if (content instanceof io.github.kongweiguang.ja.ai.domain.model.DocumentContent document) {
            return Base64.getDecoder().decode(document.base64Data());
        }
        throw new AssertionError("Unsupported attachment content: " + content.getClass());
    }

    /** Returns the normalized MIME type of an inline attachment content block. */
    private static String contentMime(AttachmentContent content) {
        if (content instanceof ImageContent image) {
            return image.mimeType();
        }
        if (content instanceof io.github.kongweiguang.ja.ai.domain.model.DocumentContent document) {
            return document.mimeType();
        }
        throw new AssertionError("Unsupported attachment content: " + content.getClass());
    }
}
