/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store.local;

import io.github.kongweiguang.ja.agent.store.codec.MessageCodec;
import io.github.kongweiguang.ja.agent.store.codec.StoreRecordCodec;

import io.github.kongweiguang.ja.agent.execution.RunCheckpoint;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntent;
import io.github.kongweiguang.ja.agent.session.attachment.AttachmentRef;
import io.github.kongweiguang.ja.agent.store.JournalEvent;
import io.github.kongweiguang.ja.agent.session.SessionEntry;
import io.github.kongweiguang.ja.agent.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.store.StoredRun;
import io.github.kongweiguang.ja.agent.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JsonArray;
import io.github.kongweiguang.ja.ai.json.JsonCodec;
import io.github.kongweiguang.ja.ai.json.JsonNull;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.json.JsonString;
import io.github.kongweiguang.ja.ai.json.JsonValue;
import io.github.kongweiguang.ja.ai.json.JacksonJsonCodec;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Package-private JSONL wire serializer for Ja 1.0 session log records.
 *
 * <p>Uses the framework-neutral {@link JsonCodec} port backed by Jackson so no Jackson types escape
 * into store logic, and delegates every domain payload encoding to {@link StoreRecordCodec}.
 *
 * @author kongweiguang
 */
final class SessionStoreJson {
    private static final JsonCodec CODEC = new JacksonJsonCodec();

    /** Prevents instantiation of this stateless wire utility. */
    private SessionStoreJson() {
    }

    /** Serializes a single JSON object into one JSONL line. */
    static String toJson(JsonObject object) {
        return CODEC.toJson(Objects.requireNonNull(object, "object"));
    }

    /** Parses one JSONL line at the filesystem trust boundary. */
    static JsonObject parseLine(String line) {
        return CODEC.parseObject(Objects.requireNonNull(line, "line"));
    }

    /** Builds a {@code session} header creation line. */
    static String sessionLine(SessionSnapshot snapshot) {
        return toJson(JsonObject.builder()
                .put("kind", "session")
                .put("snapshot", StoreRecordCodec.sessionSnapshotToJson(snapshot))
                .build());
    }

    /** Builds a {@code snapshot} header mutation line (branch, metadata update, or archive). */
    static String snapshotLine(SessionSnapshot snapshot) {
        return toJson(JsonObject.builder()
                .put("kind", "snapshot")
                .put("snapshot", StoreRecordCodec.sessionSnapshotToJson(snapshot))
                .build());
    }

    /** Builds an atomic {@code run-start} transaction line. */
    static String runStartLine(
            SessionSnapshot snapshot,
            List<SessionEntry> entries,
            List<AttachmentRef> attachments,
            String operationKey,
            String requestFingerprint,
            StoredRun run,
            RunCheckpoint checkpoint,
            List<JournalEvent> journalEvents) {
        JsonObject.Builder builder = JsonObject.builder()
                .put("kind", "run-start")
                .put("snapshot", StoreRecordCodec.sessionSnapshotToJson(snapshot))
                .put("operationKey", operationKey)
                .put("requestFingerprint", requestFingerprint)
                .put("run", StoreRecordCodec.runToJson(run))
                .put("checkpoint", StoreRecordCodec.runCheckpointToJson(checkpoint));
        putEntries(builder, entries);
        putAttachments(builder, attachments);
        putJournalEvents(builder, journalEvents);
        return toJson(builder.build());
    }

    /** Builds a {@code run-lease} line persisting claim or renew updates. */
    static String runLeaseLine(String kind, StoredRun run) {
        return toJson(JsonObject.builder()
                .put("kind", kind)
                .put("run", StoreRecordCodec.runToJson(run))
                .build());
    }

    /** Builds an atomic {@code run-commit} line capturing the exact delta of any {@code RunCommit}. */
    static String runCommitLine(
            SessionSnapshot snapshot,
            List<SessionEntry> entries,
            List<AttachmentRef> attachments,
            StoredRun run,
            RunCheckpoint checkpoint,
            boolean clearCheckpoint,
            List<ToolIntent> intents,
            List<SuspensionBatch> suspensions,
            List<JournalEvent> journalEvents,
            String resolutionOperationKey,
            String resolutionFingerprint) {
        JsonObject.Builder builder = JsonObject.builder()
                .put("kind", "run-commit")
                .put("snapshot", StoreRecordCodec.sessionSnapshotToJson(snapshot))
                .put("run", StoreRecordCodec.runToJson(run))
                .put("clearCheckpoint", clearCheckpoint);
        if (checkpoint != null) {
            builder.put("checkpoint", StoreRecordCodec.runCheckpointToJson(checkpoint));
        }
        if (resolutionOperationKey != null) {
            builder.put("resolutionOperationKey", resolutionOperationKey);
        }
        if (resolutionFingerprint != null) {
            builder.put("resolutionFingerprint", resolutionFingerprint);
        }
        putEntries(builder, entries);
        putAttachments(builder, attachments);
        putIntents(builder, intents);
        putSuspensions(builder, suspensions);
        putJournalEvents(builder, journalEvents);
        return toJson(builder.build());
    }

