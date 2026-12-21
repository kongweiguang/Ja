/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.infrastructure.store;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonNull;
import io.github.kongweiguang.ja.ai.domain.json.JsonNumber;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import io.github.kongweiguang.ja.agent.domain.session.AttachmentRef;
import io.github.kongweiguang.ja.agent.domain.session.EntryType;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.ai.infrastructure.json.JacksonJsonCodec;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Private JSONL wire codec for session headers, entries, and idempotency records.
 *
 * @author kongweiguang
 */
final class SessionStoreJson {
    private static final JacksonJsonCodec CODEC = new JacksonJsonCodec();

    /** Prevents instantiation. */
    private SessionStoreJson() {
    }

    /** Serializes one complete log line. */
    static String line(
            String kind,
            SessionSnapshot snapshot,
            List<SessionEntry> entries,
            String operationKey,
            String runId) {
        return line(kind, snapshot, entries, operationKey, runId, null);
    }

    /** Serializes one complete log line including optional attachment metadata references. */
    static String line(
            String kind,
            SessionSnapshot snapshot,
            List<SessionEntry> entries,
            String operationKey,
            String runId,
            List<AttachmentRef> attachments) {
        JsonObject.Builder line = JsonObject.builder().put("kind", kind);
        if (snapshot != null) {
            line.put("snapshot", snapshotToJson(snapshot));
        }
        if (entries != null) {
            List<JsonValue> values = new ArrayList<>();
            entries.forEach(entry -> values.add(entryToJson(entry)));
            line.put("entries", JsonArray.of(values));
        }
        if (operationKey != null) {
            line.put("operationKey", operationKey);
        }
        if (runId != null) {
            line.put("runId", runId);
        }
        if (attachments != null && !attachments.isEmpty()) {
            List<JsonValue> values = new ArrayList<>();
            attachments.forEach(reference -> values.add(StoreRecordCodec.attachmentRefToJson(reference)));
            line.put("attachments", JsonArray.of(values));
        }
        return CODEC.toJson(line.build());
    }

    /** Serializes one already constructed JSON record line. */
    static String toJson(JsonObject object) {
        return CODEC.toJson(object);
    }

    /** Builds the canonical JSON array for a list of session entries. */
    static JsonArray entriesToJson(List<SessionEntry> entries) {
        List<JsonValue> values = new ArrayList<>();
        entries.forEach(entry -> values.add(entryToJson(entry)));
        return JsonArray.of(values);
    }

    /** Builds the canonical JSON array for attachment metadata references. */
    static JsonArray attachmentRefsToJson(List<AttachmentRef> attachments) {
        List<JsonValue> values = new ArrayList<>();
        attachments.forEach(reference -> values.add(StoreRecordCodec.attachmentRefToJson(reference)));
        return JsonArray.of(values);
    }

    /** Parses one log line at the file trust boundary. */
    static JsonObject parseLine(String line) {
        return CODEC.parseObject(line);
    }

    /** Encodes a session header with explicit null tip and title values. */
    static JsonObject snapshotToJson(SessionSnapshot snapshot) {
        JsonObject.Builder metadata = JsonObject.builder();
        snapshot.metadata().forEach(metadata::put);
        return JsonObject.builder()
                .put("tenantId", snapshot.key().tenantId())
                .put("userId", snapshot.key().userId())
                .put("sessionId", snapshot.sessionId())
                .put("version", snapshot.version())
                .put("tipEntryId", nullable(snapshot.tipEntryId()))
                .put("title", nullable(snapshot.title()))
                .put("metadata", metadata.build())
                .put("createdAt", snapshot.createdAt().toString())
                .put("updatedAt", snapshot.updatedAt().toString())
                .build();
    }

    /** Decodes and validates a session header. */
    static SessionSnapshot snapshotFromJson(JsonValue value) {
        JsonObject object = requireObject(value, "snapshot");
        Map<String, String> metadata = new LinkedHashMap<>();
        requireObject(object.get("metadata"), "metadata")
                .fields()
                .forEach((name, item) -> metadata.put(name, requiredStringValue(item, "metadata value")));
        return new SessionSnapshot(
                new SessionKey(
                        requiredString(object, "tenantId"),
                        requiredString(object, "userId"),
                        requiredString(object, "sessionId")),
                requiredLong(object, "version"),
                nullableString(object, "tipEntryId"),
                nullableString(object, "title"),
                metadata,
                Instant.parse(requiredString(object, "createdAt")),
                Instant.parse(requiredString(object, "updatedAt")));
    }

    /** Encodes one append-only entry and its arbitrary JSON payload. */
    static JsonObject entryToJson(SessionEntry entry) {
        return JsonObject.builder()
                .put("id", entry.id())
                .put("sessionId", entry.sessionId())
                .put("parentId", nullable(entry.parentId()))
                .put("revision", entry.revision())
                .put("type", entry.type().name())
                .put("payload", entry.payload())
                .put("createdAt", entry.createdAt().toString())
                .build();
    }

    /** Decodes one append-only entry. */
    static SessionEntry entryFromJson(JsonValue value) {
        JsonObject object = requireObject(value, "entry");
        JsonValue payload = object.get("payload");
        if (payload == null) {
            throw JaException.protocolError("Missing entry payload");
        }
        return new SessionEntry(
                requiredString(object, "id"),
                requiredString(object, "sessionId"),
                nullableString(object, "parentId"),
                requiredLong(object, "revision"),
                EntryType.valueOf(requiredString(object, "type")),
                payload,
                Instant.parse(requiredString(object, "createdAt")));
    }

    /** Reads a required string field. */
    static String requiredString(JsonObject object, String name) {
        return requiredStringValue(object.get(name), name);
    }

    /** Reads a required string value. */
    private static String requiredStringValue(JsonValue value, String name) {
        if (!(value instanceof JsonString string)) {
            throw JaException.protocolError("Expected string field: " + name);
        }
        return string.value();
    }

    /** Reads an optional nullable string field for replay metadata. */
    static String optionalString(JsonObject object, String name) {
        return nullableString(object, name);
    }

    /** Reads a nullable string field. */
    private static String nullableString(JsonObject object, String name) {
        JsonValue value = object.get(name);
        if (value == null || value instanceof JsonNull) {
            return null;
        }
        return requiredStringValue(value, name);
    }

    /** Converts a nullable string to JSON. */
    private static JsonValue nullable(String value) {
        return value == null ? JsonNull.INSTANCE : new JsonString(value);
    }

    /** Reads an exact long field. */
    private static long requiredLong(JsonObject object, String name) {
        if (!(object.get(name) instanceof JsonNumber number)) {
            throw JaException.protocolError("Expected numeric field: " + name);
        }
        return number.value().longValueExact();
    }

    /** Reads an object field. */
    private static JsonObject requireObject(JsonValue value, String name) {
        if (!(value instanceof JsonObject object)) {
            throw JaException.protocolError("Expected object field: " + name);
        }
        return object;
    }
}
