/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.store.jdbc;

import io.github.kongweiguang.ja.agent.domain.approval.ApprovalRequest;
import io.github.kongweiguang.ja.agent.domain.approval.FrozenCallDisposition;
import io.github.kongweiguang.ja.agent.domain.approval.FrozenToolCall;
import io.github.kongweiguang.ja.agent.domain.approval.RunContinuation;
import io.github.kongweiguang.ja.agent.domain.approval.SuspendedToolBatch;
import io.github.kongweiguang.ja.agent.domain.output.OutputStrategyMode;
import io.github.kongweiguang.ja.agent.domain.session.AttachmentResolver;
import io.github.kongweiguang.ja.agent.domain.session.AttachmentWriter;
import io.github.kongweiguang.ja.agent.domain.session.MessageCodec;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionStorageException;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonBoolean;
import io.github.kongweiguang.ja.ai.domain.json.JsonCodec;
import io.github.kongweiguang.ja.ai.domain.json.JsonNull;
import io.github.kongweiguang.ja.ai.domain.json.JsonNumber;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import io.github.kongweiguang.ja.ai.domain.model.ContentBlock;
import io.github.kongweiguang.ja.ai.domain.model.DocumentContent;
import io.github.kongweiguang.ja.ai.domain.model.ImageContent;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.ThinkingContent;
import io.github.kongweiguang.ja.ai.domain.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * JSON persistence codec for approval checkpoints, run continuations, and safe argument summaries.
 *
 * <p>Only immutable domain values are encoded through the shared {@link JsonCodec} and
 * {@link MessageCodec}; no Java serialization, class names, or live runtime objects are ever stored.
 *
 * @author kongweiguang
 */
final class JdbcApprovalCodec {
    private final JsonCodec codec;

    /** Creates an approval codec backed by the host-supplied JSON strategy. */
    JdbcApprovalCodec(JsonCodec codec) {
        this.codec = Objects.requireNonNull(codec, "codec");
    }

    /** Serializes an arbitrary immutable JSON value with storage error translation. */
    String toJson(JsonValue value) {
        Objects.requireNonNull(value, "value");
        try {
            return codec.toJson(value);
        } catch (RuntimeException error) {
            throw new SessionStorageException("Cannot serialize approval data", error);
        }
    }

    /** Parses an arbitrary JSON value with storage error translation. */
    JsonValue parse(String json) {
        Objects.requireNonNull(json, "json");
        try {
            return codec.parse(json);
        } catch (SessionStorageException error) {
            throw error;
        } catch (RuntimeException error) {
            throw new SessionStorageException("Cannot deserialize approval data", error);
        }
    }

    /** Parses an object-root JSON value and rejects other roots as corrupt durable data. */
    JsonObject parseObject(String json) {
        JsonValue value = parse(json);
        if (value instanceof JsonObject object) {
            return object;
        }
        throw new SessionStorageException("Expected a JSON object in persisted approval data", null);
    }

    /** Serializes a usage accounting snapshot for the run table. */
    String writeUsage(Usage usage) {
        return toJson(MessageCodec.usageToJson(Objects.requireNonNull(usage, "usage")));
    }

    /** Deserializes usage accounting from a run row. */
    Usage readUsage(String json) {
        try {
            return MessageCodec.usageFromJson(parseObject(json));
        } catch (SessionStorageException error) {
            throw error;
        } catch (RuntimeException error) {
            throw new SessionStorageException("Invalid persisted usage JSON", error);
        }
    }

    /** Serializes a safe approval argument summary object. */
    String writeArgumentSummary(JsonObject summary) {
        return toJson(Objects.requireNonNull(summary, "summary"));
    }

    /** Deserializes a safe approval argument summary object. */
    JsonObject readArgumentSummary(String json) {
        return parseObject(json);
    }

    /** Serializes one complete frozen suspended batch into the batch table's JSON column. */
    String writeSuspendedBatch(SuspendedToolBatch batch) {
        return writeSuspendedBatch(batch, null);
    }

