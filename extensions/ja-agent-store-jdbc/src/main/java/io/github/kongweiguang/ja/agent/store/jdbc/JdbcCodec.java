/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store.jdbc;

import io.github.kongweiguang.ja.agent.execution.RunCheckpoint;
import io.github.kongweiguang.ja.agent.governance.RunAccounting;
import io.github.kongweiguang.ja.agent.profile.RunProfileSnapshot;
import io.github.kongweiguang.ja.agent.store.CancellationIntent;
import io.github.kongweiguang.ja.agent.store.codec.MessageCodec;
import io.github.kongweiguang.ja.agent.store.codec.StoreRecordCodec;
import io.github.kongweiguang.ja.agent.suspension.SuspensionAnswer;
import io.github.kongweiguang.ja.agent.suspension.SuspensionRequest;
import io.github.kongweiguang.ja.agent.tool.ToolOrigin;
import io.github.kongweiguang.ja.agent.tool.ToolResult;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JsonCodec;
import io.github.kongweiguang.ja.ai.json.JsonNumber;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.json.JsonString;
import io.github.kongweiguang.ja.ai.json.JsonValue;
import java.time.Instant;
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

    /**
     * Serializes a tool intent's durable receipt and optional bounded safe projected output into
     * the backward-compatible {@code result_json} envelope via {@link MessageCodec} with zero DDL
     * change.
     */
    public String encodeIntentResult(ToolResult result, ToolResult projectedResult) {
        return jsonCodec.toJson(MessageCodec.encodeIntentResultEnvelope(result, projectedResult));
    }

    /**
     * Decodes a persisted {@code result_json} envelope via {@link MessageCodec}, leaving
     * {@link MessageCodec.DecodedIntentResult#projectedResult()} {@code null} for legacy rows.
     */
    public MessageCodec.DecodedIntentResult decodeIntentResult(String json) {
        JsonObject object = jsonCodec.parseObject(Objects.requireNonNull(json, "result json"));
        return MessageCodec.decodeIntentResultEnvelope(object);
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

    /**
     * Serializes a durable {@link CancellationIntent} into the canonical JDBC column format
     * storing {@code requestedAt} as epoch milliseconds for exact round-trip precision.
     */
    public String encodeCancellationIntent(CancellationIntent intent) {
        Objects.requireNonNull(intent, "intent");
        JsonObject object = JsonObject.builder()
                .put("operationKey", intent.operationKey())
                .put("actor", intent.actor())
                .put("reason", intent.reason())
                .put("requestedAtMs", intent.requestedAt().toEpochMilli())
                .build();
        return jsonCodec.toJson(object);
    }

    /** Decodes a persisted {@link CancellationIntent} JSON column value. */
    public CancellationIntent decodeCancellationIntent(String json) {
        JsonObject object = jsonCodec.parseObject(
                Objects.requireNonNull(json, "cancellation json"));
        return new CancellationIntent(
                requiredString(object, "operationKey", "cancellation"),
                requiredString(object, "actor", "cancellation"),
                requiredString(object, "reason", "cancellation"),
                Instant.ofEpochMilli(requiredLong(object, "requestedAtMs", "cancellation")));
    }

    /**
     * Serializes a sealed {@link ToolOrigin} discriminator object so authorization drift checks
     * never infer tool provenance from display-name prefixes.
     */
    public String encodeToolOrigin(ToolOrigin origin) {
        Objects.requireNonNull(origin, "origin");
        JsonObject.Builder builder = JsonObject.builder();
        switch (origin) {
            case ToolOrigin.Local ignored -> builder.put("kind", "LOCAL");
            case ToolOrigin.Extension extension -> builder
                    .put("kind", "EXTENSION")
                    .put("extensionId", extension.extensionId());
            case ToolOrigin.Mcp mcp -> builder
                    .put("kind", "MCP")
                    .put("serverId", mcp.serverId())
                    .put("remoteToolName", mcp.remoteToolName());
        }
        return jsonCodec.toJson(builder.build());
    }

    /** Decodes a persisted {@link ToolOrigin} JSON column value, failing closed on unknown kinds. */
    public ToolOrigin decodeToolOrigin(String json) {
        JsonObject object = jsonCodec.parseObject(Objects.requireNonNull(json, "tool origin json"));
        String kind = requiredString(object, "kind", "toolOrigin");
        return switch (kind) {
            case "LOCAL" -> ToolOrigin.local();
            case "EXTENSION" -> ToolOrigin.extension(
                    requiredString(object, "extensionId", "toolOrigin"));
            case "MCP" -> ToolOrigin.mcp(
                    requiredString(object, "serverId", "toolOrigin"),
                    requiredString(object, "remoteToolName", "toolOrigin"));
            default -> throw JaException.protocolError("Unknown toolOrigin kind: " + kind);
        };
    }

    /** Extracts a required string field or raises a protocol error with field context. */
    private static String requiredString(JsonObject object, String field, String context) {
        JsonValue value = object.get(field);
        if (value instanceof JsonString stringValue) {
            return stringValue.value();
        }
        throw JaException.protocolError("Expected string field '" + field + "' in " + context);
    }

    /** Extracts a required exact integer field or raises a protocol error with field context. */
    private static long requiredLong(JsonObject object, String field, String context) {
        JsonValue value = object.get(field);
        if (value instanceof JsonNumber numberValue) {
            try {
                return numberValue.value().longValueExact();
            } catch (ArithmeticException error) {
                throw JaException.protocolError(
                        "Expected integer field '" + field + "' in " + context, error);
            }
        }
        throw JaException.protocolError("Expected numeric field '" + field + "' in " + context);
    }
}
