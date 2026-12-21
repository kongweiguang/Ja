/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.infrastructure.store;

import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalDecision;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalRequest;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalResolution;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalView;
import io.github.kongweiguang.ja.agent.domain.approval.FrozenCallDisposition;
import io.github.kongweiguang.ja.agent.domain.approval.FrozenToolCall;
import io.github.kongweiguang.ja.agent.domain.approval.RunContinuation;
import io.github.kongweiguang.ja.agent.domain.approval.RunContinuationCodec;
import io.github.kongweiguang.ja.agent.domain.approval.SuspendedToolBatch;
import io.github.kongweiguang.ja.agent.domain.output.OutputStrategyMode;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.AttachmentRef;
import io.github.kongweiguang.ja.agent.domain.session.AttachmentResolver;
import io.github.kongweiguang.ja.agent.domain.session.AttachmentWriter;
import io.github.kongweiguang.ja.agent.domain.session.MessageCodec;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.StoredApprovalBatch;
import io.github.kongweiguang.ja.agent.domain.session.StoredRun;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonBoolean;
import io.github.kongweiguang.ja.ai.domain.json.JsonNull;
import io.github.kongweiguang.ja.ai.domain.json.JsonNumber;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import io.github.kongweiguang.ja.ai.domain.model.ContentBlock;
import io.github.kongweiguang.ja.ai.domain.model.DocumentContent;
import io.github.kongweiguang.ja.ai.domain.model.ImageContent;
import io.github.kongweiguang.ja.ai.domain.model.MediaModality;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.ThinkingContent;
import io.github.kongweiguang.ja.ai.domain.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Canonical private JSON codecs for durable Phase 8 run, approval, and attachment records.
 *
 * <p>Keeping every persisted record in a dedicated codec ensures JSONL replay never touches Java
 * serialization or live runtime objects and that memory/JSONL stores share one wire contract.
 *
 * @author kongweiguang
 */
public final class StoreRecordCodec {
    /** Prevents instantiation of this stateless codec holder. */
    private StoreRecordCodec() {
    }

    /** Encodes one attachment metadata reference without its binary payload. */
    static JsonObject attachmentRefToJson(AttachmentRef reference) {
        Objects.requireNonNull(reference, "reference");
        return JsonObject.builder()
                .put("type", "attachment")
                .put("attachmentId", reference.attachmentId())
                .put("modality", reference.modality().name())
                .put("mimeType", reference.mimeType())
                .put("fileName", nullable(reference.fileName()))
                .put("sizeBytes", reference.sizeBytes())
                .put("sha256", reference.sha256())
                .build();
    }

    /** Decodes one attachment metadata reference at the persistence trust boundary. */
    static AttachmentRef attachmentRefFromJson(JsonValue value) {
        JsonObject object = requireObject(value, "attachmentRef");
        try {
            MediaModality modality;
            try {
                modality = MediaModality.valueOf(requiredString(object, "modality"));
            } catch (IllegalArgumentException error) {
                throw JaException.protocolError("Unknown attachment modality", error);
            }
            return new AttachmentRef(
                    requiredString(object, "attachmentId"),
                    modality,
                    requiredString(object, "mimeType"),
                    nullableString(object, "fileName"),
                    requiredLong(object, "sizeBytes"),
                    requiredString(object, "sha256"));
        } catch (JaException error) {
            throw error;
        } catch (RuntimeException error) {
            throw JaException.protocolError("Invalid attachment reference", error);
        }
    }

    /** Encodes one durable run lifecycle record. */
    static JsonObject runToJson(StoredRun run) {
        Objects.requireNonNull(run, "run");
        return JsonObject.builder()
                .put("sessionKey", sessionKeyToJson(run.sessionKey()))
                .put("runId", run.runId())
                .put("state", run.state().name())
                .put("version", run.version())
                .put("firstEntryId", nullable(run.firstEntryId()))
                .put("finalEntryId", nullable(run.finalEntryId()))
                .put("turns", run.turns())
                .put("totalUsage", MessageCodec.usageToJson(run.totalUsage()))
                .put("activeDuration", run.activeDuration().toString())
                .put("outputContractId", nullable(run.outputContractId()))
                .put("outputContractFingerprint", nullable(run.outputContractFingerprint()))
                .put("parentSessionId", nullable(run.parentSessionId()))
                .put("parentRunId", nullable(run.parentRunId()))
                .put("depth", run.depth())
                .put("errorCode", nullable(run.errorCode()))
                .put("errorMessage", nullable(run.errorMessage()))
                .put("createdAt", run.createdAt().toString())
                .put("updatedAt", run.updatedAt().toString())
                .put("completedAt", nullableInstant(run.completedAt()))
                .put("executionOwner", nullable(run.executionOwner()))
                .put("executionGeneration", run.executionGeneration())
                .put("executionLeaseExpiresAt", nullableInstant(run.executionLeaseExpiresAt()))
                .build();
    }