    /**
     * Serializes a frozen suspended batch, optionally externalizing pending queue attachments.
     *
     * <p>When a writer is supplied, every pending steering and follow-up attachment is persisted as
     * an {@link AttachmentRef} inside the same transaction instead of inlining binary payloads.
     */
    String writeSuspendedBatch(SuspendedToolBatch batch, AttachmentWriter writer) {
        return toJson(suspendedBatchToJson(
                Objects.requireNonNull(batch, "batch"), writer));
    }

    /** Deserializes a frozen suspended batch from persisted JSON with inline payloads only. */
    SuspendedToolBatch readSuspendedBatch(String json) {
        return readSuspendedBatch(json, null);
    }

    /** Deserializes a frozen suspended batch and resolves pending queue attachment references. */
    SuspendedToolBatch readSuspendedBatch(String json, AttachmentResolver resolver) {
        try {
            return suspendedBatchFromJson(parseObject(json), resolver);
        } catch (SessionStorageException error) {
            throw error;
        } catch (RuntimeException error) {
            throw new SessionStorageException("Invalid persisted suspended approval batch", error);
        }
    }

    /** Serializes the continuation checkpoint stored separately for recovery diagnostics and reads. */
    String writeContinuation(RunContinuation continuation) {
        return writeContinuation(continuation, null);
    }

    /** Serializes a continuation while optionally externalizing pending queue attachments. */
    String writeContinuation(RunContinuation continuation, AttachmentWriter writer) {
        return toJson(continuationToJson(
                Objects.requireNonNull(continuation, "continuation"), writer));
    }

    /** Deserializes one run continuation checkpoint with inline payloads only. */
    RunContinuation readContinuation(String json) {
        return readContinuation(json, null);
    }

    /** Deserializes one run continuation checkpoint, resolving pending queue attachment references. */
    RunContinuation readContinuation(String json, AttachmentResolver resolver) {
        try {
            return continuationFromJson(parseObject(json), resolver);
        } catch (SessionStorageException error) {
            throw error;
        } catch (RuntimeException error) {
            throw new SessionStorageException("Invalid persisted run continuation", error);
        }
    }

    /** Serializes one frozen tool call for standalone persistence tests. */
    String writeFrozenCall(FrozenToolCall call) {
        return toJson(frozenCallToJson(Objects.requireNonNull(call, "call")));
    }

    /** Deserializes one frozen tool call from JSON. */
    FrozenToolCall readFrozenCall(String json) {
        try {
            return frozenCallFromJson(parseObject(json));
        } catch (SessionStorageException error) {
            throw error;
        } catch (RuntimeException error) {
            throw new SessionStorageException("Invalid persisted frozen tool call", error);
        }
    }

    /** Serializes one approval request for standalone persistence tests. */
    String writeApprovalRequest(ApprovalRequest request) {
        return toJson(approvalRequestToJson(Objects.requireNonNull(request, "request")));
    }

    /** Deserializes one approval request from JSON. */
    ApprovalRequest readApprovalRequest(String json) {
        try {
            return approvalRequestFromJson(parseObject(json));
        } catch (SessionStorageException error) {
            throw error;
        } catch (RuntimeException error) {
            throw new SessionStorageException("Invalid persisted approval request", error);
        }
    }

    /** Encodes a suspended batch as an immutable JSON object. */
    private JsonObject suspendedBatchToJson(
            SuspendedToolBatch batch, AttachmentWriter writer) {
        List<JsonValue> calls = new ArrayList<>();
        batch.calls().forEach(call -> calls.add(frozenCallToJson(call)));
        List<JsonValue> approvals = new ArrayList<>();
        batch.approvals().forEach(request -> approvals.add(approvalRequestToJson(request)));
        return JsonObject.builder()
                .put("batchId", batch.batchId())
                .put("sessionKey", sessionKeyToJson(batch.sessionKey()))
                .put("assistantEntryId", batch.assistantEntryId())
                .put("expectedSessionVersion", batch.expectedSessionVersion())
                .put("expectedTipEntryId", batch.expectedTipEntryId())
                .put("policyRevision", batch.policyRevision())
                .put("continuation", continuationToJson(batch.continuation(), writer))
                .put("calls", JsonArray.of(calls))
                .put("approvals", JsonArray.of(approvals))
                .put("createdAt", batch.createdAt().toString())
                .build();
    }

