/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.store.jdbc.session;

import io.github.kongweiguang.ja.agent.domain.session.AttachmentRef;
import io.github.kongweiguang.ja.agent.domain.session.EntryType;
import io.github.kongweiguang.ja.agent.domain.session.MessageCodec;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.StoredAttachment;
import io.github.kongweiguang.ja.agent.infrastructure.store.StoreRecordCodec;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import io.github.kongweiguang.ja.ai.domain.model.MediaModality;
import io.github.kongweiguang.ja.store.jdbc.JdbcValues;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * JDBC DAO for binary {@code ja_attachment} rows tied to {@code ja_entry} content blocks.
 *
 * <p>Accepts a caller-owned {@link Connection} and never commits or rolls back.
 *
 * @author kongweiguang
 */
public final class JdbcAttachmentDao {
    private static final String SELECT_META_BY_ID =
            "SELECT attachment_id, modality, mime_type, file_name, size_bytes, sha256 "
                    + "FROM ja_attachment "
                    + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? "
                    + "AND attachment_id = ?";

    private static final String SELECT_FULL_BY_ID =
            "SELECT attachment_id, modality, mime_type, file_name, size_bytes, sha256, content_data "
                    + "FROM ja_attachment "
                    + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? "
                    + "AND attachment_id = ?";

    private static final String INSERT_ATTACHMENT =
            "INSERT INTO ja_attachment ("
                    + "tenant_id, user_id, session_id, attachment_id, entry_id, block_index, "
                    + "modality, mime_type, file_name, size_bytes, sha256, content_data, created_at_ms"
                    + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    /** Validates attachment references and persists new binary rows after entries are inserted. */
    public void validateAndInsert(
            Connection connection,
            SessionKey key,
            List<SessionEntry> batchEntries,
            List<StoredAttachment> attachments,
            Instant now) throws SQLException {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(batchEntries, "batchEntries");
        Objects.requireNonNull(attachments, "attachments");
        Objects.requireNonNull(now, "now");

        Map<String, StoredAttachment> batchById = new LinkedHashMap<>();
        Map<String, AttachmentRef> existingMetaCache = new HashMap<>();
        for (StoredAttachment attachment : attachments) {
            Objects.requireNonNull(attachment, "attachment");
            AttachmentRef ref = attachment.reference();
            StoredAttachment duplicate = batchById.putIfAbsent(ref.attachmentId(), attachment);
            if (duplicate != null && !duplicate.reference().equals(ref)) {
                throw JaException.invalidAttachment(
                        "Duplicate conflicting attachment id in batch: " + ref.attachmentId());
            }
            AttachmentRef existing = findMetadataCached(
                    connection, key, ref.attachmentId(), existingMetaCache);
            if (existing != null && !existing.equals(ref)) {
                throw JaException.invalidAttachment(
                        "Conflicting attachment metadata for id: " + ref.attachmentId());
            }
        }

        Map<String, EntryBlockLocation> firstLocationById = new LinkedHashMap<>();
        for (SessionEntry entry : batchEntries) {
            if (entry.type() != EntryType.MESSAGE) {
                continue;
            }
            List<AttachmentRef> refs = MessageCodec.extractAttachmentRefs(entry.payload());
            if (refs.isEmpty()) {
                continue;
            }
            Map<String, Integer> blockIndices = resolveContentBlockIndices(entry.payload());
            for (int ordinal = 0; ordinal < refs.size(); ordinal++) {
                AttachmentRef ref = refs.get(ordinal);
                StoredAttachment fromBatch = batchById.get(ref.attachmentId());
                AttachmentRef known = fromBatch != null
                        ? fromBatch.reference()
                        : findMetadataCached(connection, key, ref.attachmentId(), existingMetaCache);
                if (known == null) {
                    throw JaException.invalidAttachment(
                            "Entry '" + entry.id() + "' references unknown attachment: "
                                    + ref.attachmentId());
                }
                if (!known.equals(ref)) {
                    throw JaException.invalidAttachment(
                            "Entry '" + entry.id()
                                    + "' attachment reference mismatches stored metadata: "
                                    + ref.attachmentId());
                }
                int blockIndex = blockIndices.getOrDefault(ref.attachmentId(), ordinal);
                firstLocationById.putIfAbsent(
                        ref.attachmentId(), new EntryBlockLocation(entry.id(), blockIndex));
            }
        }

        try (PreparedStatement statement = connection.prepareStatement(INSERT_ATTACHMENT)) {
            for (StoredAttachment attachment : batchById.values()) {
                AttachmentRef ref = attachment.reference();
                if (existingMetaCache.get(ref.attachmentId()) != null) {
                    continue;
                }
                EntryBlockLocation location = firstLocationById.get(ref.attachmentId());
                if (location == null) {
                    throw JaException.invalidAttachment(
                            "Attachment '" + ref.attachmentId()
                                    + "' must be referenced by a MESSAGE entry in the same batch");
                }
                JdbcValues.bindSessionKey(statement, 1, key);
                statement.setString(4, ref.attachmentId());
                statement.setString(5, location.entryId());
                statement.setInt(6, location.blockIndex());
                statement.setString(7, ref.modality().name());
                statement.setString(8, ref.mimeType());
                JdbcValues.setNullableString(statement, 9, ref.fileName());
                statement.setLong(10, ref.sizeBytes());
                statement.setString(11, ref.sha256());
                statement.setBytes(12, attachment.content());
                statement.setLong(13, now.toEpochMilli());
                statement.executeUpdate();
            }
        }
    }

