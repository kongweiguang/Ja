/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.store.jdbc;

import io.github.kongweiguang.ja.ai.domain.json.JsonCodec;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import io.github.kongweiguang.ja.agent.domain.session.EntryType;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.domain.session.SessionStorageException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Maps the store's relational rows to domain objects while keeping all JSON handling behind {@link JsonCodec}.
 *
 * @author kongweiguang
 */
final class JdbcSessionCodec {
    private final JsonCodec codec;

    /** Creates a row codec with the host-supplied JSON strategy. */
    JdbcSessionCodec(JsonCodec codec) {
        this.codec = Objects.requireNonNull(codec, "codec");
    }

    /** Encodes string metadata as an object so ordering and Unicode survive a database round trip. */
    String metadataToJson(Map<String, String> metadata) {
        Objects.requireNonNull(metadata, "metadata");
        JsonObject.Builder object = JsonObject.builder();
        metadata.forEach(object::put);
        try {
            return codec.toJson(object.build());
        } catch (RuntimeException error) {
            throw new SessionStorageException("Cannot serialize session metadata", error);
        }
    }

    /** Decodes metadata and rejects non-string values as corrupt durable state. */
    Map<String, String> metadataFromJson(String json) {
        try {
            JsonValue value = codec.parse(Objects.requireNonNull(json, "metadata_json"));
            if (!(value instanceof JsonObject object)) {
                throw new SessionStorageException("Session metadata is not a JSON object", null);
            }
            Map<String, String> metadata = new LinkedHashMap<>();
            object.fields().forEach((name, item) -> {
                if (!(item instanceof JsonString string)) {
                    throw new SessionStorageException(
                            "Session metadata value is not a string: " + name, null);
                }
                metadata.put(name, string.value());
            });
            return metadata;
        } catch (SessionStorageException error) {
            throw error;
        } catch (RuntimeException error) {
            throw new SessionStorageException("Cannot deserialize session metadata", error);
        }
    }

    /** Encodes an arbitrary entry payload, including scalar and JSON-null payloads. */
    String payloadToJson(JsonValue payload) {
        Objects.requireNonNull(payload, "payload");
        try {
            return codec.toJson(payload);
        } catch (RuntimeException error) {
            throw new SessionStorageException("Cannot serialize session entry payload", error);
        }
    }

    /** Decodes an arbitrary entry payload without assuming an object root. */
    JsonValue payloadFromJson(String json) {
        try {
            return codec.parse(Objects.requireNonNull(json, "payload_json"));
        } catch (RuntimeException error) {
            throw new SessionStorageException("Cannot deserialize session entry payload", error);
        }
    }

    /** Reads one session header from the explicit column list used by the store. */
    SessionSnapshot snapshotFrom(ResultSet row) throws SQLException {
        try {
            return new SessionSnapshot(
                    new SessionKey(
                            row.getString("tenant_id"),
                            row.getString("user_id"),
                            row.getString("id")),
                    row.getLong("version"),
                    row.getString("tip_entry_id"),
                    row.getString("title"),
                    metadataFromJson(row.getString("metadata_json")),
                    Instant.ofEpochMilli(row.getLong("created_at_ms")),
                    Instant.ofEpochMilli(row.getLong("updated_at_ms")));
        } catch (SessionStorageException error) {
            throw error;
        } catch (RuntimeException error) {
            throw new SessionStorageException("Cannot map session header row", error);
        }
    }

    /** Reads one append-only entry from the explicit column list used by the store. */
    SessionEntry entryFrom(ResultSet row) throws SQLException {
        try {
            return new SessionEntry(
                    row.getString("id"),
                    row.getString("session_id"),
                    row.getString("parent_id"),
                    row.getLong("revision"),
                    EntryType.valueOf(row.getString("entry_type")),
                    payloadFromJson(row.getString("payload_json")),
                    Instant.ofEpochMilli(row.getLong("created_at_ms")));
        } catch (SessionStorageException error) {
            throw error;
        } catch (RuntimeException error) {
            throw new SessionStorageException("Cannot map session entry row", error);
        }
    }
}
