/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store.codec;

import io.github.kongweiguang.ja.agent.context.ContextBudget;
import io.github.kongweiguang.ja.agent.context.ContextPolicy;
import io.github.kongweiguang.ja.agent.execution.ExecutionPhase;
import io.github.kongweiguang.ja.agent.execution.OutputProgress;
import io.github.kongweiguang.ja.agent.output.OutputStrategyMode;
import io.github.kongweiguang.ja.agent.execution.PendingQueues;
import io.github.kongweiguang.ja.agent.execution.RunCheckpoint;
import io.github.kongweiguang.ja.agent.execution.TurnSnapshot;
import io.github.kongweiguang.ja.agent.governance.CostPolicy;
import io.github.kongweiguang.ja.agent.governance.LoopGuardPolicy;
import io.github.kongweiguang.ja.agent.governance.MoneyAmount;
import io.github.kongweiguang.ja.agent.governance.RunAccounting;
import io.github.kongweiguang.ja.agent.governance.RunBudget;
import io.github.kongweiguang.ja.agent.execution.intent.OutcomeDisposition;
import io.github.kongweiguang.ja.agent.execution.intent.OutcomeResolutionRequest;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntent;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntentState;
import io.github.kongweiguang.ja.agent.profile.AccessScope;
import io.github.kongweiguang.ja.agent.profile.RunProfileSnapshot;
import io.github.kongweiguang.ja.agent.run.ExecutionFence;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.session.attachment.AttachmentRef;
import io.github.kongweiguang.ja.agent.session.attachment.AttachmentResolver;
import io.github.kongweiguang.ja.agent.session.attachment.AttachmentWriter;
import io.github.kongweiguang.ja.agent.session.EntryType;
import io.github.kongweiguang.ja.agent.store.CancellationIntent;
import io.github.kongweiguang.ja.agent.store.JournalEvent;
import io.github.kongweiguang.ja.agent.store.JournalEventDraft;
import io.github.kongweiguang.ja.agent.session.SessionEntry;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.store.StoredRun;
import io.github.kongweiguang.ja.agent.subrun.SubRunPolicy;
import io.github.kongweiguang.ja.agent.suspension.ApprovalAnswer;
import io.github.kongweiguang.ja.agent.suspension.ApprovalConstraints;
import io.github.kongweiguang.ja.agent.suspension.ApprovalRequest;
import io.github.kongweiguang.ja.agent.suspension.ChildOutcomeSummary;
import io.github.kongweiguang.ja.agent.suspension.ChildWaitRequest;
import io.github.kongweiguang.ja.agent.suspension.ChildWaitResult;
import io.github.kongweiguang.ja.agent.suspension.InputRequest;
import io.github.kongweiguang.ja.agent.suspension.InputSubmission;
import io.github.kongweiguang.ja.agent.suspension.ItemState;
import io.github.kongweiguang.ja.agent.suspension.SuspensionAnswer;
import io.github.kongweiguang.ja.agent.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.agent.suspension.SuspensionItem;
import io.github.kongweiguang.ja.agent.suspension.SuspensionKind;
import io.github.kongweiguang.ja.agent.suspension.SuspensionRequest;
import io.github.kongweiguang.ja.agent.suspension.SuspensionState;
import io.github.kongweiguang.ja.agent.tool.ReplayPolicy;
import io.github.kongweiguang.ja.agent.tool.ToolExecutionMode;
import io.github.kongweiguang.ja.agent.tool.ToolExecutionPolicy;
import io.github.kongweiguang.ja.agent.tool.ToolOrigin;
import io.github.kongweiguang.ja.agent.tool.ToolResult;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JsonArray;
import io.github.kongweiguang.ja.ai.json.JsonBoolean;
import io.github.kongweiguang.ja.ai.json.JsonNull;
import io.github.kongweiguang.ja.ai.json.JsonNumber;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.json.JsonString;
import io.github.kongweiguang.ja.ai.json.JsonValue;
import io.github.kongweiguang.ja.ai.model.AttachmentLimits;
import io.github.kongweiguang.ja.ai.model.CompatibilityProfile;
import io.github.kongweiguang.ja.ai.model.ContentBlock;
import io.github.kongweiguang.ja.ai.model.DocumentContent;
import io.github.kongweiguang.ja.ai.model.ImageContent;
import io.github.kongweiguang.ja.ai.model.MediaModality;
import io.github.kongweiguang.ja.ai.model.Message;
import io.github.kongweiguang.ja.ai.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.PromptCachePolicy;
import io.github.kongweiguang.ja.ai.model.TextContent;
import io.github.kongweiguang.ja.ai.model.ThinkingContent;
import io.github.kongweiguang.ja.ai.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.model.ToolCall;
import io.github.kongweiguang.ja.ai.model.UserMessage;
import java.math.BigDecimal;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Lossless JSON codecs for every Ja 1.0 durable store record.
 *
 * <p>Operates solely on domain {@link JsonValue} trees so memory, JSONL, and external store
 * adapters share one schema without leaking Jackson, Spring, Solon, or runtime object instances.
 * Monetary amounts persist as exact decimal strings to preserve scale and avoid binary-float drift.
 *
 * @author kongweiguang
 */
public final class StoreRecordCodec {
    /** Prevents instantiation of this stateless codec holder. */
    private StoreRecordCodec() {
    }

    /** Encodes a full tenant-scoped session key. */
    public static JsonObject sessionKeyToJson(SessionKey key) {
        Objects.requireNonNull(key, "key");
        return JsonObject.builder()
                .put("tenantId", key.tenantId())
                .put("userId", key.userId())
                .put("sessionId", key.sessionId())
                .build();
    }

    /** Decodes and validates a full tenant-scoped session key. */
    public static SessionKey sessionKeyFromJson(JsonValue value) {
        JsonObject object = requireObject(value, "sessionKey");
        return new SessionKey(
                requiredString(object, "tenantId"),
                requiredString(object, "userId"),
                requiredString(object, "sessionId"));
    }

    /** Encodes a tenant-scoped run key. */
    public static JsonObject runKeyToJson(RunKey key) {
        Objects.requireNonNull(key, "key");
        return JsonObject.builder()
                .put("sessionKey", sessionKeyToJson(key.sessionKey()))
                .put("runId", key.runId())
                .build();
    }

    /** Decodes and validates a tenant-scoped run key. */
    public static RunKey runKeyFromJson(JsonValue value) {
        JsonObject object = requireObject(value, "runKey");
        return new RunKey(
                sessionKeyFromJson(object.get("sessionKey")),
                requiredString(object, "runId"));
    }

    /** Encodes a session header snapshot with explicit null pointers for empty or active trees. */
    public static JsonObject sessionSnapshotToJson(SessionSnapshot snapshot) {
        Objects.requireNonNull(snapshot, "snapshot");
        JsonObject.Builder metadata = JsonObject.builder();
        snapshot.metadata().forEach(metadata::put);
        return JsonObject.builder()
                .put("key", sessionKeyToJson(snapshot.key()))
                .put("version", snapshot.version())
                .put("tipEntryId", nullable(snapshot.tipEntryId()))
                .put("activeRunId", nullable(snapshot.activeRunId()))
                .put("title", nullable(snapshot.title()))
                .put("metadata", metadata.build())
                .put("createdAt", snapshot.createdAt().toString())
                .put("updatedAt", snapshot.updatedAt().toString())
                .put("archivedAt", nullableInstant(snapshot.archivedAt()))
                .build();
    }

    /** Decodes and validates a session header snapshot. */
    public static SessionSnapshot sessionSnapshotFromJson(JsonValue value) {
        JsonObject object = requireObject(value, "sessionSnapshot");
        try {
            Map<String, String> metadata = new LinkedHashMap<>();
            requireObject(object.get("metadata"), "metadata")
                    .fields()
                    .forEach((name, item) -> metadata.put(name, requiredStringValue(item, "metadata value")));
            return new SessionSnapshot(
                    sessionKeyFromJson(object.get("key")),
                    requiredLong(object, "version"),
                    nullableString(object, "tipEntryId"),
                    nullableString(object, "activeRunId"),
                    nullableString(object, "title"),
                    metadata,
                    Instant.parse(requiredString(object, "createdAt")),
                    Instant.parse(requiredString(object, "updatedAt")),
                    nullableInstant(object, "archivedAt"));
        } catch (JaException error) {
            throw error;
        } catch (RuntimeException error) {
            throw JaException.protocolError("Invalid session snapshot", error);
        }
    }