    /** Decodes a suspended batch from its JSON object representation. */
    private SuspendedToolBatch suspendedBatchFromJson(
            JsonObject object, AttachmentResolver resolver) {
        List<FrozenToolCall> calls = new ArrayList<>();
        for (JsonValue value : requiredArray(object, "calls").values()) {
            calls.add(frozenCallFromJson(requireObjectValue(value, "frozen call")));
        }
        List<ApprovalRequest> approvals = new ArrayList<>();
        for (JsonValue value : requiredArray(object, "approvals").values()) {
            approvals.add(approvalRequestFromJson(requireObjectValue(value, "approval request")));
        }
        return new SuspendedToolBatch(
                requiredString(object, "batchId"),
                sessionKeyFromJson(requiredObject(object, "sessionKey")),
                requiredString(object, "assistantEntryId"),
                requiredLong(object, "expectedSessionVersion"),
                requiredString(object, "expectedTipEntryId"),
                requiredString(object, "policyRevision"),
                continuationFromJson(requiredObject(object, "continuation"), resolver),
                calls,
                approvals,
                requiredInstant(object, "createdAt"));
    }

    /** Encodes a run continuation including both pending user queues. */
    private JsonObject continuationToJson(
            RunContinuation continuation, AttachmentWriter writer) {
        List<JsonValue> steering = new ArrayList<>();
        continuation.pendingSteering()
                .forEach(message -> steering.add(MessageCodec.toJson(message, writer)));
        List<JsonValue> followUps = new ArrayList<>();
        continuation.pendingFollowUps()
                .forEach(message -> followUps.add(MessageCodec.toJson(message, writer)));
        return JsonObject.builder()
                .put("runId", continuation.runId())
                .put("operationKey", nullableString(continuation.operationKey()))
                .put("firstEntryId", nullableString(continuation.firstEntryId()))
                .put("turnIndex", continuation.turnIndex())
                .put("totalUsage", MessageCodec.usageToJson(continuation.totalUsage()))
                .put("activeDuration", continuation.activeDuration().toString())
                .put("routeFingerprint", continuation.routeFingerprint())
                .put("thinkingLevel", continuation.thinkingLevel().name())
                .put("outputContractId", nullableString(continuation.outputContractId()))
                .put("outputContractFingerprint", nullableString(continuation.outputContractFingerprint()))
                .put("correctionAttempts", continuation.correctionAttempts())
                .put("subRunDepth", continuation.subRunDepth())
                .put("effectiveStrategy", continuation.effectiveStrategy() == null
                        ? JsonNull.INSTANCE
                        : new JsonString(continuation.effectiveStrategy().name()))
                .put("nativeFallbackUsed", continuation.nativeFallbackUsed())
                .put("pendingSteering", JsonArray.of(steering))
                .put("pendingFollowUps", JsonArray.of(followUps))
                .build();
    }

    /** Decodes a run continuation and validates pending queue message types. */
    private RunContinuation continuationFromJson(
            JsonObject object, AttachmentResolver resolver) {
        List<UserMessage> steering = new ArrayList<>();
        for (JsonValue value : requiredArray(object, "pendingSteering").values()) {
            steering.add(userMessageFromJson(value, resolver));
        }
        List<UserMessage> followUps = new ArrayList<>();
        for (JsonValue value : requiredArray(object, "pendingFollowUps").values()) {
            followUps.add(userMessageFromJson(value, resolver));
        }
        String effectiveStrategyText = nullableString(object, "effectiveStrategy");
        OutputStrategyMode effectiveStrategy = effectiveStrategyText == null
                ? null
                : OutputStrategyMode.valueOf(effectiveStrategyText);
        boolean nativeFallbackUsed = object.get("nativeFallbackUsed") instanceof JsonBoolean bool
                ? bool.value()
                : false;
        return new RunContinuation(
                requiredString(object, "runId"),
                nullableString(object, "operationKey"),
                nullableString(object, "firstEntryId"),
                requiredInt(object, "turnIndex"),
                MessageCodec.usageFromJson(requiredObject(object, "totalUsage")),
                Duration.parse(requiredString(object, "activeDuration")),
                requiredString(object, "routeFingerprint"),
                ThinkingLevel.valueOf(requiredString(object, "thinkingLevel")),
                nullableString(object, "outputContractId"),
                nullableString(object, "outputContractFingerprint"),
                requiredInt(object, "correctionAttempts"),
                requiredInt(object, "subRunDepth"),
                steering,
                followUps,
                effectiveStrategy,
                nativeFallbackUsed);
    }