    /** Builds a {@code suspension-submit} line persisting the updated suspension batch. */
    static String suspensionSubmitLine(SuspensionBatch batch) {
        return toJson(JsonObject.builder()
                .put("kind", "suspension-submit")
                .put("suspension", StoreRecordCodec.suspensionBatchToJson(batch))
                .build());
    }

    /** Builds a {@code suspension-cancel} line persisting a cancelled suspension batch. */
    static String suspensionCancelLine(SuspensionBatch batch) {
        return toJson(JsonObject.builder()
                .put("kind", "suspension-cancel")
                .put("suspension", StoreRecordCodec.suspensionBatchToJson(batch))
                .build());
    }

    /** Builds an atomic {@code run-cancel} line persisting cancellation intent, state, and closed suspensions. */
    static String runCancelLine(
            SessionSnapshot snapshot,
            StoredRun run,
            boolean clearCheckpoint,
            List<SuspensionBatch> suspensions,
            List<JournalEvent> journalEvents) {
        JsonObject.Builder builder = JsonObject.builder()
                .put("kind", "run-cancel")
                .put("snapshot", StoreRecordCodec.sessionSnapshotToJson(snapshot))
                .put("run", StoreRecordCodec.runToJson(run))
                .put("clearCheckpoint", clearCheckpoint);
        putSuspensions(builder, suspensions);
        putJournalEvents(builder, journalEvents);
        return toJson(builder.build());
    }

    /** Reads a required string field from a parsed JSONL object. */
    static String requiredString(JsonObject object, String name) {
        JsonValue value = object.get(name);
        if (!(value instanceof JsonString string)) {
            throw JaException.protocolError("Expected string field: " + name);
        }
        return string.value();
    }

    /** Reads an optional nullable string field from a parsed JSONL object. */
    static String optionalString(JsonObject object, String name) {
        JsonValue value = object.get(name);
        if (value == null || value instanceof JsonNull) {
            return null;
        }
        if (!(value instanceof JsonString string)) {
            throw JaException.protocolError("Expected nullable string field: " + name);
        }
        return string.value();
    }

    /** Reads an optional boolean field defaulting to {@code false} when absent. */
    static boolean optionalBoolean(JsonObject object, String name) {
        Boolean value = object.getBoolean(name);
        return value != null && value;
    }

    /** Decodes an optional {@code entries} array from a log record. */
    static List<SessionEntry> optionalEntries(JsonObject object) {
        JsonValue value = object.get("entries");
        if (value == null || value instanceof JsonNull) {
            return List.of();
        }
        if (!(value instanceof JsonArray array)) {
            throw JaException.protocolError("entries must be an array");
        }
        List<SessionEntry> entries = new ArrayList<>(array.values().size());
        for (JsonValue item : array.values()) {
            entries.add(StoreRecordCodec.sessionEntryFromJson(item));
        }
        return List.copyOf(entries);
    }

    /** Decodes an optional {@code attachments} metadata array from a log record. */
    static List<AttachmentRef> optionalAttachments(JsonObject object) {
        JsonValue value = object.get("attachments");
        if (value == null || value instanceof JsonNull) {
            return List.of();
        }
        if (!(value instanceof JsonArray array)) {
            throw JaException.protocolError("attachments must be an array");
        }
        List<AttachmentRef> refs = new ArrayList<>(array.values().size());
        for (JsonValue item : array.values()) {
            refs.add(StoreRecordCodec.attachmentRefFromJson(item));
        }
        return List.copyOf(refs);
    }

    /** Decodes an optional {@code intents} array from a log record. */
    static List<ToolIntent> optionalIntents(JsonObject object) {
        JsonValue value = object.get("intents");
        if (value == null || value instanceof JsonNull) {
            return List.of();
        }
        if (!(value instanceof JsonArray array)) {
            throw JaException.protocolError("intents must be an array");
        }
        List<ToolIntent> intents = new ArrayList<>(array.values().size());
        for (JsonValue item : array.values()) {
            intents.add(decodeIntent(item));
        }
        return List.copyOf(intents);
    }

    /** Decodes an optional {@code suspensions} array from a log record. */
    static List<SuspensionBatch> optionalSuspensions(JsonObject object) {
        JsonValue value = object.get("suspensions");
        if (value == null || value instanceof JsonNull) {
            return List.of();
        }
        if (!(value instanceof JsonArray array)) {
            throw JaException.protocolError("suspensions must be an array");
        }
        List<SuspensionBatch> batches = new ArrayList<>(array.values().size());
        for (JsonValue item : array.values()) {
            batches.add(StoreRecordCodec.suspensionBatchFromJson(item));
        }
        return List.copyOf(batches);
    }