    /** Decodes one durable run lifecycle record. */
    static StoredRun runFromJson(JsonValue value) {
        JsonObject object = requireObject(value, "run");
        try {
            return new StoredRun(
                    sessionKeyFromJson(object.get("sessionKey")),
                    requiredString(object, "runId"),
                    runState(requiredString(object, "state")),
                    requiredLong(object, "version"),
                    nullableString(object, "firstEntryId"),
                    nullableString(object, "finalEntryId"),
                    requiredInt(object, "turns"),
                    MessageCodec.usageFromJson(requireObject(object.get("totalUsage"), "totalUsage")),
                    Duration.parse(requiredString(object, "activeDuration")),
                    nullableString(object, "outputContractId"),
                    nullableString(object, "outputContractFingerprint"),
                    nullableString(object, "parentSessionId"),
                    nullableString(object, "parentRunId"),
                    requiredInt(object, "depth"),
                    nullableString(object, "errorCode"),
                    nullableString(object, "errorMessage"),
                    Instant.parse(requiredString(object, "createdAt")),
                    Instant.parse(requiredString(object, "updatedAt")),
                    nullableInstant(object, "completedAt"),
                    nullableString(object, "executionOwner"),
                    optionalLong(object, "executionGeneration", 0L),
                    nullableInstant(object, "executionLeaseExpiresAt"));
        } catch (JaException error) {
            throw error;
        } catch (RuntimeException error) {
            throw JaException.protocolError("Invalid stored run", error);
        }
    }

    /** Encodes one frozen suspended tool batch including its continuation checkpoint. */
    static JsonObject suspendedToolBatchToJson(SuspendedToolBatch batch) {
        return suspendedToolBatchToJson(batch, null);
    }

    /** Encodes a suspended batch while externalizing continuation queue attachments through a writer. */
    static JsonObject suspendedToolBatchToJson(SuspendedToolBatch batch, AttachmentWriter writer) {
        Objects.requireNonNull(batch, "batch");
        List<JsonValue> calls = new ArrayList<>();
        batch.calls().forEach(call -> calls.add(frozenToolCallToJson(call)));
        List<JsonValue> approvals = new ArrayList<>();
        batch.approvals().forEach(approval -> approvals.add(approvalRequestToJson(approval)));
        return JsonObject.builder()
                .put("batchId", batch.batchId())
                .put("sessionKey", sessionKeyToJson(batch.sessionKey()))
                .put("assistantEntryId", batch.assistantEntryId())
                .put("expectedSessionVersion", batch.expectedSessionVersion())
                .put("expectedTipEntryId", batch.expectedTipEntryId())
                .put("policyRevision", batch.policyRevision())
                .put("continuation", runContinuationToJson(batch.continuation(), writer))
                .put("calls", JsonArray.of(calls))
                .put("approvals", JsonArray.of(approvals))
                .put("createdAt", batch.createdAt().toString())
                .build();
    }

    /** Decodes one frozen suspended tool batch. */
    static SuspendedToolBatch suspendedToolBatchFromJson(JsonValue value) {
        return suspendedToolBatchFromJson(value, null);
    }

    /** Decodes a suspended batch resolving optional queue attachment references. */
    static SuspendedToolBatch suspendedToolBatchFromJson(
            JsonValue value, AttachmentResolver resolver) {
        JsonObject object = requireObject(value, "suspendedToolBatch");
        try {
            List<FrozenToolCall> calls = new ArrayList<>();
            requireArray(object.get("calls"), "calls")
                    .values()
                    .forEach(item -> calls.add(frozenToolCallFromJson(item)));
            List<ApprovalRequest> approvals = new ArrayList<>();
            requireArray(object.get("approvals"), "approvals")
                    .values()
                    .forEach(item -> approvals.add(approvalRequestFromJson(item)));
            return new SuspendedToolBatch(
                    requiredString(object, "batchId"),
                    sessionKeyFromJson(object.get("sessionKey")),
                    requiredString(object, "assistantEntryId"),
                    requiredLong(object, "expectedSessionVersion"),
                    requiredString(object, "expectedTipEntryId"),
                    requiredString(object, "policyRevision"),
                    runContinuationFromJson(object.get("continuation"), resolver),
                    calls,
                    approvals,
                    Instant.parse(requiredString(object, "createdAt")));
        } catch (JaException error) {
            throw error;
        } catch (RuntimeException error) {
            throw JaException.protocolError("Invalid suspended tool batch", error);
        }
    }