    /** Encodes one append-only session tree entry. */
    public static JsonObject sessionEntryToJson(SessionEntry entry) {
        Objects.requireNonNull(entry, "entry");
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

    /** Decodes and validates one append-only session tree entry. */
    public static SessionEntry sessionEntryFromJson(JsonValue value) {
        JsonObject object = requireObject(value, "sessionEntry");
        JsonValue payload = object.get("payload");
        if (payload == null) {
            throw JaException.protocolError("Missing entry payload");
        }
        try {
            return new SessionEntry(
                    requiredString(object, "id"),
                    requiredString(object, "sessionId"),
                    nullableString(object, "parentId"),
                    requiredLong(object, "revision"),
                    parseEnum(EntryType.class, requiredString(object, "type"), "entry type"),
                    payload,
                    Instant.parse(requiredString(object, "createdAt")));
        } catch (JaException error) {
            throw error;
        } catch (RuntimeException error) {
            throw JaException.protocolError("Invalid session entry", error);
        }
    }

    /** Encodes one attachment metadata reference without its binary payload. */
    public static JsonObject attachmentRefToJson(AttachmentRef reference) {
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

    /** Decodes and validates one attachment metadata reference. */
    public static AttachmentRef attachmentRefFromJson(JsonValue value) {
        JsonObject object = requireObject(value, "attachmentRef");
        try {
            return new AttachmentRef(
                    requiredString(object, "attachmentId"),
                    parseEnum(MediaModality.class, requiredString(object, "modality"), "modality"),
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

    /** Encodes an execution ownership fence token. */
    public static JsonObject executionFenceToJson(ExecutionFence fence) {
        Objects.requireNonNull(fence, "fence");
        return JsonObject.builder()
                .put("ownerId", fence.ownerId())
                .put("generation", fence.generation())
                .put("leaseUntil", fence.leaseUntil().toString())
                .build();
    }

    /** Decodes and validates an execution ownership fence token. */
    public static ExecutionFence executionFenceFromJson(JsonValue value) {
        JsonObject object = requireObject(value, "executionFence");
        try {
            return new ExecutionFence(
                    requiredString(object, "ownerId"),
                    requiredLong(object, "generation"),
                    Instant.parse(requiredString(object, "leaseUntil")));
        } catch (JaException error) {
            throw error;
        } catch (RuntimeException error) {
            throw JaException.protocolError("Invalid execution fence", error);
        }
    }

    /** Encodes a monetary amount using an exact plain decimal string to avoid float rounding. */
    public static JsonObject moneyAmountToJson(MoneyAmount money) {
        Objects.requireNonNull(money, "money");
        return JsonObject.builder()
                .put("amount", money.amount().toPlainString())
                .put("currency", money.currency())
                .build();
    }

    /** Decodes and validates a monetary amount from its exact decimal string representation. */
    public static MoneyAmount moneyAmountFromJson(JsonValue value) {
        JsonObject object = requireObject(value, "moneyAmount");
        try {
            return new MoneyAmount(
                    new BigDecimal(requiredString(object, "amount")),
                    requiredString(object, "currency"));
        } catch (JaException error) {
            throw error;
        } catch (RuntimeException error) {
            throw JaException.protocolError("Invalid money amount", error);
        }
    }

    /** Encodes a durable monotonic cancellation intent. */
    public static JsonObject cancellationIntentToJson(CancellationIntent intent) {
        Objects.requireNonNull(intent, "intent");
        return JsonObject.builder()
                .put("operationKey", intent.operationKey())
                .put("actor", intent.actor())
                .put("reason", intent.reason())
                .put("requestedAt", intent.requestedAt().toString())
                .build();
    }

    /** Decodes and validates a durable monotonic cancellation intent. */
    public static CancellationIntent cancellationIntentFromJson(JsonValue value) {
        JsonObject object = requireObject(value, "cancellationIntent");
        try {
            return new CancellationIntent(
                    requiredString(object, "operationKey"),
                    requiredString(object, "actor"),
                    requiredString(object, "reason"),
                    Instant.parse(requiredString(object, "requestedAt")));
        } catch (JaException error) {
            throw error;
        } catch (RuntimeException error) {
            throw JaException.protocolError("Invalid cancellation intent", error);
        }
    }

    /** Encodes an authoritative {@link ToolOrigin} with an explicit {@code kind} discriminator. */
    public static JsonObject toolOriginToJson(ToolOrigin origin) {
        Objects.requireNonNull(origin, "origin");
        return switch (origin) {
            case ToolOrigin.Local ignored -> JsonObject.builder()
                    .put("kind", "LOCAL")
                    .build();
            case ToolOrigin.Extension extension -> JsonObject.builder()
                    .put("kind", "EXTENSION")
                    .put("extensionId", extension.extensionId())
                    .build();
            case ToolOrigin.Mcp mcp -> JsonObject.builder()
                    .put("kind", "MCP")
                    .put("serverId", mcp.serverId())
                    .put("remoteToolName", mcp.remoteToolName())
                    .build();
        };
    }

    /** Decodes and validates an authoritative {@link ToolOrigin}. */
    public static ToolOrigin toolOriginFromJson(JsonValue value) {
        JsonObject object = requireObject(value, "toolOrigin");
        try {
            String kind = requiredString(object, "kind");
            return switch (kind) {
                case "LOCAL" -> ToolOrigin.local();
                case "EXTENSION" -> ToolOrigin.extension(requiredString(object, "extensionId"));
                case "MCP" -> ToolOrigin.mcp(
                        requiredString(object, "serverId"),
                        requiredString(object, "remoteToolName"));
                default -> throw JaException.protocolError("Unknown tool origin kind: " + kind);
            };
        } catch (JaException error) {
            throw error;
        } catch (RuntimeException error) {
            throw JaException.protocolError("Invalid tool origin", error);
        }
    }

    /** Encodes a run budget with explicit nulls for uncapped dimensions and explicit cost policy. */
    public static JsonObject runBudgetToJson(RunBudget budget) {
        Objects.requireNonNull(budget, "budget");
        return JsonObject.builder()
                .put("maxModelCalls", nullableInt(budget.maxModelCalls()))
                .put("maxToolCalls", nullableInt(budget.maxToolCalls()))
                .put("maxInputTokens", nullableLong(budget.maxInputTokens()))
                .put("maxOutputTokens", nullableLong(budget.maxOutputTokens()))
                .put("maxTotalTokens", nullableLong(budget.maxTotalTokens()))
                .put("maxActiveDuration", nullableDuration(budget.maxActiveDuration()))
                .put("deadline", nullableInstant(budget.deadline()))
                .put("maxCost", budget.maxCost() == null ? JsonNull.INSTANCE : moneyAmountToJson(budget.maxCost()))
                .put("costPolicy", budget.costPolicy().name())
                .build();
    }

    /** Decodes and validates a run budget, defaulting absent {@code costPolicy} to {@code TRACK_IF_AVAILABLE}. */
    public static RunBudget runBudgetFromJson(JsonValue value) {
        JsonObject object = requireObject(value, "runBudget");
        try {
            JsonValue maxCost = object.get("maxCost");
            String costPolicyName = nullableString(object, "costPolicy");
            CostPolicy costPolicy = costPolicyName == null
                    ? CostPolicy.TRACK_IF_AVAILABLE
                    : parseEnum(CostPolicy.class, costPolicyName, "cost policy");
            return new RunBudget(
                    nullableInt(object, "maxModelCalls"),
                    nullableInt(object, "maxToolCalls"),
                    nullableLong(object, "maxInputTokens"),
                    nullableLong(object, "maxOutputTokens"),
                    nullableLong(object, "maxTotalTokens"),
                    nullableDuration(object, "maxActiveDuration"),
                    nullableInstant(object, "deadline"),
                    isAbsent(maxCost) ? null : moneyAmountFromJson(maxCost),
                    costPolicy);
        } catch (JaException error) {
            throw error;
        } catch (RuntimeException error) {
            throw JaException.protocolError("Invalid run budget", error);
        }
    }

    /** Encodes a cumulative run accounting snapshot. */
    public static JsonObject runAccountingToJson(RunAccounting accounting) {
        Objects.requireNonNull(accounting, "accounting");
        return JsonObject.builder()
                .put("modelCalls", accounting.modelCalls())
                .put("toolCalls", accounting.toolCalls())
                .put("consumedUsage", MessageCodec.usageToJson(accounting.consumedUsage()))
                .put("reservedUsage", MessageCodec.usageToJson(accounting.reservedUsage()))
                .put("unknownUsagePresent", accounting.unknownUsagePresent())
                .put("turnCount", accounting.turnCount())
                .put("activeDuration", accounting.activeDuration().toString())
                .put("estimatedCost", accounting.estimatedCost() == null
                        ? JsonNull.INSTANCE
                        : moneyAmountToJson(accounting.estimatedCost()))
                .build();
    }

    /** Decodes and validates a cumulative run accounting snapshot. */
    public static RunAccounting runAccountingFromJson(JsonValue value) {
        JsonObject object = requireObject(value, "runAccounting");
        try {
            JsonValue cost = object.get("estimatedCost");
            return new RunAccounting(
                    requiredInt(object, "modelCalls"),
                    requiredInt(object, "toolCalls"),
                    MessageCodec.usageFromJson(requireObject(object.get("consumedUsage"), "consumedUsage")),
                    MessageCodec.usageFromJson(requireObject(object.get("reservedUsage"), "reservedUsage")),
                    requiredBoolean(object, "unknownUsagePresent"),
                    requiredInt(object, "turnCount"),
                    Duration.parse(requiredString(object, "activeDuration")),
                    isAbsent(cost) ? null : moneyAmountFromJson(cost));
        } catch (JaException error) {
            throw error;
        } catch (RuntimeException error) {
            throw JaException.protocolError("Invalid run accounting", error);
        }
    }

    /** Encodes tool execution timeout, concurrency, mode, and replay bounds. */
    public static JsonObject toolExecutionPolicyToJson(ToolExecutionPolicy policy) {
        Objects.requireNonNull(policy, "policy");
        return JsonObject.builder()
                .put("timeout", policy.timeout().toString())
                .put("mode", policy.mode().name())
                .put("maxConcurrent", policy.maxConcurrent())
                .put("maxReplayAttempts", policy.maxReplayAttempts())
                .build();
    }

    /** Decodes and validates a tool execution policy. */
    public static ToolExecutionPolicy toolExecutionPolicyFromJson(JsonValue value) {
        JsonObject object = requireObject(value, "toolExecutionPolicy");
        try {
            return new ToolExecutionPolicy(
                    Duration.parse(requiredString(object, "timeout")),
                    parseEnum(ToolExecutionMode.class, requiredString(object, "mode"), "tool execution mode"),
                    requiredInt(object, "maxConcurrent"),
                    requiredInt(object, "maxReplayAttempts"));
        } catch (JaException error) {
            throw error;
        } catch (RuntimeException error) {
            throw JaException.protocolError("Invalid tool execution policy", error);
        }
    }

    /** Encodes a loop guard configuration preserving exempt tool names. */
    public static JsonObject loopGuardPolicyToJson(LoopGuardPolicy policy) {
        Objects.requireNonNull(policy, "policy");
        return JsonObject.builder()
                .put("enabled", policy.enabled())
                .put("windowSize", policy.windowSize())
                .put("repeatThreshold", policy.repeatThreshold())
                .put("consecutiveFailureThreshold", policy.consecutiveFailureThreshold())
                .put("exemptTools", stringArray(policy.exemptTools()))
                .build();
    }

    /** Decodes and validates a loop guard policy. */
    public static LoopGuardPolicy loopGuardPolicyFromJson(JsonValue value) {
        JsonObject object = requireObject(value, "loopGuardPolicy");
        try {
            return new LoopGuardPolicy(
                    requiredBoolean(object, "enabled"),
                    requiredInt(object, "windowSize"),
                    requiredInt(object, "repeatThreshold"),
                    requiredInt(object, "consecutiveFailureThreshold"),
                    stringSetFromJson(requireArray(object.get("exemptTools"), "exemptTools")));
        } catch (JaException error) {
            throw error;
        } catch (RuntimeException error) {
            throw JaException.protocolError("Invalid loop guard policy", error);
        }
    }

    /** Encodes a prompt caching policy. */
    public static JsonObject promptCachePolicyToJson(PromptCachePolicy policy) {
        Objects.requireNonNull(policy, "policy");
        return JsonObject.builder()
                .put("mode", policy.mode().name())
                .put("cacheKey", nullable(policy.cacheKey()))
                .put("retention", nullable(policy.retention()))
                .put("cacheSystemPrompt", policy.cacheSystemPrompt())
                .put("cacheTools", policy.cacheTools())
                .put("cacheHistoryBreakpoint", policy.cacheHistoryBreakpoint())
                .build();
    }

    /** Decodes and validates a prompt caching policy. */
    public static PromptCachePolicy promptCachePolicyFromJson(JsonValue value) {
        JsonObject object = requireObject(value, "promptCachePolicy");
        try {
            return new PromptCachePolicy(
                    parseEnum(PromptCachePolicy.Mode.class, requiredString(object, "mode"), "cache mode"),
                    nullableString(object, "cacheKey"),
                    nullableString(object, "retention"),
                    requiredBoolean(object, "cacheSystemPrompt"),
                    requiredBoolean(object, "cacheTools"),
                    requiredBoolean(object, "cacheHistoryBreakpoint"));
        } catch (JaException error) {
            throw error;
        } catch (RuntimeException error) {
            throw JaException.protocolError("Invalid prompt cache policy", error);
        }
    }

    /** Encodes a sub-run policy. */
    public static JsonObject subRunPolicyToJson(SubRunPolicy policy) {
        Objects.requireNonNull(policy, "policy");
        return JsonObject.builder()
                .put("maxDepth", policy.maxDepth())
                .put("maxConcurrentChildren", policy.maxConcurrentChildren())
                .put("inheritAttachments", policy.inheritAttachments())
                .put("allowedTools", stringArray(policy.allowedTools()))
                .build();
    }

    /** Decodes and validates a sub-run policy. */
    public static SubRunPolicy subRunPolicyFromJson(JsonValue value) {
        JsonObject object = requireObject(value, "subRunPolicy");
        try {
            return new SubRunPolicy(
                    requiredInt(object, "maxDepth"),
                    requiredInt(object, "maxConcurrentChildren"),
                    requiredBoolean(object, "inheritAttachments"),
                    stringSetFromJson(requireArray(object.get("allowedTools"), "allowedTools")));
        } catch (JaException error) {
            throw error;
        } catch (RuntimeException error) {
            throw JaException.protocolError("Invalid sub-run policy", error);
        }
    }

    /** Encodes a model reference including compatibility and capabilities without credentials. */
    public static JsonObject modelRefToJson(ModelRef model) {
        Objects.requireNonNull(model, "model");
        return JsonObject.builder()
                .put("provider", model.provider())
                .put("model", model.model())
                .put("api", model.api())
                .put("endpoint", model.endpoint().toString())
                .put("credentialId", nullable(model.credentialId()))
                .put("compatibility", compatibilityToJson(model.compatibility()))
                .put("capabilities", capabilitiesToJson(model.capabilities()))
                .build();
    }

    /** Decodes and validates a model reference. */
    public static ModelRef modelRefFromJson(JsonValue value) {
        JsonObject object = requireObject(value, "modelRef");
        try {
            return new ModelRef(
                    requiredString(object, "provider"),
                    requiredString(object, "model"),
                    requiredString(object, "api"),
                    URI.create(requiredString(object, "endpoint")),
                    nullableString(object, "credentialId"),
                    compatibilityFromJson(object.get("compatibility")),
                    capabilitiesFromJson(object.get("capabilities")));
        } catch (JaException error) {
            throw error;
        } catch (RuntimeException error) {
            throw JaException.protocolError("Invalid model reference", error);
        }
    }

    /** Encodes an explicit access scope without collapsing ALL, NONE, and ONLY. */
    public static JsonObject accessScopeToJson(AccessScope scope) {
        Objects.requireNonNull(scope, "scope");
        return JsonObject.builder()
                .put("mode", scope.mode().name())
                .put("allowedIds", stringArray(new TreeSet<>(scope.allowedIds())))
                .build();
    }

    /**
     * Decodes an access scope strictly, rejecting mode/set combinations that could change meaning.
     * In particular, an empty ONLY list is malformed on the wire rather than silently becoming ALL.
     */
    public static AccessScope accessScopeFromJson(JsonValue value) {
        JsonObject object = requireObject(value, "accessScope");
        try {
            AccessScope.Mode mode = parseEnum(
                    AccessScope.Mode.class, requiredString(object, "mode"), "access scope mode");
            Set<String> allowedIds = stringSetFromJson(
                    requireArray(object.get("allowedIds"), "allowedIds"));
            if (mode == AccessScope.Mode.ONLY && allowedIds.isEmpty()) {
                throw JaException.protocolError("ONLY access scope requires at least one allowedId");
            }
            if (mode != AccessScope.Mode.ONLY && !allowedIds.isEmpty()) {
                throw JaException.protocolError("ALL/NONE access scope must have empty allowedIds");
            }
            return switch (mode) {
                case ALL -> AccessScope.all();
                case NONE -> AccessScope.none();
                case ONLY -> AccessScope.only(allowedIds);
            };
        } catch (RuntimeException error) {
            throw protocolFailure("Invalid access scope", error);
        }
    }

    /** Encodes approval constraints with ISO-8601 durations and deterministic collection order. */
    public static JsonObject approvalConstraintsToJson(ApprovalConstraints constraints) {
        Objects.requireNonNull(constraints, "constraints");
        JsonObject.Builder toolTimeouts = JsonObject.builder();
        for (Map.Entry<String, Duration> entry :
                new TreeMap<>(constraints.toolTimeouts()).entrySet()) {
            toolTimeouts.put(entry.getKey(), entry.getValue().toString());
        }
        return JsonObject.builder()
                .put("timeout", nullableDuration(constraints.timeout()))
                .put("toolTimeouts", toolTimeouts.build())
                .put("requiredTools", stringArray(new TreeSet<>(constraints.requiredTools())))
                .put("revision", nullable(constraints.revision()))
                .build();
    }

    /** Decodes approval constraints and translates domain validation failures to protocol errors. */
    public static ApprovalConstraints approvalConstraintsFromJson(JsonValue value) {
        JsonObject object = requireObject(value, "approvalConstraints");
        try {
            Map<String, Duration> toolTimeouts = new LinkedHashMap<>();
            requireObject(object.get("toolTimeouts"), "toolTimeouts")
                    .fields()
                    .forEach((toolName, timeout) -> toolTimeouts.put(
                            toolName,
                            Duration.parse(requiredStringValue(timeout, "toolTimeouts value"))));
            Set<String> requiredTools = stringSetFromJson(
                    requireArray(object.get("requiredTools"), "requiredTools"));
            return new ApprovalConstraints(
                    nullableDuration(object, "timeout"),
                    toolTimeouts,
                    requiredTools,
                    nullableString(object, "revision"));
        } catch (RuntimeException error) {
            throw protocolFailure("Invalid approval constraints", error);
        }
    }

    /** Encodes all context-window budget fields used by compaction and retention decisions. */
    public static JsonObject contextBudgetToJson(ContextBudget budget) {
        Objects.requireNonNull(budget, "budget");
        return JsonObject.builder()
                .put("contextWindowTokens", budget.contextWindowTokens())
                .put("outputReserveTokens", budget.outputReserveTokens())
                .put("autoCompactThreshold", budget.autoCompactThreshold())
                .put("keepRecentTurns", budget.keepRecentTurns())
                .build();
    }

    /** Decodes a context budget with exact integer and finite numeric type checking. */
    public static ContextBudget contextBudgetFromJson(JsonValue value) {
        JsonObject object = requireObject(value, "contextBudget");
        try {
            return new ContextBudget(
                    requiredInt(object, "contextWindowTokens"),
                    requiredInt(object, "outputReserveTokens"),
                    requiredDouble(object, "autoCompactThreshold"),
                    requiredInt(object, "keepRecentTurns"));
        } catch (RuntimeException error) {
            throw protocolFailure("Invalid context budget", error);
        }
    }

    /** Encodes all eleven context-policy components, including the nested budget. */
    public static JsonObject contextPolicyToJson(ContextPolicy policy) {
        Objects.requireNonNull(policy, "policy");
        return JsonObject.builder()
                .put("budget", contextBudgetToJson(policy.budget()))
                .put("autoEnabled", policy.autoEnabled())
                .put("safetyMarginTokens", policy.safetyMarginTokens())
                .put("keepRecentTokens", policy.keepRecentTokens())
                .put("targetUtilization", policy.targetUtilization())
                .put("protectedToolTokens", policy.protectedToolTokens())
                .put("maxSummaryTokens", policy.maxSummaryTokens())
                .put("maxSummaryCalls", policy.maxSummaryCalls())
                .put("observationPruningEnabled", policy.observationPruningEnabled())
                .put("overflowRecoveryEnabled", policy.overflowRecoveryEnabled())
                .put("maxOverflowRecoveryAttempts", policy.maxOverflowRecoveryAttempts())
                .build();
    }

    /** Decodes every context-policy field strictly so persisted compaction behavior cannot drift. */
    public static ContextPolicy contextPolicyFromJson(JsonValue value) {
        JsonObject object = requireObject(value, "contextPolicy");
        try {
            return new ContextPolicy(
                    contextBudgetFromJson(object.get("budget")),
                    requiredBoolean(object, "autoEnabled"),
                    requiredInt(object, "safetyMarginTokens"),
                    requiredInt(object, "keepRecentTokens"),
                    requiredDouble(object, "targetUtilization"),
                    requiredInt(object, "protectedToolTokens"),
                    requiredInt(object, "maxSummaryTokens"),
                    requiredInt(object, "maxSummaryCalls"),
                    requiredBoolean(object, "observationPruningEnabled"),
                    requiredBoolean(object, "overflowRecoveryEnabled"),
                    requiredInt(object, "maxOverflowRecoveryAttempts"));
        } catch (RuntimeException error) {
            throw protocolFailure("Invalid context policy", error);
        }
    }

    /** Encodes a frozen run profile snapshot captured at admission. */
    public static JsonObject runProfileSnapshotToJson(RunProfileSnapshot profile) {
        Objects.requireNonNull(profile, "profile");
        List<JsonValue> candidates = new ArrayList<>(profile.candidateModels().size());
        for (ModelRef candidate : profile.candidateModels()) {
            candidates.add(modelRefToJson(candidate));
        }
        return JsonObject.builder()
                .put("profileId", profile.profileId())
                .put("version", profile.version())
                .put("fingerprint", profile.fingerprint())
                .put("sessionKey", sessionKeyToJson(profile.sessionKey()))
                .put("defaultModel", modelRefToJson(profile.defaultModel()))
                .put("candidateModels", JsonArray.of(candidates))
                .put("allowedTools", stringArray(profile.allowedTools()))
                .put("mcpServerIds", stringArray(profile.mcpServerIds()))
                .put("budget", runBudgetToJson(profile.budget()))
                .put("toolExecutionPolicy", toolExecutionPolicyToJson(profile.toolExecutionPolicy()))
                .put("loopGuardPolicy", loopGuardPolicyToJson(profile.loopGuardPolicy()))
                .put("cachePolicy", promptCachePolicyToJson(profile.cachePolicy()))
                .put("thinkingLevel", profile.thinkingLevel().name())
                .put("subRunPolicy", subRunPolicyToJson(profile.subRunPolicy()))
                .put("outputContractId", nullable(profile.outputContractId()))
                .put("maxTokens", nullableInt(profile.maxTokens()))
                .put("temperature", nullableDouble(profile.temperature()))
                .put("toolScope", accessScopeToJson(profile.toolScope()))
                .put("mcpServerScope", accessScopeToJson(profile.mcpServerScope()))
                .put("contextPolicy", profile.contextPolicy() == null
                        ? JsonNull.INSTANCE
                        : contextPolicyToJson(profile.contextPolicy()))
                .put("approvalConstraints", approvalConstraintsToJson(profile.approvalConstraints()))
                .put("maxTurns", nullableInt(profile.maxTurns()))
                .put("fingerprintVersion", profile.fingerprintVersion())
                .build();
    }

    /**
     * Decodes current and legacy snapshots, defaulting only absent fields and strictly checking
     * present ones so malformed data cannot silently broaden tool or MCP permissions.
     */
    public static RunProfileSnapshot runProfileSnapshotFromJson(JsonValue value) {
        JsonObject object = requireObject(value, "runProfileSnapshot");
        try {
            List<ModelRef> candidates = new ArrayList<>();
            for (JsonValue item : requireArray(object.get("candidateModels"), "candidateModels").values()) {
                candidates.add(modelRefFromJson(item));
            }
            Set<String> allowedTools = stringSetFromJson(
                    requireArray(object.get("allowedTools"), "allowedTools"));
            Set<String> mcpServerIds = stringSetFromJson(
                    requireArray(object.get("mcpServerIds"), "mcpServerIds"));
            JsonValue toolScopeValue = object.get("toolScope");
            AccessScope toolScope = isAbsent(toolScopeValue)
                    ? AccessScope.fromLegacyAllowlist(allowedTools)
                    : accessScopeFromJson(toolScopeValue);
            JsonValue mcpScopeValue = object.get("mcpServerScope");
            AccessScope mcpServerScope = isAbsent(mcpScopeValue)
                    ? AccessScope.fromLegacyAllowlist(mcpServerIds)
                    : accessScopeFromJson(mcpScopeValue);
            JsonValue contextValue = object.get("contextPolicy");
            ContextPolicy contextPolicy = isAbsent(contextValue)
                    ? null
                    : contextPolicyFromJson(contextValue);
            JsonValue approvalValue = object.get("approvalConstraints");
            ApprovalConstraints approvalConstraints = isAbsent(approvalValue)
                    ? ApprovalConstraints.none()
                    : approvalConstraintsFromJson(approvalValue);
            Integer maxTurns = nullableInt(object, "maxTurns");
            if (maxTurns != null && maxTurns <= 0) {
                throw JaException.protocolError("maxTurns must be positive");
            }
            String fingerprintVersion = nullableString(object, "fingerprintVersion");
            if (fingerprintVersion == null) {
                fingerprintVersion = "v2";
            } else if (fingerprintVersion.isBlank()) {
                throw JaException.protocolError("fingerprintVersion cannot be blank");
            }
            return new RunProfileSnapshot(
                    requiredString(object, "profileId"),
                    requiredString(object, "version"),
                    requiredString(object, "fingerprint"),
                    sessionKeyFromJson(object.get("sessionKey")),
                    modelRefFromJson(object.get("defaultModel")),
                    candidates,
                    allowedTools,
                    mcpServerIds,
                    runBudgetFromJson(object.get("budget")),
                    toolExecutionPolicyFromJson(object.get("toolExecutionPolicy")),
                    loopGuardPolicyFromJson(object.get("loopGuardPolicy")),
                    promptCachePolicyFromJson(object.get("cachePolicy")),
                    parseEnum(ThinkingLevel.class, requiredString(object, "thinkingLevel"), "thinking level"),
                    subRunPolicyFromJson(object.get("subRunPolicy")),
                    nullableString(object, "outputContractId"),
                    nullableInt(object, "maxTokens"),
                    nullableDouble(object, "temperature"),
                    toolScope,
                    mcpServerScope,
                    contextPolicy,
                    approvalConstraints,
                    maxTurns,
                    fingerprintVersion);
        } catch (RuntimeException error) {
            throw protocolFailure("Invalid run profile snapshot", error);
        }
    }

    /** Encodes active turn attempt metadata. */
    public static JsonObject turnSnapshotToJson(TurnSnapshot turn) {
        Objects.requireNonNull(turn, "turn");
        return JsonObject.builder()
                .put("turnIndex", turn.turnIndex())
                .put("attemptId", nullable(turn.attemptId()))
                .put("model", turn.model() == null ? JsonNull.INSTANCE : modelRefToJson(turn.model()))
                .put("requestFingerprint", nullable(turn.requestFingerprint()))
                .put("visibleOutputEmitted", turn.visibleOutputEmitted())
                .put("overflowRecoveryAttempts", turn.overflowRecoveryAttempts())
                .put("executableTools", turn.executableTools() == null
                        ? JsonNull.INSTANCE
                        : stringArray(turn.executableTools()))
                .put("returnDirectRequested", turn.returnDirectRequested())
                .build();
    }

    /** Decodes and validates active turn attempt metadata. */
    public static TurnSnapshot turnSnapshotFromJson(JsonValue value) {
        JsonObject object = requireObject(value, "turnSnapshot");
        try {
            JsonValue model = object.get("model");
            JsonValue executableTools = object.get("executableTools");
            JsonValue returnDirect = object.get("returnDirectRequested");
            return new TurnSnapshot(
                    requiredInt(object, "turnIndex"),
                    nullableString(object, "attemptId"),
                    isAbsent(model) ? null : modelRefFromJson(model),
                    nullableString(object, "requestFingerprint"),
                    requiredBoolean(object, "visibleOutputEmitted"),
                    requiredInt(object, "overflowRecoveryAttempts"),
                    isAbsent(executableTools)
                            ? null
                            : stringSetFromJson(requireArray(executableTools, "executableTools")),
                    !isAbsent(returnDirect) && requiredBoolean(object, "returnDirectRequested"));
        } catch (JaException error) {
            throw error;
        } catch (RuntimeException error) {
            throw JaException.protocolError("Invalid turn snapshot", error);
        }
    }

    /** Encodes structured-output progress, including policy pinned for durable response recovery. */
    public static JsonObject outputProgressToJson(OutputProgress output) {
        Objects.requireNonNull(output, "output");
        return JsonObject.builder()
                .put("contractId", nullable(output.contractId()))
                .put("contractFingerprint", nullable(output.contractFingerprint()))
                .put("correctionAttempts", output.correctionAttempts())
                .put("effectiveStrategy", nullable(output.effectiveStrategy() == null
                        ? null
                        : output.effectiveStrategy().name()))
                .put("maxCorrectionAttempts", nullableInt(output.maxCorrectionAttempts()))
                .build();
    }

    /** Decodes structured-output progress while treating absent policy fields as legacy metadata. */
    public static OutputProgress outputProgressFromJson(JsonValue value) {
        JsonObject object = requireObject(value, "outputProgress");
        try {
            String effectiveStrategyName = nullableString(object, "effectiveStrategy");
            return new OutputProgress(
                    nullableString(object, "contractId"),
                    nullableString(object, "contractFingerprint"),
                    requiredInt(object, "correctionAttempts"),
                    effectiveStrategyName == null
                            ? null
                            : parseEnum(OutputStrategyMode.class, effectiveStrategyName, "output strategy mode"),
                    nullableInt(object, "maxCorrectionAttempts"));
        } catch (JaException error) {
            throw error;
        } catch (RuntimeException error) {
            throw JaException.protocolError("Invalid output progress", error);
        }
    }

    /** Encodes separated steering and follow-up queues with inline message payloads. */
    public static JsonObject pendingQueuesToJson(PendingQueues queues) {
        return pendingQueuesToJson(queues, null);
    }

    /** Encodes separated steering and follow-up queues, optionally externalizing attachments. */
    public static JsonObject pendingQueuesToJson(PendingQueues queues, AttachmentWriter writer) {
        Objects.requireNonNull(queues, "queues");
        List<JsonValue> steering = new ArrayList<>(queues.steering().size());
        for (UserMessage message : queues.steering()) {
            steering.add(MessageCodec.toJson(message, writer));
        }
        List<JsonValue> followUp = new ArrayList<>(queues.followUp().size());
        for (UserMessage message : queues.followUp()) {
            followUp.add(MessageCodec.toJson(message, writer));
        }
        return JsonObject.builder()
                .put("steering", JsonArray.of(steering))
                .put("followUp", JsonArray.of(followUp))
                .build();
    }

    /** Decodes separated steering and follow-up queues with inline message payloads. */
    public static PendingQueues pendingQueuesFromJson(JsonValue value) {
        return pendingQueuesFromJson(value, null);
    }

    /** Decodes separated steering and follow-up queues, resolving external attachments when supplied. */
    public static PendingQueues pendingQueuesFromJson(JsonValue value, AttachmentResolver resolver) {
        JsonObject object = requireObject(value, "pendingQueues");
        try {
            return new PendingQueues(
                    userMessagesFromJson(requireArray(object.get("steering"), "steering"), resolver),
                    userMessagesFromJson(requireArray(object.get("followUp"), "followUp"), resolver));
        } catch (JaException error) {
            throw error;
        } catch (RuntimeException error) {
            throw JaException.protocolError("Invalid pending queues", error);
        }
    }

    /** Encodes a single durable run checkpoint with inline queue payloads. */
    public static JsonObject runCheckpointToJson(RunCheckpoint checkpoint) {
        return runCheckpointToJson(checkpoint, null);
    }

    /** Encodes a single durable run checkpoint, optionally externalizing queued attachments. */
    public static JsonObject runCheckpointToJson(RunCheckpoint checkpoint, AttachmentWriter writer) {
        Objects.requireNonNull(checkpoint, "checkpoint");
        return JsonObject.builder()
                .put("key", runKeyToJson(checkpoint.key()))
                .put("revision", checkpoint.revision())
                .put("phase", checkpoint.phase().name())
                .put("turnIndex", checkpoint.turnIndex())
                .put("expectedTipEntryId", nullable(checkpoint.expectedTipEntryId()))
                .put("assistantEntryId", nullable(checkpoint.assistantEntryId()))
                .put("batchId", nullable(checkpoint.batchId()))
                .put("profile", runProfileSnapshotToJson(checkpoint.profile()))
                .put("turn", turnSnapshotToJson(checkpoint.turn()))
                .put("accounting", runAccountingToJson(checkpoint.accounting()))
                .put("output", outputProgressToJson(checkpoint.output()))
                .put("queues", pendingQueuesToJson(checkpoint.queues(), writer))
                .build();
    }

    /** Decodes a single durable run checkpoint with inline queue payloads. */
    public static RunCheckpoint runCheckpointFromJson(JsonValue value) {
        return runCheckpointFromJson(value, null);
    }

    /** Decodes a single durable run checkpoint, resolving external queue attachments when supplied. */
    public static RunCheckpoint runCheckpointFromJson(JsonValue value, AttachmentResolver resolver) {
        JsonObject object = requireObject(value, "runCheckpoint");
        try {
            return new RunCheckpoint(
                    runKeyFromJson(object.get("key")),
                    requiredLong(object, "revision"),
                    parseEnum(ExecutionPhase.class, requiredString(object, "phase"), "execution phase"),
                    requiredInt(object, "turnIndex"),
                    nullableString(object, "expectedTipEntryId"),
                    nullableString(object, "assistantEntryId"),
                    nullableString(object, "batchId"),
                    runProfileSnapshotFromJson(object.get("profile")),
                    turnSnapshotFromJson(object.get("turn")),
                    runAccountingFromJson(object.get("accounting")),
                    outputProgressFromJson(object.get("output")),
                    pendingQueuesFromJson(object.get("queues"), resolver));
        } catch (JaException error) {
            throw error;
        } catch (RuntimeException error) {
            throw JaException.protocolError("Invalid run checkpoint", error);
        }
    }

    /** Encodes a durable run lifecycle record. */
    public static JsonObject runToJson(StoredRun run) {
        Objects.requireNonNull(run, "run");
        return JsonObject.builder()
                .put("key", runKeyToJson(run.key()))
                .put("state", run.state().name())
                .put("phase", run.phase().name())
                .put("revision", run.revision())
                .put("fence", run.fence() == null ? JsonNull.INSTANCE : executionFenceToJson(run.fence()))
                .put("firstEntryId", nullable(run.firstEntryId()))
                .put("finalEntryId", nullable(run.finalEntryId()))
                .put("profile", runProfileSnapshotToJson(run.profile()))
                .put("accounting", runAccountingToJson(run.accounting()))
                .put("outputContractId", nullable(run.outputContractId()))
                .put("outputContractFingerprint", nullable(run.outputContractFingerprint()))
                .put("parentSessionId", nullable(run.parentSessionId()))
                .put("parentRunId", nullable(run.parentRunId()))
                .put("subrunDepth", run.subrunDepth())
                .put("errorCode", nullable(run.errorCode()))
                .put("errorMessage", nullable(run.errorMessage()))
                .put("terminalResultJson", run.terminalResultJson() == null
                        ? JsonNull.INSTANCE
                        : run.terminalResultJson())
                .put("createdAt", run.createdAt().toString())
                .put("updatedAt", run.updatedAt().toString())
                .put("completedAt", nullableInstant(run.completedAt()))
                .put("cancellation", run.cancellation() == null
                        ? JsonNull.INSTANCE
                        : cancellationIntentToJson(run.cancellation()))
                .build();
    }

    /** Decodes and validates a durable run lifecycle record. */
    public static StoredRun runFromJson(JsonValue value) {
        JsonObject object = requireObject(value, "storedRun");
        try {
            JsonValue fence = object.get("fence");
            JsonValue terminalResult = object.get("terminalResultJson");
            JsonValue cancellation = object.get("cancellation");
            return new StoredRun(
                    runKeyFromJson(object.get("key")),
                    parseEnum(RunState.class, requiredString(object, "state"), "run state"),
                    parseEnum(ExecutionPhase.class, requiredString(object, "phase"), "execution phase"),
                    requiredLong(object, "revision"),
                    isAbsent(fence) ? null : executionFenceFromJson(fence),
                    nullableString(object, "firstEntryId"),
                    nullableString(object, "finalEntryId"),
                    runProfileSnapshotFromJson(object.get("profile")),
                    runAccountingFromJson(object.get("accounting")),
                    nullableString(object, "outputContractId"),
                    nullableString(object, "outputContractFingerprint"),
                    nullableString(object, "parentSessionId"),
                    nullableString(object, "parentRunId"),
                    requiredInt(object, "subrunDepth"),
                    nullableString(object, "errorCode"),
                    nullableString(object, "errorMessage"),
                    isAbsent(terminalResult) ? null : requireObject(terminalResult, "terminalResultJson"),
                    Instant.parse(requiredString(object, "createdAt")),
                    Instant.parse(requiredString(object, "updatedAt")),
                    nullableInstant(object, "completedAt"),
                    isAbsent(cancellation) ? null : cancellationIntentFromJson(cancellation));
        } catch (JaException error) {
            throw error;
        } catch (RuntimeException error) {
            throw JaException.protocolError("Invalid stored run", error);
        }
    }

    /** Encodes a tool result including content blocks, optional details, and timing metadata. */
    public static JsonObject toolResultToJson(ToolResult result) {
        Objects.requireNonNull(result, "result");
        List<JsonValue> content = new ArrayList<>(result.content().size());
        for (ContentBlock block : result.content()) {
            content.add(contentBlockToJson(block));
        }
        return JsonObject.builder()
                .put("content", JsonArray.of(content))
                .put("details", result.details() == null ? JsonNull.INSTANCE : result.details())
                .put("isError", result.isError())
                .put("terminate", result.terminate())
                .put("duration", result.duration().toString())
                .build();
    }

    /** Decodes and validates a tool result. */
    public static ToolResult toolResultFromJson(JsonValue value) {
        JsonObject object = requireObject(value, "toolResult");
        try {
            List<ContentBlock> content = new ArrayList<>();
            for (JsonValue item : requireArray(object.get("content"), "content").values()) {
                content.add(contentBlockFromJson(item));
            }
            JsonValue details = object.get("details");
            return new ToolResult(
                    content,
                    isAbsent(details) ? null : details,
                    requiredBoolean(object, "isError"),
                    requiredBoolean(object, "terminate"),
                    Duration.parse(requiredString(object, "duration")));
        } catch (JaException error) {
            throw error;
        } catch (RuntimeException error) {
            throw JaException.protocolError("Invalid tool result", error);
        }
    }

    /** Encodes a durable tool intent ledger row. */
    public static JsonObject toolIntentToJson(ToolIntent intent) {
        Objects.requireNonNull(intent, "intent");
        return JsonObject.builder()
                .put("run", runKeyToJson(intent.run()))
                .put("batchId", intent.batchId())
                .put("callIndex", intent.callIndex())
                .put("toolCallId", intent.toolCallId())
                .put("toolName", intent.toolName())
                .put("arguments", intent.arguments())
                .put("toolFingerprint", intent.toolFingerprint())
                .put("replayPolicy", intent.replayPolicy().name())
                .put("executionKey", intent.executionKey())
                .put("state", intent.state().name())
                .put("attempt", intent.attempt())
                .put("generation", intent.generation())
                .put("result", intent.result() == null
                        ? JsonNull.INSTANCE
                        : MessageCodec.encodeIntentResultEnvelope(intent.result(), intent.projectedResult()))
                .put("resolutionActor", nullable(intent.resolutionActor()))
                .put("resolutionReason", nullable(intent.resolutionReason()))
                .put("updatedAt", intent.updatedAt().toString())
                .put("origin", toolOriginToJson(intent.origin()))
                .build();
    }

    /** Decodes and validates a durable tool intent ledger row, defaulting absent {@code origin} to local. */
    public static ToolIntent toolIntentFromJson(JsonValue value) {
        JsonObject object = requireObject(value, "toolIntent");
        try {
            JsonValue result = object.get("result");
            MessageCodec.DecodedIntentResult decodedResult = isAbsent(result)
                    ? null
                    : MessageCodec.decodeIntentResultEnvelope(requireObject(result, "result"));
            JsonValue originValue = object.get("origin");
            ToolOrigin origin = isAbsent(originValue) ? ToolOrigin.local() : toolOriginFromJson(originValue);
            return new ToolIntent(
                    runKeyFromJson(object.get("run")),
                    requiredString(object, "batchId"),
                    requiredInt(object, "callIndex"),
                    requiredString(object, "toolCallId"),
                    requiredString(object, "toolName"),
                    requireObject(object.get("arguments"), "arguments"),
                    requiredString(object, "toolFingerprint"),
                    parseEnum(ReplayPolicy.class, requiredString(object, "replayPolicy"), "replay policy"),
                    requiredString(object, "executionKey"),
                    parseEnum(ToolIntentState.class, requiredString(object, "state"), "tool intent state"),
                    requiredInt(object, "attempt"),
                    requiredLong(object, "generation"),
                    decodedResult == null ? null : decodedResult.result(),
                    nullableString(object, "resolutionActor"),
                    nullableString(object, "resolutionReason"),
                    Instant.parse(requiredString(object, "updatedAt")),
                    origin,
                    decodedResult == null ? null : decodedResult.projectedResult());
        } catch (JaException error) {
            throw error;
        } catch (RuntimeException error) {
            throw JaException.protocolError("Invalid tool intent", error);
        }
    }

    /** Encodes an operator outcome-resolution request. */
    public static JsonObject outcomeResolutionRequestToJson(OutcomeResolutionRequest request) {
        Objects.requireNonNull(request, "request");
        return JsonObject.builder()
                .put("run", runKeyToJson(request.run()))
                .put("batchId", request.batchId())
                .put("callIndex", request.callIndex())
                .put("expectedRevision", request.expectedRevision())
                .put("disposition", request.disposition().name())
                .put("actor", request.actor())
                .put("reason", request.reason())
                .put("operationKey", request.operationKey())
                .put("confirmedResult", request.confirmedResult() == null
                        ? JsonNull.INSTANCE
                        : toolResultToJson(request.confirmedResult()))
                .build();
    }

    /** Decodes and validates an operator outcome-resolution request. */
    public static OutcomeResolutionRequest outcomeResolutionRequestFromJson(JsonValue value) {
        JsonObject object = requireObject(value, "outcomeResolutionRequest");
        try {
            JsonValue confirmed = object.get("confirmedResult");
            return new OutcomeResolutionRequest(
                    runKeyFromJson(object.get("run")),
                    requiredString(object, "batchId"),
                    requiredInt(object, "callIndex"),
                    requiredLong(object, "expectedRevision"),
                    parseEnum(OutcomeDisposition.class, requiredString(object, "disposition"), "disposition"),
                    requiredString(object, "actor"),
                    requiredString(object, "reason"),
                    requiredString(object, "operationKey"),
                    isAbsent(confirmed) ? null : toolResultFromJson(confirmed));
        } catch (JaException error) {
            throw error;
        } catch (RuntimeException error) {
            throw JaException.protocolError("Invalid outcome resolution request", error);
        }
    }

    /** Encodes any sealed {@link SuspensionRequest} subtype with an explicit {@code kind} tag. */
    public static JsonObject suspensionRequestToJson(SuspensionRequest request) {
        Objects.requireNonNull(request, "request");
        if (request instanceof ApprovalRequest approval) {
            return JsonObject.builder()
                    .put("kind", SuspensionKind.APPROVAL.name())
                    .put("toolCallId", approval.toolCallId())
                    .put("toolName", approval.toolName())
                    .put("argumentSummary", approval.argumentSummary())
                    .put("reason", approval.reason())
                    .build();
        }
        if (request instanceof InputRequest input) {
            return JsonObject.builder()
                    .put("kind", SuspensionKind.USER_INPUT.name())
                    .put("title", input.title())
                    .put("description", input.description())
                    .put("schema", input.schema())
                    .build();
        }
        if (request instanceof ChildWaitRequest wait) {
            List<JsonValue> childRuns = new ArrayList<>(wait.childRuns().size());
            for (RunKey childRun : wait.childRuns()) {
                childRuns.add(runKeyToJson(childRun));
            }
            return JsonObject.builder()
                    .put("kind", SuspensionKind.CHILD_WAIT.name())
                    .put("childRuns", JsonArray.of(childRuns))
                    .put("requireAll", wait.requireAll())
                    .put("waitUntil", nullableInstant(wait.waitUntil()))
                    .build();
        }
        throw JaException.protocolError("Unsupported suspension request type: " + request.getClass().getName());
    }

    /** Decodes any sealed {@link SuspensionRequest} subtype. */
    public static SuspensionRequest suspensionRequestFromJson(JsonValue value) {
        JsonObject object = requireObject(value, "suspensionRequest");
        try {
            SuspensionKind kind = parseEnum(SuspensionKind.class, requiredString(object, "kind"), "suspension kind");
            return switch (kind) {
                case APPROVAL -> new ApprovalRequest(
                        requiredString(object, "toolCallId"),
                        requiredString(object, "toolName"),
                        requireObject(object.get("argumentSummary"), "argumentSummary"),
                        nullableString(object, "reason"));
                case USER_INPUT -> new InputRequest(
                        requiredString(object, "title"),
                        nullableString(object, "description"),
                        requireObject(object.get("schema"), "schema"));
                case CHILD_WAIT -> {
                    List<RunKey> childRuns = new ArrayList<>();
                    for (JsonValue item : requireArray(object.get("childRuns"), "childRuns").values()) {
                        childRuns.add(runKeyFromJson(item));
                    }
                    yield new ChildWaitRequest(
                            childRuns,
                            requiredBoolean(object, "requireAll"),
                            nullableInstant(object, "waitUntil"));
                }
                default -> throw JaException.protocolError("Unsupported suspension kind: " + kind);
            };
        } catch (JaException error) {
            throw error;
        } catch (RuntimeException error) {
            throw JaException.protocolError("Invalid suspension request", error);
        }
    }

    /** Encodes a child outcome summary carried inside {@link ChildWaitResult}. */
    public static JsonObject childOutcomeSummaryToJson(ChildOutcomeSummary summary) {
        Objects.requireNonNull(summary, "summary");
        return JsonObject.builder()
                .put("childKey", runKeyToJson(summary.childKey()))
                .put("state", summary.state().name())
                .put("summaryText", nullable(summary.summaryText()))
                .put("structuredValue", summary.structuredValue() == null
                        ? JsonNull.INSTANCE
                        : summary.structuredValue())
                .put("errorMessage", nullable(summary.errorMessage()))
                .build();
    }

    /** Decodes and validates a child outcome summary. */
    public static ChildOutcomeSummary childOutcomeSummaryFromJson(JsonValue value) {
        JsonObject object = requireObject(value, "childOutcomeSummary");
        try {
            JsonValue structured = object.get("structuredValue");
            return new ChildOutcomeSummary(
                    runKeyFromJson(object.get("childKey")),
                    parseEnum(RunState.class, requiredString(object, "state"), "child run state"),
                    nullableString(object, "summaryText"),
                    isAbsent(structured) ? null : requireObject(structured, "structuredValue"),
                    nullableString(object, "errorMessage"));
        } catch (JaException error) {
            throw error;
        } catch (RuntimeException error) {
            throw JaException.protocolError("Invalid child outcome summary", error);
        }
    }

    /** Encodes any sealed {@link SuspensionAnswer} subtype with an explicit {@code kind} tag. */
    public static JsonObject suspensionAnswerToJson(SuspensionAnswer answer) {
        Objects.requireNonNull(answer, "answer");
        if (answer instanceof ApprovalAnswer approval) {
            return JsonObject.builder()
                    .put("kind", SuspensionKind.APPROVAL.name())
                    .put("approved", approval.approved())
                    .put("reason", approval.reason())
                    .build();
        }
        if (answer instanceof InputSubmission input) {
            return JsonObject.builder()
                    .put("kind", SuspensionKind.USER_INPUT.name())
                    .put("values", input.values())
                    .build();
        }
        if (answer instanceof ChildWaitResult waitResult) {
            List<JsonValue> outcomes = new ArrayList<>(waitResult.outcomes().size());
            for (ChildOutcomeSummary outcome : waitResult.outcomes()) {
                outcomes.add(childOutcomeSummaryToJson(outcome));
            }
            return JsonObject.builder()
                    .put("kind", SuspensionKind.CHILD_WAIT.name())
                    .put("outcomes", JsonArray.of(outcomes))
                    .put("timedOut", waitResult.timedOut())
                    .build();
        }
        throw JaException.protocolError("Unsupported suspension answer type: " + answer.getClass().getName());
    }

    /** Decodes any sealed {@link SuspensionAnswer} subtype. */
    public static SuspensionAnswer suspensionAnswerFromJson(JsonValue value) {
        JsonObject object = requireObject(value, "suspensionAnswer");
        try {
            SuspensionKind kind = parseEnum(SuspensionKind.class, requiredString(object, "kind"), "suspension kind");
            return switch (kind) {
                case APPROVAL -> new ApprovalAnswer(
                        requiredBoolean(object, "approved"),
                        nullableString(object, "reason"));
                case USER_INPUT -> new InputSubmission(
                        requireObject(object.get("values"), "values"));
                case CHILD_WAIT -> {
                    List<ChildOutcomeSummary> outcomes = new ArrayList<>();
                    for (JsonValue item : requireArray(object.get("outcomes"), "outcomes").values()) {
                        outcomes.add(childOutcomeSummaryFromJson(item));
                    }
                    yield new ChildWaitResult(outcomes, requiredBoolean(object, "timedOut"));
                }
                default -> throw JaException.protocolError("Unsupported suspension kind: " + kind);
            };
        } catch (JaException error) {
            throw error;
        } catch (RuntimeException error) {
            throw JaException.protocolError("Invalid suspension answer", error);
        }
    }

    /** Encodes a single suspension item. */
    public static JsonObject suspensionItemToJson(SuspensionItem item) {
        Objects.requireNonNull(item, "item");
        return JsonObject.builder()
                .put("itemId", item.itemId())
                .put("ordinal", item.ordinal())
                .put("intentId", nullable(item.intentId()))
                .put("request", suspensionRequestToJson(item.request()))
                .put("expiresAt", nullableInstant(item.expiresAt()))
                .put("state", item.state().name())
                .put("answer", item.answer() == null ? JsonNull.INSTANCE : suspensionAnswerToJson(item.answer()))
                .put("actor", nullable(item.actor()))
                .put("operationKey", nullable(item.operationKey()))
                .put("decidedAt", nullableInstant(item.decidedAt()))
                .build();
    }

    /** Decodes and validates a single suspension item. */
    public static SuspensionItem suspensionItemFromJson(JsonValue value) {
        JsonObject object = requireObject(value, "suspensionItem");
        try {
            JsonValue answer = object.get("answer");
            return new SuspensionItem(
                    requiredString(object, "itemId"),
                    requiredInt(object, "ordinal"),
                    nullableString(object, "intentId"),
                    suspensionRequestFromJson(object.get("request")),
                    nullableInstant(object, "expiresAt"),
                    parseEnum(ItemState.class, requiredString(object, "state"), "item state"),
                    isAbsent(answer) ? null : suspensionAnswerFromJson(answer),
                    nullableString(object, "actor"),
                    nullableString(object, "operationKey"),
                    nullableInstant(object, "decidedAt"));
        } catch (JaException error) {
            throw error;
        } catch (RuntimeException error) {
            throw JaException.protocolError("Invalid suspension item", error);
        }
    }

    /** Encodes a durable suspension batch. */
    public static JsonObject suspensionBatchToJson(SuspensionBatch batch) {
        Objects.requireNonNull(batch, "batch");
        List<JsonValue> items = new ArrayList<>(batch.items().size());
        for (SuspensionItem item : batch.items()) {
            items.add(suspensionItemToJson(item));
        }
        return JsonObject.builder()
                .put("batchId", batch.batchId())
                .put("run", runKeyToJson(batch.run()))
                .put("revision", batch.revision())
                .put("state", batch.state().name())
                .put("items", JsonArray.of(items))
                .put("createdAt", batch.createdAt().toString())
                .put("readyAt", nullableInstant(batch.readyAt()))
                .build();
    }

    /** Decodes and validates a durable suspension batch. */
    public static SuspensionBatch suspensionBatchFromJson(JsonValue value) {
        JsonObject object = requireObject(value, "suspensionBatch");
        try {
            List<SuspensionItem> items = new ArrayList<>();
            for (JsonValue item : requireArray(object.get("items"), "items").values()) {
                items.add(suspensionItemFromJson(item));
            }
            return new SuspensionBatch(
                    requiredString(object, "batchId"),
                    runKeyFromJson(object.get("run")),
                    requiredLong(object, "revision"),
                    parseEnum(SuspensionState.class, requiredString(object, "state"), "suspension state"),
                    items,
                    Instant.parse(requiredString(object, "createdAt")),
                    nullableInstant(object, "readyAt"));
        } catch (JaException error) {
            throw error;
        } catch (RuntimeException error) {
            throw JaException.protocolError("Invalid suspension batch", error);
        }
    }

    /** Encodes a persisted milestone journal event. */
    public static JsonObject journalEventToJson(JournalEvent event) {
        Objects.requireNonNull(event, "event");
        return JsonObject.builder()
                .put("run", runKeyToJson(event.run()))
                .put("cursor", event.cursor())
                .put("eventType", event.eventType())
                .put("entryId", nullable(event.entryId()))
                .put("payload", event.payload())
                .put("createdAt", event.createdAt().toString())
                .build();
    }

    /** Decodes and validates a persisted milestone journal event. */
    public static JournalEvent journalEventFromJson(JsonValue value) {
        JsonObject object = requireObject(value, "journalEvent");
        try {
            return new JournalEvent(
                    runKeyFromJson(object.get("run")),
                    requiredLong(object, "cursor"),
                    requiredString(object, "eventType"),
                    nullableString(object, "entryId"),
                    requireObject(object.get("payload"), "payload"),
                    Instant.parse(requiredString(object, "createdAt")));
        } catch (JaException error) {
            throw error;
        } catch (RuntimeException error) {
            throw JaException.protocolError("Invalid journal event", error);
        }
    }

    /** Encodes an unassigned journal event draft. */
    public static JsonObject journalEventDraftToJson(JournalEventDraft draft) {
        Objects.requireNonNull(draft, "draft");
        return JsonObject.builder()
                .put("eventType", draft.eventType())
                .put("entryId", nullable(draft.entryId()))
                .put("payload", draft.payload())
                .build();
    }

    /** Decodes and validates an unassigned journal event draft. */
    public static JournalEventDraft journalEventDraftFromJson(JsonValue value) {
        JsonObject object = requireObject(value, "journalEventDraft");
        try {
            return new JournalEventDraft(
                    requiredString(object, "eventType"),
                    nullableString(object, "entryId"),
                    requireObject(object.get("payload"), "payload"));
        } catch (JaException error) {
            throw error;
        } catch (RuntimeException error) {
            throw JaException.protocolError("Invalid journal event draft", error);
        }
    }

    /** Encodes provider compatibility settings including arbitrary JSON-compatible extra body params. */
    private static JsonObject compatibilityToJson(CompatibilityProfile compatibility) {
        Objects.requireNonNull(compatibility, "compatibility");
        JsonObject.Builder headers = JsonObject.builder();
        compatibility.extraHeaders().forEach(headers::put);
        JsonObject.Builder body = JsonObject.builder();
        compatibility.extraBodyParams().forEach((key, val) -> body.put(key, toJsonValue(val)));
        return JsonObject.builder()
                .put("useDeveloperRole", compatibility.useDeveloperRole())
                .put("supportsStreamUsage", compatibility.supportsStreamUsage())
                .put("supportsReasoningEffort", compatibility.supportsReasoningEffort())
                .put("reasoningContentField", nullable(compatibility.reasoningContentField()))
                .put("extraHeaders", headers.build())
                .put("extraBodyParams", body.build())
                .build();
    }

    /** Decodes provider compatibility settings. */
    private static CompatibilityProfile compatibilityFromJson(JsonValue value) {
        JsonObject object = requireObject(value, "compatibility");
        Map<String, String> headers = new LinkedHashMap<>();
        requireObject(object.get("extraHeaders"), "extraHeaders")
                .fields()
                .forEach((key, item) -> headers.put(key, requiredStringValue(item, "extraHeader value")));
        Map<String, Object> body = new LinkedHashMap<>();
        requireObject(object.get("extraBodyParams"), "extraBodyParams")
                .fields()
                .forEach((key, item) -> body.put(key, item == null ? null : item.toJava()));
        return new CompatibilityProfile(
                requiredBoolean(object, "useDeveloperRole"),
                requiredBoolean(object, "supportsStreamUsage"),
                requiredBoolean(object, "supportsReasoningEffort"),
                nullableString(object, "reasoningContentField"),
                headers,
                body);
    }

    /** Encodes model capability flags, modalities, MIME allowlist, and attachment limits. */
    private static JsonObject capabilitiesToJson(ModelCapabilities capabilities) {
        Objects.requireNonNull(capabilities, "capabilities");
        List<JsonValue> modalities = new ArrayList<>(capabilities.inputModalities().size());
        for (MediaModality modality : capabilities.inputModalities()) {
            modalities.add(new JsonString(modality.name()));
        }
        return JsonObject.builder()
                .put("tools", capabilities.tools())
                .put("nativeJsonSchema", capabilities.nativeJsonSchema())
                .put("nativeJsonSchemaWithTools", capabilities.nativeJsonSchemaWithTools())
                .put("namedToolChoice", capabilities.namedToolChoice())
                .put("inputModalities", JsonArray.of(modalities))
                .put("allowedMimeTypes", stringArray(capabilities.allowedMimeTypes()))
                .put("attachmentLimits", attachmentLimitsToJson(capabilities.attachmentLimits()))
                .build();
    }

    /** Decodes model capabilities. */
    private static ModelCapabilities capabilitiesFromJson(JsonValue value) {
        JsonObject object = requireObject(value, "capabilities");
        Set<MediaModality> modalities = new LinkedHashSet<>();
        for (JsonValue item : requireArray(object.get("inputModalities"), "inputModalities").values()) {
            modalities.add(parseEnum(
                    MediaModality.class, requiredStringValue(item, "modality"), "modality"));
        }
        return new ModelCapabilities(
                requiredBoolean(object, "tools"),
                requiredBoolean(object, "nativeJsonSchema"),
                requiredBoolean(object, "nativeJsonSchemaWithTools"),
                requiredBoolean(object, "namedToolChoice"),
                modalities,
                stringSetFromJson(requireArray(object.get("allowedMimeTypes"), "allowedMimeTypes")),
                attachmentLimitsFromJson(object.get("attachmentLimits")));
    }

    /** Encodes attachment count and byte caps. */
    private static JsonObject attachmentLimitsToJson(AttachmentLimits limits) {
        Objects.requireNonNull(limits, "limits");
        return JsonObject.builder()
                .put("maxFileBytes", limits.maxFileBytes())
                .put("maxRequestBytes", limits.maxRequestBytes())
                .put("maxAttachmentsPerMessage", limits.maxAttachmentsPerMessage())
                .put("maxAttachmentsPerRequest", limits.maxAttachmentsPerRequest())
                .put("allowedMimeTypes", stringArray(limits.allowedMimeTypes()))
                .build();
    }

    /** Decodes attachment count and byte caps. */
    private static AttachmentLimits attachmentLimitsFromJson(JsonValue value) {
        JsonObject object = requireObject(value, "attachmentLimits");
        return new AttachmentLimits(
                requiredLong(object, "maxFileBytes"),
                requiredLong(object, "maxRequestBytes"),
                requiredInt(object, "maxAttachmentsPerMessage"),
                requiredInt(object, "maxAttachmentsPerRequest"),
                stringSetFromJson(requireArray(object.get("allowedMimeTypes"), "allowedMimeTypes")));
    }

    /** Encodes one content block using the canonical provider-neutral vocabulary. */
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
            JsonObject.Builder callObject = JsonObject.builder()
                    .put("type", "tool-call")
                    .put("id", call.id())
                    .put("name", call.name())
                    .put("arguments", call.arguments())
                    .put("argumentsError", nullable(call.argumentsError()));
            if (call.thoughtSignature() != null) {
                callObject.put("thoughtSignature", call.thoughtSignature());
            }
            return callObject.build();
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
            case "tool-call" -> new ToolCall(
                    requiredString(object, "id"),
                    requiredString(object, "name"),
                    requireObject(object.get("arguments"), "arguments"),
                    nullableString(object, "argumentsError"),
                    nullableString(object, "thoughtSignature"));
            default -> throw JaException.protocolError("Unknown stored content block type: " + type);
        };
    }

    /** Decodes pending queue entries while verifying every element is a {@link UserMessage}. */
    private static List<UserMessage> userMessagesFromJson(
            JsonArray array, AttachmentResolver resolver) {
        List<UserMessage> messages = new ArrayList<>(array.values().size());
        for (JsonValue value : array.values()) {
            Message message = MessageCodec.fromJson(value, resolver);
            if (!(message instanceof UserMessage user)) {
                throw JaException.protocolError("Pending queue must contain only user messages");
            }
            messages.add(user);
        }
        return messages;
    }

    /** Converts a JSON-compatible Java object graph (used by {@code extraBodyParams}) into {@link JsonValue}. */
    private static JsonValue toJsonValue(Object value) {
        if (value == null) {
            return JsonNull.INSTANCE;
        }
        if (value instanceof JsonValue jsonValue) {
            return jsonValue;
        }
        if (value instanceof String string) {
            return new JsonString(string);
        }
        if (value instanceof Boolean bool) {
            return JsonBoolean.of(bool);
        }
        if (value instanceof BigDecimal decimal) {
            return new JsonNumber(decimal);
        }
        if (value instanceof Integer || value instanceof Long || value instanceof Short || value instanceof Byte) {
            return new JsonNumber(((Number) value).longValue());
        }
        if (value instanceof Number number) {
            return new JsonNumber(new BigDecimal(number.toString()));
        }
        if (value instanceof Map<?, ?> map) {
            JsonObject.Builder builder = JsonObject.builder();
            map.forEach((key, item) -> builder.put(String.valueOf(key), toJsonValue(item)));
            return builder.build();
        }
        if (value instanceof Collection<?> collection) {
            List<JsonValue> items = new ArrayList<>(collection.size());
            for (Object item : collection) {
                items.add(toJsonValue(item));
            }
            return JsonArray.of(items);
        }
        throw JaException.protocolError(
                "Unsupported extraBodyParams value type: " + value.getClass().getName());
    }

    /** Encodes a string collection into a deterministic JSON array. */
    private static JsonArray stringArray(Collection<String> values) {
        List<JsonValue> items = new ArrayList<>(values.size());
        for (String value : values) {
            items.add(new JsonString(value));
        }
        return JsonArray.of(items);
    }

    /** Decodes a JSON array of strings into an insertion-ordered set. */
    private static Set<String> stringSetFromJson(JsonArray array) {
        Set<String> result = new LinkedHashSet<>();
        for (JsonValue item : array.values()) {
            result.add(requiredStringValue(item, "string element"));
        }
        return result;
    }

    /** Parses an enum constant and translates invalid names into protocol errors. */
    private static <E extends Enum<E>> E parseEnum(Class<E> type, String value, String label) {
        try {
            return Enum.valueOf(type, value);
        } catch (IllegalArgumentException error) {
            throw JaException.protocolError("Unknown " + label + ": " + value, error);
        }
    }

    /** Returns whether a JSON field value is absent or explicitly null. */
    private static boolean isAbsent(JsonValue value) {
        return value == null || value instanceof JsonNull;
    }

    /** Converts a nullable string to JSON string or explicit JSON null. */
    private static JsonValue nullable(String value) {
        return value == null ? JsonNull.INSTANCE : new JsonString(value);
    }

    /** Converts a nullable integer to JSON number or explicit JSON null. */
    private static JsonValue nullableInt(Integer value) {
        return value == null ? JsonNull.INSTANCE : new JsonNumber(value.longValue());
    }

    /** Converts a nullable finite double to JSON number or explicit JSON null. */
    private static JsonValue nullableDouble(Double value) {
        return value == null ? JsonNull.INSTANCE : new JsonNumber(BigDecimal.valueOf(value));
    }

    /** Converts a nullable long to JSON number or explicit JSON null. */
    private static JsonValue nullableLong(Long value) {
        return value == null ? JsonNull.INSTANCE : new JsonNumber(value);
    }

    /** Converts a nullable instant to ISO-8601 string or explicit JSON null. */
    private static JsonValue nullableInstant(Instant value) {
        return value == null ? JsonNull.INSTANCE : new JsonString(value.toString());
    }

    /** Converts a nullable duration to ISO-8601 string or explicit JSON null. */
    private static JsonValue nullableDuration(Duration value) {
        return value == null ? JsonNull.INSTANCE : new JsonString(value.toString());
    }

    /** Reads a required string field. */
    private static String requiredString(JsonObject object, String name) {
        return requiredStringValue(object.get(name), name);
    }

    /** Reads a required string value. */
    private static String requiredStringValue(JsonValue value, String name) {
        if (!(value instanceof JsonString string)) {
            throw JaException.protocolError("Expected string field: " + name);
        }
        return string.value();
    }

    /** Reads a nullable string field rejecting unexpected JSON types. */
    private static String nullableString(JsonObject object, String name) {
        JsonValue value = object.get(name);
        if (isAbsent(value)) {
            return null;
        }
        return requiredStringValue(value, name);
    }

    /** Reads a nullable instant field. */
    private static Instant nullableInstant(JsonObject object, String name) {
        String value = nullableString(object, name);
        return value == null ? null : Instant.parse(value);
    }

    /** Reads a nullable duration field. */
    private static Duration nullableDuration(JsonObject object, String name) {
        String value = nullableString(object, name);
        return value == null ? null : Duration.parse(value);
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

    /** Reads a nullable exact long field. */
    private static Long nullableLong(JsonObject object, String name) {
        JsonValue value = object.get(name);
        return isAbsent(value) ? null : requiredLong(object, name);
    }

    /** Reads an exact int field. */
    private static int requiredInt(JsonObject object, String name) {
        long value = requiredLong(object, name);
        if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
            throw JaException.protocolError("Numeric field is out of int range: " + name);
        }
        return (int) value;
    }

    /** Reads a nullable exact int field. */
    private static Integer nullableInt(JsonObject object, String name) {
        JsonValue value = object.get(name);
        return isAbsent(value) ? null : requiredInt(object, name);
    }

    /** Reads a required finite double field for context policy thresholds and utilization. */
    private static double requiredDouble(JsonObject object, String name) {
        JsonValue value = object.get(name);
        if (!(value instanceof JsonNumber number)) {
            throw JaException.protocolError("Expected numeric field: " + name);
        }
        double parsed = number.value().doubleValue();
        if (!Double.isFinite(parsed)) {
            throw JaException.protocolError("Numeric field must be finite: " + name);
        }
        return parsed;
    }

    /** Reads a nullable finite double field rejecting unexpected JSON types or non-finite values. */
    private static Double nullableDouble(JsonObject object, String name) {
        JsonValue value = object.get(name);
        if (isAbsent(value)) {
            return null;
        }
        if (!(value instanceof JsonNumber number)) {
            throw JaException.protocolError("Expected numeric field: " + name);
        }
        double parsed = number.value().doubleValue();
        if (!Double.isFinite(parsed)) {
            throw JaException.protocolError("Numeric field must be finite: " + name);
        }
        return parsed;
    }

    /** Reads a required boolean field. */
    private static boolean requiredBoolean(JsonObject object, String name) {
        JsonValue value = object.get(name);
        if (!(value instanceof JsonBoolean bool)) {
            throw JaException.protocolError("Expected boolean field: " + name);
        }
        return bool.value();
    }

    /** Preserves protocol errors and translates domain validation failures at the persistence boundary. */
    private static JaException protocolFailure(String message, RuntimeException error) {
        if (error instanceof JaException jaException
                && jaException.errorCode() == JaErrorCode.PROTOCOL_ERROR) {
            return jaException;
        }
        return JaException.protocolError(message, error);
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