    /** Encodes one frozen tool call including its original call and optional immediate result. */
    private JsonObject frozenCallToJson(FrozenToolCall call) {
        return JsonObject.builder()
                .put("callIndex", call.callIndex())
                .put("originalCall", toolCallToJson(call.originalCall()))
                .put("effectiveArguments", call.effectiveArguments())
                .put("disposition", call.disposition().name())
                .put("approvalId", nullableString(call.approvalId()))
                .put(
                        "immediateResult",
                        call.immediateResult() == null
                                ? JsonNull.INSTANCE
                                : toolResultToJson(call.immediateResult()))
                .put("toolDefinitionFingerprint", nullableString(call.toolDefinitionFingerprint()))
                .put("toolRevision", nullableString(call.toolRevision()))
                .build();
    }

    /** Decodes one frozen tool call from its persisted JSON representation. */
    private FrozenToolCall frozenCallFromJson(JsonObject object) {
        JsonValue immediate = object.get("immediateResult");
        ToolResult immediateResult = immediate == null || immediate instanceof JsonNull
                ? null
                : toolResultFromJson(requireObjectValue(immediate, "immediate result"));
        return new FrozenToolCall(
                requiredInt(object, "callIndex"),
                toolCallFromJson(requiredObject(object, "originalCall")),
                requiredObject(object, "effectiveArguments"),
                FrozenCallDisposition.valueOf(requiredString(object, "disposition")),
                nullableString(object, "approvalId"),
                immediateResult,
                nullableString(object, "toolDefinitionFingerprint"),
                nullableString(object, "toolRevision"));
    }

    /** Encodes one approval request with its safe projected argument summary. */
    private JsonObject approvalRequestToJson(ApprovalRequest request) {
        return JsonObject.builder()
                .put("approvalId", request.approvalId())
                .put("batchId", request.batchId())
                .put("sessionKey", sessionKeyToJson(request.sessionKey()))
                .put("runId", request.runId())
                .put("turnIndex", request.turnIndex())
                .put("callIndex", request.callIndex())
                .put("toolCallId", request.toolCallId())
                .put("toolName", request.toolName())
                .put("argumentSummary", request.argumentSummary())
                .put("reason", request.reason())
                .put("expectedSessionVersion", request.expectedSessionVersion())
                .put("expectedTipEntryId", request.expectedTipEntryId())
                .put("createdAt", request.createdAt().toString())
                .put("expiresAt", request.expiresAt().toString())
                .build();
    }

    /** Decodes one approval request from its persisted JSON representation. */
    private ApprovalRequest approvalRequestFromJson(JsonObject object) {
        return new ApprovalRequest(
                requiredString(object, "approvalId"),
                requiredString(object, "batchId"),
                sessionKeyFromJson(requiredObject(object, "sessionKey")),
                requiredString(object, "runId"),
                requiredInt(object, "turnIndex"),
                requiredInt(object, "callIndex"),
                requiredString(object, "toolCallId"),
                requiredString(object, "toolName"),
                requiredObject(object, "argumentSummary"),
                requiredString(object, "reason"),
                requiredLong(object, "expectedSessionVersion"),
                requiredString(object, "expectedTipEntryId"),
                requiredInstant(object, "createdAt"),
                requiredInstant(object, "expiresAt"));
    }

    /** Encodes one provider-neutral tool call. */
    private static JsonObject toolCallToJson(ToolCall call) {
        return JsonObject.builder()
                .put("id", call.id())
                .put("name", call.name())
                .put("arguments", call.arguments())
                .put("argumentsError", nullableString(call.argumentsError()))
                .build();
    }