    /** Encodes one immutable run continuation checkpoint. */
    public static JsonObject runContinuationToJson(RunContinuation continuation) {
        return runContinuationToJson(continuation, null);
    }

    /**
     * Encodes one continuation checkpoint, optionally externalizing pending queue attachments through
     * the supplied session-scoped writer instead of inlining Base64 payloads.
     */
    public static JsonObject runContinuationToJson(
            RunContinuation continuation, AttachmentWriter writer) {
        return RunContinuationCodec.toJson(continuation, writer);
    }

    /** Decodes one immutable run continuation checkpoint. */
    public static RunContinuation runContinuationFromJson(JsonValue value) {
        return runContinuationFromJson(value, null);
    }

    /** Decodes a continuation checkpoint resolving optional pending queue attachment references. */
    public static RunContinuation runContinuationFromJson(
            JsonValue value, AttachmentResolver resolver) {
        return RunContinuationCodec.fromJson(value, resolver);
    }

    /** Encodes one frozen tool call plan preserving disposition-specific nullable fields. */
    static JsonObject frozenToolCallToJson(FrozenToolCall call) {
        Objects.requireNonNull(call, "call");
        JsonObject.Builder builder = JsonObject.builder()
                .put("callIndex", call.callIndex())
                .put("originalCall", toolCallToJson(call.originalCall()))
                .put("effectiveArguments", call.effectiveArguments())
                .put("disposition", call.disposition().name())
                .put("approvalId", nullable(call.approvalId()))
                .put("immediateResult", call.immediateResult() == null
                        ? JsonNull.INSTANCE
                        : toolResultToJson(call.immediateResult()))
                .put("toolDefinitionFingerprint", nullable(call.toolDefinitionFingerprint()))
                .put("toolRevision", nullable(call.toolRevision()));
        return builder.build();
    }

    /** Decodes one frozen tool call plan. */
    static FrozenToolCall frozenToolCallFromJson(JsonValue value) {
        JsonObject object = requireObject(value, "frozenToolCall");
        try {
            JsonValue immediate = object.get("immediateResult");
            ToolResult immediateResult = immediate == null || immediate instanceof JsonNull
                    ? null
                    : toolResultFromJson(immediate);
            return new FrozenToolCall(
                    requiredInt(object, "callIndex"),
                    toolCallFromJson(requireObject(object.get("originalCall"), "originalCall")),
                    requireObject(object.get("effectiveArguments"), "effectiveArguments"),
                    FrozenCallDisposition.valueOf(requiredString(object, "disposition")),
                    nullableString(object, "approvalId"),
                    immediateResult,
                    nullableString(object, "toolDefinitionFingerprint"),
                    nullableString(object, "toolRevision"));
        } catch (JaException error) {
            throw error;
        } catch (RuntimeException error) {
            throw JaException.protocolError("Invalid frozen tool call", error);
        }
    }

