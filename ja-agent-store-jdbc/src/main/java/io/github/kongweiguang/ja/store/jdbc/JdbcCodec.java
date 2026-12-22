/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.store.jdbc;

import io.github.kongweiguang.ja.agent.domain.execution.RunCheckpoint;
import io.github.kongweiguang.ja.agent.domain.governance.RunAccounting;
import io.github.kongweiguang.ja.agent.domain.profile.RunProfileSnapshot;
import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionAnswer;
import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionRequest;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.infrastructure.store.StoreRecordCodec;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonCodec;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Thin JSON serialization adapter bridging relational CLOB/TEXT/LONGTEXT columns to the shared
 * {@link StoreRecordCodec} so JDBC, JSONL, and in-memory stores share one canonical format.
 *
 * @author kongweiguang
 */
public final class JdbcCodec {
    private final JsonCodec jsonCodec;

    /** Creates an adapter backed by the supplied provider-neutral {@link JsonCodec}. */
    public JdbcCodec(JsonCodec jsonCodec) {
        this.jsonCodec = Objects.requireNonNull(jsonCodec, "jsonCodec");
    }

    /** Serializes string-valued session metadata preserving insertion order. */
    public String encodeMetadata(Map<String, String> metadata) {
        Objects.requireNonNull(metadata, "metadata");
        JsonObject.Builder builder = JsonObject.builder();
        metadata.forEach((key, value) -> builder.put(
                Objects.requireNonNull(key, "metadata key"),
                Objects.requireNonNull(value, "metadata value")));
        return jsonCodec.toJson(builder.build());
    }

    /** Decodes string-valued session metadata into an immutable map. */
    public Map<String, String> decodeMetadata(String json) {
        JsonObject object = jsonCodec.parseObject(Objects.requireNonNull(json, "metadata json"));
        Map<String, String> result = new LinkedHashMap<>();
        for (Map.Entry<String, JsonValue> entry : object.fields().entrySet()) {
            if (!(entry.getValue() instanceof JsonString stringValue)) {
                throw JaException.protocolError(
                        "Expected string metadata value for key: " + entry.getKey());
            }
            result.put(entry.getKey(), stringValue.value());
        }
        return Collections.unmodifiableMap(result);
    }

    /** Serializes any domain {@link JsonValue}. */
    public String encodeJsonValue(JsonValue value) {
        return jsonCodec.toJson(Objects.requireNonNull(value, "value"));
    }

    /** Decodes any domain {@link JsonValue}. */
    public JsonValue decodeJsonValue(String json) {
        return jsonCodec.parse(Objects.requireNonNull(json, "json"));
    }

    /** Serializes a domain {@link JsonObject}. */
    public String encodeJsonObject(JsonObject object) {
        return jsonCodec.toJson(Objects.requireNonNull(object, "object"));
    }

    /** Decodes a domain {@link JsonObject}. */
    public JsonObject decodeJsonObject(String json) {
        return jsonCodec.parseObject(Objects.requireNonNull(json, "json"));
    }

    /** Serializes a frozen {@link RunProfileSnapshot} via {@link StoreRecordCodec}. */
    public String encodeRunProfile(RunProfileSnapshot profile) {
        return jsonCodec.toJson(StoreRecordCodec.runProfileSnapshotToJson(profile));
    }

    /** Decodes a frozen {@link RunProfileSnapshot} via {@link StoreRecordCodec}. */
    public RunProfileSnapshot decodeRunProfile(String json) {
        return StoreRecordCodec.runProfileSnapshotFromJson(jsonCodec.parseObject(json));
    }

    /** Serializes a {@link RunAccounting} snapshot via {@link StoreRecordCodec}. */
    public String encodeRunAccounting(RunAccounting accounting) {
        return jsonCodec.toJson(StoreRecordCodec.runAccountingToJson(accounting));
    }

    /** Decodes a {@link RunAccounting} snapshot via {@link StoreRecordCodec}. */
    public RunAccounting decodeRunAccounting(String json) {
        return StoreRecordCodec.runAccountingFromJson(jsonCodec.parseObject(json));
    }

    /** Serializes a {@link RunCheckpoint} via {@link StoreRecordCodec}. */
    public String encodeCheckpoint(RunCheckpoint checkpoint) {
        return jsonCodec.toJson(StoreRecordCodec.runCheckpointToJson(checkpoint));
    }

    /** Decodes a {@link RunCheckpoint} via {@link StoreRecordCodec}. */
    public RunCheckpoint decodeCheckpoint(String json) {
        return StoreRecordCodec.runCheckpointFromJson(jsonCodec.parseObject(json));
    }

    /** Serializes a {@link ToolResult} via {@link StoreRecordCodec}. */
    public String encodeToolResult(ToolResult result) {
        return jsonCodec.toJson(StoreRecordCodec.toolResultToJson(result));
    }

    /** Decodes a {@link ToolResult} via {@link StoreRecordCodec}. */
    public ToolResult decodeToolResult(String json) {
        return StoreRecordCodec.toolResultFromJson(jsonCodec.parseObject(json));
    }

    /** Serializes a sealed {@link SuspensionRequest} via {@link StoreRecordCodec}. */
    public String encodeSuspensionRequest(SuspensionRequest request) {
        return jsonCodec.toJson(StoreRecordCodec.suspensionRequestToJson(request));
    }

    /** Decodes a sealed {@link SuspensionRequest} via {@link StoreRecordCodec}. */
    public SuspensionRequest decodeSuspensionRequest(String json) {
        return StoreRecordCodec.suspensionRequestFromJson(jsonCodec.parseObject(json));
    }

    /** Serializes a sealed {@link SuspensionAnswer} via {@link StoreRecordCodec}. */
    public String encodeSuspensionAnswer(SuspensionAnswer answer) {
        return jsonCodec.toJson(StoreRecordCodec.suspensionAnswerToJson(answer));
    }

    /** Decodes a sealed {@link SuspensionAnswer} via {@link StoreRecordCodec}. */
    public SuspensionAnswer decodeSuspensionAnswer(String json) {
        return StoreRecordCodec.suspensionAnswerFromJson(jsonCodec.parseObject(json));
    }
}