    /** Decodes one provider-neutral tool call. */
    private static ToolCall toolCallFromJson(JsonObject object) {
        String argumentsError = nullableString(object, "argumentsError");
        String id = requiredString(object, "id");
        String name = requiredString(object, "name");
        if (argumentsError != null) {
            return new ToolCall(id, name, JsonObject.empty(), argumentsError);
        }
        return ToolCall.of(id, name, requiredObject(object, "arguments"));
    }

    /** Encodes one tool result including its content blocks and optional details payload. */
    private static JsonObject toolResultToJson(ToolResult result) {
        List<JsonValue> content = new ArrayList<>();
        result.content().forEach(block -> content.add(contentBlockToJson(block)));
        JsonValue details = result.details() == null ? JsonNull.INSTANCE : result.details();
        return JsonObject.builder()
                .put("content", JsonArray.of(content))
                .put("details", details)
                .put("isError", result.isError())
                .put("terminate", result.terminate())
                .put("duration", result.duration().toString())
                .build();
    }

    /** Decodes one tool result from persisted JSON. */
    private static ToolResult toolResultFromJson(JsonObject object) {
        List<ContentBlock> content = new ArrayList<>();
        for (JsonValue value : requiredArray(object, "content").values()) {
            content.add(contentBlockFromJson(requireObjectValue(value, "content block")));
        }
        JsonValue detailsValue = object.get("details");
        JsonValue details = detailsValue == null || detailsValue instanceof JsonNull
                ? null
                : detailsValue;
        return new ToolResult(
                content,
                details,
                requiredBoolean(object, "isError"),
                requiredBoolean(object, "terminate"),
                Duration.parse(requiredString(object, "duration")));
    }

    /** Encodes one content block using the canonical message JSON vocabulary. */
    private static JsonObject contentBlockToJson(ContentBlock block) {
        if (block instanceof TextContent text) {
            return JsonObject.builder()
                    .put("type", "text")
                    .put("text", text.text())
                    .put("textSignature", nullableString(text.textSignature()))
                    .build();
        }
        if (block instanceof ThinkingContent thinking) {
            return JsonObject.builder()
                    .put("type", "thinking")
                    .put("thinking", thinking.thinking())
                    .put("thinkingSignature", nullableString(thinking.thinkingSignature()))
                    .put("redacted", thinking.redacted())
                    .build();
        }
        if (block instanceof ToolCall call) {
            return JsonObject.builder()
                    .put("type", "tool-call")
                    .put("id", call.id())
                    .put("name", call.name())
                    .put("arguments", call.arguments())
                    .put("argumentsError", nullableString(call.argumentsError()))
                    .build();
        }
        if (block instanceof ImageContent image) {
            return JsonObject.builder()
                    .put("type", "image")
                    .put("base64Data", image.base64Data())
                    .put("mimeType", image.mimeType())
                    .build();
        }
        if (block instanceof DocumentContent document) {
            return JsonObject.builder()
                    .put("type", "document")
                    .put("base64Data", document.base64Data())
                    .put("mimeType", document.mimeType())
                    .put("fileName", document.fileName())
                    .build();
        }
        throw new SessionStorageException(
                "Unsupported content block type: " + block.getClass().getName(), null);
    }

    /** Decodes one content block from persisted JSON. */
    private static ContentBlock contentBlockFromJson(JsonObject object) {
        String type = requiredString(object, "type");
        return switch (type) {
            case "text" -> new TextContent(
                    requiredString(object, "text"), nullableString(object, "textSignature"));
            case "thinking" -> new ThinkingContent(
                    requiredString(object, "thinking"),
                    nullableString(object, "thinkingSignature"),
                    requiredBoolean(object, "redacted"));
            case "tool-call" -> toolCallFromJson(object);
            case "image" -> new ImageContent(
                    requiredString(object, "base64Data"), requiredString(object, "mimeType"));
            case "document" -> new DocumentContent(
                    requiredString(object, "base64Data"),
                    requiredString(object, "mimeType"),
                    requiredString(object, "fileName"));
            default -> throw new SessionStorageException(
                    "Unknown persisted content block type: " + type, null);
        };
    }