    /** Encodes one approval request including its safe projected argument summary. */
    static JsonObject approvalRequestToJson(ApprovalRequest request) {
        Objects.requireNonNull(request, "request");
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

    /** Decodes one approval request. */
    static ApprovalRequest approvalRequestFromJson(JsonValue value) {
        JsonObject object = requireObject(value, "approvalRequest");
        try {
            return new ApprovalRequest(
                    requiredString(object, "approvalId"),
                    requiredString(object, "batchId"),
                    sessionKeyFromJson(object.get("sessionKey")),
                    requiredString(object, "runId"),
                    requiredInt(object, "turnIndex"),
                    requiredInt(object, "callIndex"),
                    requiredString(object, "toolCallId"),
                    requiredString(object, "toolName"),
                    requireObject(object.get("argumentSummary"), "argumentSummary"),
                    requiredString(object, "reason"),
                    requiredLong(object, "expectedSessionVersion"),
                    requiredString(object, "expectedTipEntryId"),
                    Instant.parse(requiredString(object, "createdAt")),
                    Instant.parse(requiredString(object, "expiresAt")));
        } catch (JaException error) {
            throw error;
        } catch (RuntimeException error) {
            throw JaException.protocolError("Invalid approval request", error);
        }
    }

    /** Encodes one recorded approval resolution audit fact. */
    static JsonObject approvalResolutionToJson(ApprovalResolution resolution) {
        Objects.requireNonNull(resolution, "resolution");
        return JsonObject.builder()
                .put("approvalId", resolution.approvalId())
                .put("decision", resolution.decision().name())
                .put("decidedBy", resolution.decidedBy())
                .put("reason", resolution.reason())
                .put("decidedAt", resolution.decidedAt().toString())
                .build();
    }

    /** Decodes one approval resolution. */
    static ApprovalResolution approvalResolutionFromJson(JsonValue value) {
        JsonObject object = requireObject(value, "approvalResolution");
        try {
            return new ApprovalResolution(
                    requiredString(object, "approvalId"),
                    ApprovalDecision.valueOf(requiredString(object, "decision")),
                    requiredString(object, "decidedBy"),
                    requiredString(object, "reason"),
                    Instant.parse(requiredString(object, "decidedAt")));
        } catch (JaException error) {
            throw error;
        } catch (RuntimeException error) {
            throw JaException.protocolError("Invalid approval resolution", error);
        }
    }

    /** Encodes one approval view pairing request, status, and nullable resolution. */
    static JsonObject approvalViewToJson(ApprovalView view) {
        Objects.requireNonNull(view, "view");
        return JsonObject.builder()
                .put("request", approvalRequestToJson(view.request()))
                .put("status", view.status().name())
                .put("resolution", view.resolution() == null
                        ? JsonNull.INSTANCE
                        : approvalResolutionToJson(view.resolution()))
                .build();
    }

    /** Decodes one approval view. */
    static ApprovalView approvalViewFromJson(JsonValue value) {
        JsonObject object = requireObject(value, "approvalView");
        try {
            JsonValue resolution = object.get("resolution");
            return new ApprovalView(
                    approvalRequestFromJson(object.get("request")),
                    ApprovalStatus.valueOf(requiredString(object, "status")),
                    resolution == null || resolution instanceof JsonNull
                            ? null
                            : approvalResolutionFromJson(resolution));
        } catch (JaException error) {
            throw error;
        } catch (RuntimeException error) {
            throw JaException.protocolError("Invalid approval view", error);
        }
    }

    /** Encodes one durable approval batch with its lifecycle state and views. */
    static JsonObject storedApprovalBatchToJson(StoredApprovalBatch batch) {
        return storedApprovalBatchToJson(batch, null);
    }

    /** Encodes a durable approval batch while externalizing queued attachment payloads. */
    static JsonObject storedApprovalBatchToJson(
            StoredApprovalBatch batch, AttachmentWriter writer) {
        Objects.requireNonNull(batch, "batch");
        List<JsonValue> approvals = new ArrayList<>();
        batch.approvals().forEach(view -> approvals.add(approvalViewToJson(view)));
        return JsonObject.builder()
                .put("batch", suspendedToolBatchToJson(batch.batch(), writer))
                .put("state", batch.state().name())
                .put("batchVersion", batch.batchVersion())
                .put("approvals", JsonArray.of(approvals))
                .put("claimId", nullable(batch.claimId()))
                .put("leaseExpiresAt", nullableInstant(batch.leaseExpiresAt()))
                .build();
    }

    /** Decodes one durable approval batch. */
    static StoredApprovalBatch storedApprovalBatchFromJson(JsonValue value) {
        return storedApprovalBatchFromJson(value, null);
    }

    /** Decodes one durable approval batch resolving optional queued attachment references. */
    static StoredApprovalBatch storedApprovalBatchFromJson(
            JsonValue value, AttachmentResolver resolver) {
        JsonObject object = requireObject(value, "storedApprovalBatch");
        try {
            List<ApprovalView> approvals = new ArrayList<>();
            requireArray(object.get("approvals"), "approvals")
                    .values()
                    .forEach(item -> approvals.add(approvalViewFromJson(item)));
            return new StoredApprovalBatch(
                    suspendedToolBatchFromJson(object.get("batch"), resolver),
                    ApprovalBatchStatus.valueOf(requiredString(object, "state")),
                    requiredLong(object, "batchVersion"),
                    approvals,
                    nullableString(object, "claimId"),
                    nullableInstant(object, "leaseExpiresAt"));
        } catch (JaException error) {
            throw error;
        } catch (RuntimeException error) {
            throw JaException.protocolError("Invalid stored approval batch", error);
        }
    }

    /** Encodes a full tenant-scoped session key. */
    static JsonObject sessionKeyToJson(SessionKey key) {
        Objects.requireNonNull(key, "key");
        return JsonObject.builder()
                .put("tenantId", key.tenantId())
                .put("userId", key.userId())
                .put("sessionId", key.sessionId())
                .build();
    }

    /** Decodes a full tenant-scoped session key. */
    static SessionKey sessionKeyFromJson(JsonValue value) {
        JsonObject object = requireObject(value, "sessionKey");
        return new SessionKey(
                requiredString(object, "tenantId"),
                requiredString(object, "userId"),
                requiredString(object, "sessionId"));
    }

    /** Encodes one tool call preserving argument parse error metadata. */
    private static JsonObject toolCallToJson(ToolCall call) {
        Objects.requireNonNull(call, "call");
        return JsonObject.builder()
                .put("id", call.id())
                .put("name", call.name())
                .put("arguments", call.arguments())
                .put("argumentsError", nullable(call.argumentsError()))
                .build();
    }

    /** Decodes one tool call. */
    private static ToolCall toolCallFromJson(JsonObject object) {
        return new ToolCall(
                requiredString(object, "id"),
                requiredString(object, "name"),
                requireObject(object.get("arguments"), "arguments"),
                nullableString(object, "argumentsError"));
    }

    /** Encodes one immediate tool result including content blocks, audit details, and timing hints. */
    private static JsonObject toolResultToJson(ToolResult result) {
        List<JsonValue> content = new ArrayList<>();
        result.content().forEach(block -> content.add(contentBlockToJson(block)));
        return JsonObject.builder()
                .put("content", JsonArray.of(content))
                .put("details", result.details() == null ? JsonNull.INSTANCE : result.details())
                .put("isError", result.isError())
                .put("terminate", result.terminate())
                .put("duration", result.duration().toString())
                .build();
    }

    /** Decodes one immediate tool result. */
    private static ToolResult toolResultFromJson(JsonValue value) {
        JsonObject object = requireObject(value, "toolResult");
        try {
            List<ContentBlock> content = new ArrayList<>();
            requireArray(object.get("content"), "content")
                    .values()
                    .forEach(item -> content.add(contentBlockFromJson(item)));
            JsonValue details = object.get("details");
            return new ToolResult(
                    content,
                    details == null || details instanceof JsonNull ? null : details,
                    requiredBoolean(object, "isError"),
                    requiredBoolean(object, "terminate"),
                    Duration.parse(requiredString(object, "duration")));
        } catch (JaException error) {
            throw error;
        } catch (RuntimeException error) {
            throw JaException.protocolError("Invalid tool result", error);
        }
    }

    /** Encodes one content block using the provider-neutral canonical message block vocabulary. */
    private static JsonObject contentBlockToJson(ContentBlock block) {
        if (block instanceof TextContent text) {
            return JsonObject.builder()
                    .put("type", "text")
                    .put("text", text.text())
                    .put("textSignature", nullable(text.textSignature()))
                    .build();
        }
        if (block instanceof ThinkingContent thinking) {
            return JsonObject.builder()
                    .put("type", "thinking")
                    .put("thinking", thinking.thinking())
                    .put("thinkingSignature", nullable(thinking.thinkingSignature()))
                    .put("redacted", thinking.redacted())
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
        if (block instanceof ToolCall call) {
            return JsonObject.builder()
                    .put("type", "tool-call")
                    .put("id", call.id())
                    .put("name", call.name())
                    .put("arguments", call.arguments())
                    .put("argumentsError", nullable(call.argumentsError()))
                    .build();
        }
        throw JaException.protocolError(
                "Unsupported stored content block: " + block.getClass().getName());
    }

    /** Decodes one persisted content block. */
    private static ContentBlock contentBlockFromJson(JsonValue value) {
        JsonObject object = requireObject(value, "contentBlock");
        String type = requiredString(object, "type");
        return switch (type) {
            case "text" -> new TextContent(
                    requiredString(object, "text"), nullableString(object, "textSignature"));
            case "thinking" -> new ThinkingContent(
                    requiredString(object, "thinking"),
                    nullableString(object, "thinkingSignature"),
                    requiredBoolean(object, "redacted"));
            case "image" -> new ImageContent(
                    requiredString(object, "base64Data"), requiredString(object, "mimeType"));
            case "document" -> new DocumentContent(
                    requiredString(object, "base64Data"),
                    requiredString(object, "mimeType"),
                    requiredString(object, "fileName"));
            case "tool-call" -> toolCallFromJson(object);
            default -> throw JaException.protocolError("Unknown stored content block type: " + type);
        };
    }

    /** Decodes pending queue user messages while rejecting non-user message payloads. */
    private static List<UserMessage> userMessagesFromJson(
            JsonArray array, AttachmentResolver resolver) {
        List<UserMessage> messages = new ArrayList<>();
        for (JsonValue value : array.values()) {
            Message message = MessageCodec.fromJson(value, resolver);
            if (!(message instanceof UserMessage user)) {
                throw JaException.protocolError("Pending continuation queue must contain user messages");
            }
            messages.add(user);
        }
        return messages;
    }

    /** Maps a persisted run-state name without silently accepting unknown values. */
    private static RunState runState(String value) {
        try {
            return RunState.valueOf(value);
        } catch (IllegalArgumentException error) {
            throw JaException.protocolError("Unknown run state: " + value, error);
        }
    }

    /** Converts a nullable string to JSON string or explicit JSON null. */
    private static JsonValue nullable(String value) {
        return value == null ? JsonNull.INSTANCE : new JsonString(value);
    }

    /** Converts a nullable instant to a JSON timestamp string or explicit JSON null. */
    private static JsonValue nullableInstant(Instant value) {
        return value == null ? JsonNull.INSTANCE : new JsonString(value.toString());
    }

    /** Reads a nullable instant field. */
    private static Instant nullableInstant(JsonObject object, String name) {
        String value = nullableString(object, name);
        return value == null ? null : Instant.parse(value);
    }

    /** Reads a required string field. */
    private static String requiredString(JsonObject object, String name) {
        JsonValue value = object.get(name);
        if (!(value instanceof JsonString string)) {
            throw JaException.protocolError("Expected string field: " + name);
        }
        return string.value();
    }

    /** Reads a nullable string field rejecting other JSON types. */
    private static String nullableString(JsonObject object, String name) {
        JsonValue value = object.get(name);
        if (value == null || value instanceof JsonNull) {
            return null;
        }
        if (!(value instanceof JsonString string)) {
            throw JaException.protocolError("Expected nullable string field: " + name);
        }
        return string.value();
    }

    /** Reads an exact long field. */
    private static long requiredLong(JsonObject object, String name) {
        JsonValue value = object.get(name);
        if (!(value instanceof JsonNumber number)) {
            throw JaException.protocolError("Expected numeric field: " + name);
        }
        try {
            return number.value().longValueExact();
        } catch (ArithmeticException error) {
            throw JaException.protocolError("Numeric field is not an exact long: " + name, error);
        }
    }

    /** Reads an optional long field, defaulting records written before the field existed. */
    private static long optionalLong(JsonObject object, String name, long defaultValue) {
        JsonValue value = object.get(name);
        return value == null || value instanceof JsonNull ? defaultValue : requiredLong(object, name);
    }

    /** Reads an exact int field. */
    private static int requiredInt(JsonObject object, String name) {
        long value = requiredLong(object, name);
        if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
            throw JaException.protocolError("Numeric field is out of int range: " + name);
        }
        return (int) value;
    }

    /** Reads a required boolean field. */
    private static boolean requiredBoolean(JsonObject object, String name) {
        JsonValue value = object.get(name);
        if (!(value instanceof JsonBoolean bool)) {
            throw JaException.protocolError("Expected boolean field: " + name);
        }
        return bool.value();
    }

    /** Reads a required object field. */
    private static JsonObject requireObject(JsonValue value, String name) {
        if (!(value instanceof JsonObject object)) {
            throw JaException.protocolError("Expected object field: " + name);
        }
        return object;
    }

    /** Reads a required array field. */
    private static JsonArray requireArray(JsonValue value, String name) {
        if (!(value instanceof JsonArray array)) {
            throw JaException.protocolError("Expected array field: " + name);
        }
        return array;
    }
}