    /** Decodes an optional {@code journalEvents} array from a log record. */
    static List<JournalEvent> optionalJournalEvents(JsonObject object) {
        JsonValue value = object.get("journalEvents");
        if (value == null || value instanceof JsonNull) {
            return List.of();
        }
        if (!(value instanceof JsonArray array)) {
            throw JaException.protocolError("journalEvents must be an array");
        }
        List<JournalEvent> events = new ArrayList<>(array.values().size());
        for (JsonValue item : array.values()) {
            events.add(StoreRecordCodec.journalEventFromJson(item));
        }
        return List.copyOf(events);
    }

    /** Appends an {@code entries} array only when non-empty. */
    private static void putEntries(JsonObject.Builder builder, List<SessionEntry> entries) {
        if (entries == null || entries.isEmpty()) {
            return;
        }
        List<JsonValue> encoded = new ArrayList<>(entries.size());
        for (SessionEntry entry : entries) {
            encoded.add(StoreRecordCodec.sessionEntryToJson(entry));
        }
        builder.put("entries", JsonArray.of(encoded));
    }

    /** Appends an {@code attachments} array only when non-empty. */
    private static void putAttachments(JsonObject.Builder builder, List<AttachmentRef> attachments) {
        if (attachments == null || attachments.isEmpty()) {
            return;
        }
        List<JsonValue> encoded = new ArrayList<>(attachments.size());
        for (AttachmentRef ref : attachments) {
            encoded.add(StoreRecordCodec.attachmentRefToJson(ref));
        }
        builder.put("attachments", JsonArray.of(encoded));
    }

    /** Appends an {@code intents} array only when non-empty. */
    private static void putIntents(JsonObject.Builder builder, List<ToolIntent> intents) {
        if (intents == null || intents.isEmpty()) {
            return;
        }
        List<JsonValue> encoded = new ArrayList<>(intents.size());
        for (ToolIntent intent : intents) {
            encoded.add(encodeIntent(intent));
        }
        builder.put("intents", JsonArray.of(encoded));
    }

    /**
     * Encodes a {@link ToolIntent} for JSONL persistence, wrapping non-null results with
     * {@link MessageCodec#encodeIntentResultEnvelope} so {@code projectedResult} survives restarts
     * without changing the shared {@link StoreRecordCodec} record layout.
     */
    private static JsonObject encodeIntent(ToolIntent intent) {
        JsonObject base = StoreRecordCodec.toolIntentToJson(intent);
        if (intent.result() == null) {
            return base;
        }
        JsonObject envelope = MessageCodec.encodeIntentResultEnvelope(
                intent.result(), intent.projectedResult());
        JsonObject.Builder builder = JsonObject.builder();
        base.fields().forEach((name, value) -> builder.put(
                name, "result".equals(name) ? envelope : value));
        return builder.build();
    }

    /**
     * Decodes a {@link ToolIntent} from JSONL, extracting any optional {@code projectedResult}
     * stored inside the backward-compatible {@code result} envelope.
     */
    private static ToolIntent decodeIntent(JsonValue item) {
        ToolIntent base = StoreRecordCodec.toolIntentFromJson(item);
        if (!(item instanceof JsonObject object)
                || !(object.get("result") instanceof JsonObject resultObject)) {
            return base;
        }
        MessageCodec.DecodedIntentResult decoded =
                MessageCodec.decodeIntentResultEnvelope(resultObject);
        if (decoded.projectedResult() == null) {
            return base;
        }
        return new ToolIntent(
                base.run(),
                base.batchId(),
                base.callIndex(),
                base.toolCallId(),
                base.toolName(),
                base.arguments(),
                base.toolFingerprint(),
                base.replayPolicy(),
                base.executionKey(),
                base.state(),
                base.attempt(),
                base.generation(),
                decoded.result(),
                base.resolutionActor(),
                base.resolutionReason(),
                base.updatedAt(),
                base.origin(),
                decoded.projectedResult());
    }

    /** Appends a {@code suspensions} array only when non-empty. */
    private static void putSuspensions(JsonObject.Builder builder, List<SuspensionBatch> suspensions) {
        if (suspensions == null || suspensions.isEmpty()) {
            return;
        }
        List<JsonValue> encoded = new ArrayList<>(suspensions.size());
        for (SuspensionBatch batch : suspensions) {
            encoded.add(StoreRecordCodec.suspensionBatchToJson(batch));
        }
        builder.put("suspensions", JsonArray.of(encoded));
    }

    /** Appends a {@code journalEvents} array only when non-empty. */
    private static void putJournalEvents(JsonObject.Builder builder, List<JournalEvent> events) {
        if (events == null || events.isEmpty()) {
            return;
        }
        List<JsonValue> encoded = new ArrayList<>(events.size());
        for (JournalEvent event : events) {
            encoded.add(StoreRecordCodec.journalEventToJson(event));
        }
        builder.put("journalEvents", JsonArray.of(encoded));
    }
}