    /** Encodes one tenant-scoped session key. */
    private static JsonObject sessionKeyToJson(SessionKey key) {
        return JsonObject.builder()
                .put("tenantId", key.tenantId())
                .put("userId", key.userId())
                .put("sessionId", key.sessionId())
                .build();
    }

    /** Decodes one tenant-scoped session key. */
    private static SessionKey sessionKeyFromJson(JsonObject object) {
        return new SessionKey(
                requiredString(object, "tenantId"),
                requiredString(object, "userId"),
                requiredString(object, "sessionId"));
    }

    /** Decodes one persisted pending-queue message and requires a user message. */
    private static UserMessage userMessageFromJson(
            JsonValue value, AttachmentResolver resolver) {
        Message message = MessageCodec.fromJson(value, resolver);
        if (message instanceof UserMessage user) {
            return user;
        }
        throw new SessionStorageException("Pending queue entry is not a user message", null);
    }

    /** Encodes a nullable string as a JSON string or explicit null. */
    private static JsonValue nullableString(String value) {
        return value == null ? JsonNull.INSTANCE : new JsonString(value);
    }

    /** Reads a required string field or reports corrupt persisted data. */
    private static String requiredString(JsonObject object, String name) {
        JsonValue value = object.get(name);
        if (value instanceof JsonString string) {
            return string.value();
        }
        throw corruptField(name, "string");
    }

    /** Reads a nullable string field while rejecting other JSON types. */
    private static String nullableString(JsonObject object, String name) {
        JsonValue value = object.get(name);
        if (value == null || value instanceof JsonNull) {
            return null;
        }
        if (value instanceof JsonString string) {
            return string.value();
        }
        throw corruptField(name, "nullable string");
    }

    /** Reads an exact integer field. */
    private static long requiredLong(JsonObject object, String name) {
        JsonValue value = object.get(name);
        if (value instanceof JsonNumber number) {
            try {
                return number.value().longValueExact();
            } catch (ArithmeticException error) {
                throw new SessionStorageException(
                        "Persisted field '" + name + "' is not an exact long", error);
            }
        }
        throw corruptField(name, "number");
    }

    /** Reads an exact integer field narrowed to int. */
    private static int requiredInt(JsonObject object, String name) {
        JsonValue value = object.get(name);
        if (value instanceof JsonNumber number) {
            try {
                return number.value().intValueExact();
            } catch (ArithmeticException error) {
                throw new SessionStorageException(
                        "Persisted field '" + name + "' is not an exact int", error);
            }
        }
        throw corruptField(name, "number");
    }

    /** Reads a required boolean field. */
    private static boolean requiredBoolean(JsonObject object, String name) {
        JsonValue value = object.get(name);
        if (value instanceof JsonBoolean bool) {
            return bool.value();
        }
        throw corruptField(name, "boolean");
    }

    /** Reads a required nested object field. */
    private static JsonObject requiredObject(JsonObject object, String name) {
        JsonValue value = object.get(name);
        if (value instanceof JsonObject nested) {
            return nested;
        }
        throw corruptField(name, "object");
    }

    /** Reads a required nested array field. */
    private static JsonArray requiredArray(JsonObject object, String name) {
        JsonValue value = object.get(name);
        if (value instanceof JsonArray array) {
            return array;
        }
        throw corruptField(name, "array");
    }

    /** Requires a JSON value to be an object at the given diagnostic role. */
    private static JsonObject requireObjectValue(JsonValue value, String role) {
        if (value instanceof JsonObject object) {
            return object;
        }
        throw new SessionStorageException(
                "Expected JSON object for persisted " + role, null);
    }

    /** Reads a required ISO-8601 instant field. */
    private static Instant requiredInstant(JsonObject object, String name) {
        String text = requiredString(object, name);
        try {
            return Instant.parse(text);
        } catch (RuntimeException error) {
            throw new SessionStorageException(
                    "Invalid timestamp in persisted field '" + name + "'", error);
        }
    }

    /** Builds a consistent corrupt-field storage diagnostic. */
    private static SessionStorageException corruptField(String name, String expected) {
        return new SessionStorageException(
                "Expected " + expected + " field in persisted approval data: " + name, null);
    }
}