    /** Validates entry attachment references without inserting any binary payloads. */
    public void validateEntryReferences(
            Connection connection, SessionKey key, List<SessionEntry> batchEntries)
            throws SQLException {
        validateAndInsert(connection, key, batchEntries, List.of(), Instant.EPOCH);
    }

    /** Loads a full stored attachment payload scoped by session and attachment identity. */
    public Optional<StoredAttachment> find(
            Connection connection, SessionKey key, String attachmentId) throws SQLException {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(attachmentId, "attachmentId");
        try (PreparedStatement statement = connection.prepareStatement(SELECT_FULL_BY_ID)) {
            JdbcValues.bindSessionKey(statement, 1, key);
            statement.setString(4, attachmentId);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    return Optional.empty();
                }
                AttachmentRef ref = mapMetadata(rows);
                byte[] bytes = JdbcValues.readBinary(rows, "content_data");
                return Optional.of(new StoredAttachment(ref, bytes));
            }
        }
    }

    /** Loads attachment metadata only, avoiding binary materialization during validation. */
    public Optional<AttachmentRef> findMetadata(
            Connection connection, SessionKey key, String attachmentId) throws SQLException {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(attachmentId, "attachmentId");
        try (PreparedStatement statement = connection.prepareStatement(SELECT_META_BY_ID)) {
            JdbcValues.bindSessionKey(statement, 1, key);
            statement.setString(4, attachmentId);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(mapMetadata(rows)) : Optional.empty();
            }
        }
    }

    private AttachmentRef findMetadataCached(
            Connection connection,
            SessionKey key,
            String attachmentId,
            Map<String, AttachmentRef> cache) throws SQLException {
        if (cache.containsKey(attachmentId)) {
            return cache.get(attachmentId);
        }
        AttachmentRef loaded = findMetadata(connection, key, attachmentId).orElse(null);
        cache.put(attachmentId, loaded);
        return loaded;
    }

    private static Map<String, Integer> resolveContentBlockIndices(JsonValue payload) {
        Map<String, Integer> result = new HashMap<>();
        if (!(payload instanceof JsonObject object)) {
            return result;
        }
        JsonValue content = object.get("content");
        if (!(content instanceof JsonArray array)) {
            return result;
        }
        List<JsonValue> blocks = array.values();
        for (int index = 0; index < blocks.size(); index++) {
            JsonValue block = blocks.get(index);
            if (!(block instanceof JsonObject blockObject)) {
                continue;
            }
            if (blockObject.get("type") instanceof JsonString type
                    && "attachment".equals(type.value())) {
                AttachmentRef ref = StoreRecordCodec.attachmentRefFromJson(blockObject);
                result.putIfAbsent(ref.attachmentId(), index);
            }
        }
        return result;
    }

    private static AttachmentRef mapMetadata(ResultSet row) throws SQLException {
        return new AttachmentRef(
                row.getString("attachment_id"),
                MediaModality.valueOf(row.getString("modality")),
                row.getString("mime_type"),
                row.getString("file_name"),
                row.getLong("size_bytes"),
                row.getString("sha256"));
    }

    /** First entry and content-block coordinate owning an attachment row. */
    private record EntryBlockLocation(String entryId, int blockIndex) {
    }
}
