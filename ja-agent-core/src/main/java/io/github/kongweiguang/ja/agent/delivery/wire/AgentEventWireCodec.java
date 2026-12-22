/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.delivery.wire;

import io.github.kongweiguang.ja.agent.context.CompactionOutcome;
import io.github.kongweiguang.ja.agent.context.ContextUsage;
import io.github.kongweiguang.ja.agent.delivery.DeliveryMode;
import io.github.kongweiguang.ja.agent.delivery.WireFrame;
import io.github.kongweiguang.ja.agent.event.AgentEvent;
import io.github.kongweiguang.ja.agent.governance.MoneyAmount;
import io.github.kongweiguang.ja.agent.governance.RunAccounting;
import io.github.kongweiguang.ja.agent.governance.RunBudget;
import io.github.kongweiguang.ja.agent.profile.RunProfileSnapshot;
import io.github.kongweiguang.ja.agent.profile.RuntimeDescription;
import io.github.kongweiguang.ja.agent.run.AgentResult;
import io.github.kongweiguang.ja.agent.run.ExecutionFence;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.store.JournalEvent;
import io.github.kongweiguang.ja.agent.store.StoredRun;
import io.github.kongweiguang.ja.agent.suspension.ApprovalAnswer;
import io.github.kongweiguang.ja.agent.suspension.ApprovalRequest;
import io.github.kongweiguang.ja.agent.suspension.ChildOutcomeSummary;
import io.github.kongweiguang.ja.agent.suspension.ChildWaitRequest;
import io.github.kongweiguang.ja.agent.suspension.ChildWaitResult;
import io.github.kongweiguang.ja.agent.suspension.InputRequest;
import io.github.kongweiguang.ja.agent.suspension.InputSubmission;
import io.github.kongweiguang.ja.agent.suspension.SuspensionAnswer;
import io.github.kongweiguang.ja.agent.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.agent.suspension.SuspensionItem;
import io.github.kongweiguang.ja.agent.suspension.SuspensionRequest;
import io.github.kongweiguang.ja.agent.tool.ToolResult;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.error.SensitiveDataSanitizer;
import io.github.kongweiguang.ja.ai.json.JsonArray;
import io.github.kongweiguang.ja.ai.json.JsonBoolean;
import io.github.kongweiguang.ja.ai.json.JsonCodec;
import io.github.kongweiguang.ja.ai.json.JsonNull;
import io.github.kongweiguang.ja.ai.json.JsonNumber;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.json.JsonString;
import io.github.kongweiguang.ja.ai.json.JsonValue;
import io.github.kongweiguang.ja.ai.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.model.ContentBlock;
import io.github.kongweiguang.ja.ai.model.DocumentContent;
import io.github.kongweiguang.ja.ai.model.ImageContent;
import io.github.kongweiguang.ja.ai.model.Message;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.SystemMessage;
import io.github.kongweiguang.ja.ai.model.TextContent;
import io.github.kongweiguang.ja.ai.model.ThinkingContent;
import io.github.kongweiguang.ja.ai.model.ToolCall;
import io.github.kongweiguang.ja.ai.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.model.Usage;
import io.github.kongweiguang.ja.ai.model.UserMessage;
import io.github.kongweiguang.ja.ai.stream.AssistantMessageEvent;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Framework-neutral JSON and {@link WireFrame} encoder shared by every streaming starter.
 *
 * <p>Built purely on the {@link JsonCodec} port and {@link SensitiveDataSanitizer} so Jackson,
 * Spring, and Solon types never enter {@code ja-agent-core}. All free-form error text, nested
 * JSON payloads, and credential-bearing keys are recursively redacted before serialization, and
 * binary attachment bodies are omitted in favor of safe metadata.
 *
 * @author kongweiguang
 */
public final class AgentEventWireCodec {
    private static final String REDACTED = "[redacted]";
    private static final String HEARTBEAT_EVENT = "heartbeat";
    private static final String GAP_EVENT = "stream.gap";
    private static final String EMPTY_JSON_OBJECT = "{}";
    private static final int MAX_ERROR_MESSAGE_CHARS = 1_024;

    private final JsonCodec jsonCodec;

    /**
     * Creates a wire codec delegating final JSON serialization to {@code jsonCodec}.
     *
     * @param jsonCodec non-null infrastructure JSON codec port
     */
    public AgentEventWireCodec(JsonCodec jsonCodec) {
        this.jsonCodec = Objects.requireNonNull(jsonCodec, "jsonCodec");
    }

    /**
     * Encodes one live {@link AgentEvent} together with dual-channel cursor fields, defaulting
     * {@code deliveryMode} to {@link DeliveryMode#LIVE}.
     */
    public String encodeEvent(
            AgentEvent event, long journalCursor, long streamEpoch, long liveSequence) {
        return encodeEvent(event, journalCursor, streamEpoch, liveSequence, DeliveryMode.LIVE);
    }

    /**
     * Encodes one live or replayed {@link AgentEvent} together with dual-channel cursor fields and
     * an explicit {@link DeliveryMode}.
     *
     * @param event non-null domain event
     * @param journalCursor latest committed durable journal cursor observed
     * @param streamEpoch active live-channel epoch identifier
     * @param liveSequence live event sequence within {@code streamEpoch}
     * @param deliveryMode non-null origin mode ({@code REPLAY} or {@code LIVE})
     * @return redacted JSON string
     */
    public String encodeEvent(
            AgentEvent event,
            long journalCursor,
            long streamEpoch,
            long liveSequence,
            DeliveryMode deliveryMode) {
        Objects.requireNonNull(event, "event");
        Objects.requireNonNull(deliveryMode, "deliveryMode");
        String eventType = AgentEvent.eventType(event);
        JsonObject.Builder builder = JsonObject.builder()
                .put("event", eventType)
                .put("id", formatFrameId(journalCursor, streamEpoch, liveSequence))
                .put("deliveryMode", deliveryMode.name())
                .put("journalCursor", journalCursor)
                .put("streamEpoch", streamEpoch)
                .put("liveSequence", liveSequence)
                .put("runKey", runKeyToJson(event.runKey()))
                .put("milestone", event.isMilestone())
                .put("payload", encodeEventPayload(event));
        return jsonCodec.toJson(builder.build());
    }

    /** Encodes one persisted {@link JournalEvent} milestone with its redacted payload. */
    public String encodeJournalEvent(JournalEvent event) {
        return encodeJournalEvent(event, 0L, DeliveryMode.REPLAY);
    }

    /** Encodes one persisted {@link JournalEvent} milestone tagged with {@code streamEpoch}. */
    public String encodeJournalEvent(JournalEvent event, long streamEpoch) {
        return encodeJournalEvent(event, streamEpoch, DeliveryMode.REPLAY);
    }

    /** Encodes one persisted {@link JournalEvent} milestone tagged with epoch and delivery mode. */
    public String encodeJournalEvent(
            JournalEvent event, long streamEpoch, DeliveryMode deliveryMode) {
        Objects.requireNonNull(event, "event");
        Objects.requireNonNull(deliveryMode, "deliveryMode");
        JsonObject.Builder builder = JsonObject.builder()
                .put("event", event.eventType())
                .put("id", formatFrameId(event.cursor(), streamEpoch, 0L))
                .put("deliveryMode", deliveryMode.name())
                .put("journalCursor", event.cursor())
                .put("streamEpoch", streamEpoch)
                .put("liveSequence", 0L)
                .put("runKey", runKeyToJson(event.run()))
                .put("milestone", true)
                .put("createdAt", event.createdAt().toString())
                .put("payload", sanitizeObject(event.payload()));
        putOptionalString(builder, "entryId", event.entryId());
        return jsonCodec.toJson(builder.build());
    }

    /** Encodes an authoritative {@link StoredRun} snapshot with credentials and errors redacted. */
    public String encodeStoredRun(StoredRun run) {
        Objects.requireNonNull(run, "run");
        JsonObject.Builder builder = JsonObject.builder()
                .put("runKey", runKeyToJson(run.key()))
                .put("state", run.state().name())
                .put("phase", run.phase().name())
                .put("revision", run.revision())
                .put("fence", run.fence() == null ? JsonNull.INSTANCE : fenceToJson(run.fence()))
                .put("profile", profileSnapshotToJson(run.profile()))
                .put("accounting", accountingToJson(run.accounting()))
                .put("subrunDepth", run.subrunDepth())
                .put("createdAt", run.createdAt().toString())
                .put("updatedAt", run.updatedAt().toString());
        putOptionalString(builder, "firstEntryId", run.firstEntryId());
        putOptionalString(builder, "finalEntryId", run.finalEntryId());
        putOptionalString(builder, "outputContractId", run.outputContractId());
        putOptionalString(builder, "outputContractFingerprint", run.outputContractFingerprint());
        putOptionalString(builder, "parentSessionId", run.parentSessionId());
        putOptionalString(builder, "parentRunId", run.parentRunId());
        putOptionalString(builder, "errorCode", run.errorCode());
        putOptionalSanitizedString(builder, "errorMessage", run.errorMessage());
        builder.put(
                "terminalResultJson",
                run.terminalResultJson() == null
                        ? JsonNull.INSTANCE
                        : sanitizeObject(run.terminalResultJson()));
        putOptionalInstant(builder, "completedAt", run.completedAt());
        return jsonCodec.toJson(builder.build());
    }

    /** Encodes a unified {@link SuspensionBatch} with recursive argument/answer redaction. */
    public String encodeSuspensionBatch(SuspensionBatch batch) {
        Objects.requireNonNull(batch, "batch");
        return jsonCodec.toJson(suspensionBatchToJson(batch));
    }

    /** Encodes a redacted read-only {@link RuntimeDescription} diagnostic snapshot. */
    public String encodeRuntimeDescription(RuntimeDescription description) {
        Objects.requireNonNull(description, "description");
        List<JsonValue> profiles = new ArrayList<>(description.profiles().size());
        for (RuntimeDescription.ProfileSummary summary : description.profiles()) {
            profiles.add(JsonObject.builder()
                    .put("id", summary.id())
                    .put("displayName", summary.displayName())
                    .put("defaultProvider", summary.defaultProvider())
                    .put("defaultModel", summary.defaultModel())
                    .put("candidateModels", stringListToJson(summary.candidateModels()))
                    .put("allowedTools", stringListToJson(summary.allowedTools()))
                    .put("mcpServerIds", stringListToJson(summary.mcpServerIds()))
                    .put("hasOutputContract", summary.hasOutputContract())
                    .build());
        }
        List<JsonValue> tools = new ArrayList<>(description.tools().size());
        for (RuntimeDescription.ToolSummary tool : description.tools()) {
            tools.add(JsonObject.builder()
                    .put("name", tool.name())
                    .put("description", sanitizeText(tool.description()))
                    .put("source", tool.source())
                    .put("approvalRequired", tool.approvalRequired())
                    .put("readOnly", tool.readOnly())
                    .build());
        }
        List<JsonValue> extensions = new ArrayList<>(description.extensions().size());
        for (RuntimeDescription.ExtensionSummary extension : description.extensions()) {
            extensions.add(JsonObject.builder()
                    .put("id", extension.id())
                    .put("kind", extension.kind())
                    .put("version", extension.version())
                    .put("ownership", extension.ownership())
                    .put("active", extension.active())
                    .build());
        }
        JsonObject.Builder modelCaps = JsonObject.builder();
        description.modelCapabilities().forEach(
                (key, value) -> modelCaps.put(key, sanitizeText(value)));
        JsonObject root = JsonObject.builder()
                .put("instanceId", description.instanceId())
                .put("version", description.version())
                .put("profiles", JsonArray.of(profiles))
                .put("tools", JsonArray.of(tools))
                .put("extensions", JsonArray.of(extensions))
                .put("storeCapabilities", stringListToJson(description.storeCapabilities()))
                .put("modelCapabilities", modelCaps.build())
                .put("activeSessions", description.activeSessions())
                .put("activeRuns", description.activeRuns())
                .build();
        return jsonCodec.toJson(root);
    }

    /** Encodes a {@code stream.gap} payload instructing clients to reconcile with journal state. */
    public String encodeGap(
            RunKey runKey, long expectedJournalCursor, long highWatermark, String reason) {
        Objects.requireNonNull(runKey, "runKey");
        JsonObject root = JsonObject.builder()
                .put("runKey", runKeyToJson(runKey))
                .put("expectedJournalCursor", expectedJournalCursor)
                .put("highWatermark", highWatermark)
                .put("reason", sanitizeDiagnostic(reason == null ? "gap_detected" : reason))
                .build();
        return jsonCodec.toJson(root);
    }

    /** Encodes a redacted structured API or stream error response. */
    public String encodeError(String code, String message, Integer httpStatus) {
        JsonObject.Builder builder = JsonObject.builder()
                .put("code", code == null ? "ERROR" : code)
                .put("message", sanitizeDiagnostic(message == null ? "" : message));
        putOptionalInt(builder, "httpStatus", httpStatus);
        return jsonCodec.toJson(builder.build());
    }

    /**
     * Recursively redacts credential-bearing keys and embedded secret patterns in a JSON object.
     *
     * <p>Reuses {@link SensitiveDataSanitizer#isSensitiveKeyName(String)} so wire frames share the
     * exact same classification rule as HTTP diagnostics and error messages.
     *
     * @param raw source JSON object, or {@code null}
     * @return immutable redacted copy (empty when {@code raw} is {@code null})
     */
    public JsonObject sanitizeObject(JsonObject raw) {
        return sanitizeJsonObject(raw);
    }

    /**
     * Encodes a durable {@code tool.execution_end} milestone payload with redacted content and
     * details so journal commits and live SSE frames share the exact same schema.
     *
     * @param toolCallId provider-assigned tool call identifier
     * @param toolName resolved tool name
     * @param executionKey stable idempotency key for deduplication
     * @param result settled tool result
     * @return immutable redacted milestone payload JSON
     */
    public static JsonObject encodeToolExecutionEndPayload(
            String toolCallId, String toolName, String executionKey, ToolResult result) {
        Objects.requireNonNull(toolCallId, "toolCallId");
        Objects.requireNonNull(toolName, "toolName");
        Objects.requireNonNull(executionKey, "executionKey");
        Objects.requireNonNull(result, "result");
        return JsonObject.builder()
                .put("toolCallId", toolCallId)
                .put("toolName", toolName)
                .put("executionKey", executionKey)
                .put("result", toolResultToJson(result))
                .build();
    }

    /** Recursively redacts credential-bearing keys and omits opaque provider replay signatures. */
    private static JsonObject sanitizeJsonObject(JsonObject raw) {
        if (raw == null) {
            return JsonObject.empty();
        }
        JsonObject.Builder builder = JsonObject.builder();
        for (Map.Entry<String, JsonValue> entry : raw.fields().entrySet()) {
            String key = entry.getKey();
            if (isExcludedReplaySignatureKey(key)) {
                continue;
            }
            if (SensitiveDataSanitizer.isSensitiveKeyName(key)) {
                builder.put(key, REDACTED);
            } else {
                builder.put(key, sanitizeValue(entry.getValue()));
            }
        }
        return builder.build();
    }

    /** Identifies opaque provider replay-signature fields excluded from user-facing wire payloads. */
    private static boolean isExcludedReplaySignatureKey(String key) {
        if (key == null) {
            return false;
        }
        StringBuilder compact = new StringBuilder(key.length());
        for (int i = 0; i < key.length(); i++) {
            char c = Character.toLowerCase(key.charAt(i));
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
                compact.append(c);
            }
        }
        String normalized = compact.toString();
        return "thoughtsignature".equals(normalized) || "thinkingsignature".equals(normalized);
    }

    /** Builds a live {@link WireFrame} carrying a dual-cursor identifier for one {@link AgentEvent}. */
    public WireFrame eventFrame(
            AgentEvent event, long journalCursor, long streamEpoch, long liveSequence) {
        return eventFrame(event, journalCursor, streamEpoch, liveSequence, DeliveryMode.LIVE);
    }

    /** Builds a {@link WireFrame} tagged with an explicit {@link DeliveryMode}. */
    public WireFrame eventFrame(
            AgentEvent event,
            long journalCursor,
            long streamEpoch,
            long liveSequence,
            DeliveryMode deliveryMode) {
        Objects.requireNonNull(event, "event");
        Objects.requireNonNull(deliveryMode, "deliveryMode");
        return WireFrame.of(
                formatFrameId(journalCursor, streamEpoch, liveSequence),
                AgentEvent.eventType(event),
                encodeEvent(event, journalCursor, streamEpoch, liveSequence, deliveryMode));
    }

    /** Builds a {@link WireFrame} for one replayed {@link JournalEvent}. */
    public WireFrame journalFrame(JournalEvent event) {
        return journalFrame(event, 0L, DeliveryMode.REPLAY);
    }

    /** Builds a {@link WireFrame} for one replayed {@link JournalEvent} carrying {@code streamEpoch}. */
    public WireFrame journalFrame(JournalEvent event, long streamEpoch) {
        return journalFrame(event, streamEpoch, DeliveryMode.REPLAY);
    }

    /** Builds a {@link WireFrame} for one {@link JournalEvent} tagged with epoch and delivery mode. */
    public WireFrame journalFrame(
            JournalEvent event, long streamEpoch, DeliveryMode deliveryMode) {
        Objects.requireNonNull(event, "event");
        Objects.requireNonNull(deliveryMode, "deliveryMode");
        return WireFrame.of(
                formatFrameId(event.cursor(), streamEpoch, 0L),
                event.eventType(),
                encodeJournalEvent(event, streamEpoch, deliveryMode));
    }

    /** Builds an empty keep-alive heartbeat frame. */
    public WireFrame heartbeatFrame() {
        return WireFrame.of(HEARTBEAT_EVENT, EMPTY_JSON_OBJECT);
    }

    /** Builds a {@code stream.gap} frame signaling missed events or cursor discontinuity. */
    public WireFrame gapFrame(
            RunKey runKey, long expectedJournalCursor, long highWatermark, String reason) {
        return WireFrame.of(
                GAP_EVENT, encodeGap(runKey, expectedJournalCursor, highWatermark, reason));
    }

    /** Formats the stable three-part dual-cursor event identifier. */
    static String formatFrameId(long journalCursor, long streamEpoch, long liveSequence) {
        return journalCursor + ":" + streamEpoch + ":" + liveSequence;
    }

    /** Encodes the type-specific payload across every permitted {@link AgentEvent} variant. */
    private JsonObject encodeEventPayload(AgentEvent event) {
        return switch (event) {
            case AgentEvent.RunStarted e -> {
                JsonObject.Builder b = JsonObject.builder();
                putOptionalString(b, "profileId", e.profileId());
                yield b.build();
            }
            case AgentEvent.TurnStarted e -> JsonObject.builder()
                    .put("turnIndex", e.turnIndex())
                    .put("model", modelRefToJson(e.model()))
                    .build();
            case AgentEvent.ModelCallStarted e -> JsonObject.builder()
                    .put("turnIndex", e.turnIndex())
                    .put("attemptId", e.attemptId())
                    .put("model", modelRefToJson(e.model()))
                    .put("purpose", e.purpose())
                    .build();
            case AgentEvent.ModelCallEnded e -> {
                JsonObject.Builder b = JsonObject.builder()
                        .put("turnIndex", e.turnIndex())
                        .put("attemptId", e.attemptId())
                        .put("model", modelRefToJson(e.model()))
                        .put("purpose", e.purpose())
                        .put("usage", e.usage() == null ? JsonNull.INSTANCE : usageToJson(e.usage()))
                        .put("durationMs", e.duration().toMillis());
                putOptionalString(b, "stopReason", e.stopReason());
                b.put("error", e.error() == null ? JsonNull.INSTANCE : exceptionToJson(e.error()));
                yield b.build();
            }
            case AgentEvent.MessageStart e -> JsonObject.builder()
                    .put("attemptId", e.attemptId())
                    .put("message", messageToJson(e.message()))
                    .build();
            case AgentEvent.MessageDelta e -> JsonObject.builder()
                    .put("attemptId", e.attemptId())
                    .put("delta", assistantDeltaToJson(e.delta()))
                    .build();
            case AgentEvent.MessageEnd e -> JsonObject.builder()
                    .put("attemptId", e.attemptId())
                    .put("message", messageToJson(e.message()))
                    .build();
            case AgentEvent.DraftReset e -> JsonObject.builder()
                    .put("oldAttemptId", e.oldAttemptId())
                    .put("newAttemptId", e.newAttemptId())
                    .put("reason", sanitizeDiagnostic(e.reason()))
                    .build();
            case AgentEvent.ToolExecutionStart e -> JsonObject.builder()
                    .put("toolCallId", e.toolCallId())
                    .put("toolName", e.toolName())
                    .put("executionKey", e.executionKey())
                    .put("attempt", e.attempt())
                    .put("arguments", sanitizeObject(e.arguments()))
                    .build();
            case AgentEvent.ToolExecutionUpdate e -> JsonObject.builder()
                    .put("toolCallId", e.toolCallId())
                    .put("toolName", e.toolName())
                    .put("partial", toolResultToJson(e.partial()))
                    .build();
            case AgentEvent.ToolExecutionEnd e -> encodeToolExecutionEndPayload(
                    e.toolCallId(), e.toolName(), e.executionKey(), e.result());
            case AgentEvent.ToolOutcomeUnknown e -> JsonObject.builder()
                    .put("batchId", e.batchId())
                    .put("callIndex", e.callIndex())
                    .put("toolCallId", e.toolCallId())
                    .put("toolName", e.toolName())
                    .put("executionKey", e.executionKey())
                    .put("reason", sanitizeDiagnostic(e.reason()))
                    .build();
            case AgentEvent.ToolOutcomeResolved e -> JsonObject.builder()
                    .put("batchId", e.batchId())
                    .put("callIndex", e.callIndex())
                    .put("toolCallId", e.toolCallId())
                    .put("disposition", e.disposition().name())
                    .put("actor", e.actor())
                    .put("reason", sanitizeDiagnostic(e.reason()))
                    .build();
            case AgentEvent.ContextUsageUpdated e -> JsonObject.builder()
                    .put("usage", contextUsageToJson(e.usage()))
                    .build();
            case AgentEvent.ContextCompactionStarted e -> JsonObject.builder()
                    .put("trigger", e.trigger().name())
                    .put("tokensBefore", e.tokensBefore())
                    .build();
            case AgentEvent.ContextCompactionEnded e -> JsonObject.builder()
                    .put("trigger", e.trigger().name())
                    .put("outcome", compactionOutcomeToJson(e.outcome()))
                    .build();
            case AgentEvent.SuspensionOpened e -> JsonObject.builder()
                    .put("batch", suspensionBatchToJson(e.batch()))
                    .build();
            case AgentEvent.SuspensionItemResolved e -> JsonObject.builder()
                    .put("batchId", e.batchId())
                    .put("item", suspensionItemToJson(e.item()))
                    .put("batchRevision", e.batchRevision())
                    .build();
            case AgentEvent.RunSuspended e -> JsonObject.builder()
                    .put("batchId", e.batchId())
                    .put("turnIndex", e.turnIndex())
                    .build();
            case AgentEvent.RunResumed e -> JsonObject.builder()
                    .put("reason", sanitizeDiagnostic(e.reason()))
                    .put("turnIndex", e.turnIndex())
                    .build();
            case AgentEvent.RunOutcomeUnknown e -> JsonObject.builder()
                    .put("batchId", e.batchId())
                    .put("state", "OUTCOME_UNKNOWN")
                    .put("toolCallIds", stringListToJson(e.toolCallIds()))
                    .build();
            case AgentEvent.BudgetUpdated e -> JsonObject.builder()
                    .put("accounting", accountingToJson(e.accounting()))
                    .put("budget", budgetToJson(e.budget()))
                    .build();
            case AgentEvent.LoopGuardTriggered e -> JsonObject.builder()
                    .put("turnIndex", e.turnIndex())
                    .put("action", e.action())
                    .put("reason", sanitizeDiagnostic(e.reason()))
                    .build();
            case AgentEvent.OutputCorrectionRequested e -> {
                JsonObject.Builder b = JsonObject.builder()
                        .put("turnIndex", e.turnIndex())
                        .put("attempt", e.attempt())
                        .put("maxAttempts", e.maxAttempts())
                        .put("reason", sanitizeDiagnostic(e.reason()));
                putOptionalString(b, "contractId", e.contractId());
                yield b.build();
            }
            case AgentEvent.SubRunEnded e -> {
                JsonObject.Builder b = JsonObject.builder()
                        .put("childRunKey", runKeyToJson(e.childRunKey()))
                        .put("terminalState", e.terminalState().name());
                putOptionalString(b, "errorCode", e.errorCode());
                yield b.build();
            }
            case AgentEvent.TurnEnd e -> {
                List<JsonValue> results = new ArrayList<>(e.toolResults().size());
                for (ToolResultMessage toolResult : e.toolResults()) {
                    results.add(messageToJson(toolResult));
                }
                yield JsonObject.builder()
                        .put("turnIndex", e.turnIndex())
                        .put("assistantMessage", messageToJson(e.assistantMessage()))
                        .put("toolResults", JsonArray.of(results))
                        .build();
            }
            case AgentEvent.RunCompleted e -> JsonObject.builder()
                    .put("result", agentResultToJson(e.result()))
                    .build();
            case AgentEvent.RunFailed e -> JsonObject.builder()
                    .put("terminalState", e.terminalState().name())
                    .put("error", exceptionToJson(e.error()))
                    .build();
            default -> throw new IllegalStateException(
                    "Unsupported AgentEvent type: " + event.getClass().getName());
        };
    }

    /** Encodes a streaming {@link AssistantMessageEvent} delta without duplicating full snapshots. */
    private JsonObject assistantDeltaToJson(AssistantMessageEvent delta) {
        return switch (delta) {
            case AssistantMessageEvent.Start ignored -> JsonObject.builder()
                    .put("kind", "start")
                    .build();
            case AssistantMessageEvent.TextStart e -> JsonObject.builder()
                    .put("kind", "text_start")
                    .put("contentIndex", e.contentIndex())
                    .build();
            case AssistantMessageEvent.TextDelta e -> JsonObject.builder()
                    .put("kind", "text_delta")
                    .put("contentIndex", e.contentIndex())
                    .put("delta", sanitizeText(e.delta()))
                    .build();
            case AssistantMessageEvent.TextEnd e -> JsonObject.builder()
                    .put("kind", "text_end")
                    .put("contentIndex", e.contentIndex())
                    .put("content", sanitizeText(e.content()))
                    .build();
            case AssistantMessageEvent.ThinkingStart e -> JsonObject.builder()
                    .put("kind", "thinking_start")
                    .put("contentIndex", e.contentIndex())
                    .build();
            case AssistantMessageEvent.ThinkingDelta e -> JsonObject.builder()
                    .put("kind", "thinking_delta")
                    .put("contentIndex", e.contentIndex())
                    .put("delta", sanitizeText(e.delta()))
                    .build();
            case AssistantMessageEvent.ThinkingEnd e -> JsonObject.builder()
                    .put("kind", "thinking_end")
                    .put("contentIndex", e.contentIndex())
                    .put("content", sanitizeText(e.content()))
                    .build();
            case AssistantMessageEvent.ToolCallStart e -> JsonObject.builder()
                    .put("kind", "tool_call_start")
                    .put("contentIndex", e.contentIndex())
                    .put("toolCallId", e.toolCallId())
                    .put("toolName", e.toolName())
                    .build();
            case AssistantMessageEvent.ToolCallDelta e -> JsonObject.builder()
                    .put("kind", "tool_call_delta")
                    .put("contentIndex", e.contentIndex())
                    .put("delta", sanitizeText(e.delta()))
                    .build();
            case AssistantMessageEvent.ToolCallEnd e -> JsonObject.builder()
                    .put("kind", "tool_call_end")
                    .put("contentIndex", e.contentIndex())
                    .put("toolCall", contentBlockToJson(e.toolCall()))
                    .build();
            case AssistantMessageEvent.Done e -> JsonObject.builder()
                    .put("kind", "done")
                    .put("reason", e.reason().name())
                    .put("message", messageToJson(e.message()))
                    .build();
            case AssistantMessageEvent.Error e -> JsonObject.builder()
                    .put("kind", "error")
                    .put("reason", e.reason().name())
                    .put("message", messageToJson(e.errorMessage()))
                    .put("error", exceptionToJson(e.cause()))
                    .build();
            default -> throw new IllegalStateException(
                    "Unsupported AssistantMessageEvent type: " + delta.getClass().getName());
        };
    }

    /** Encodes a domain {@link Message} across all four permitted message roles. */
    private JsonObject messageToJson(Message message) {
        return switch (message) {
            case SystemMessage m -> {
                JsonObject.Builder sections = JsonObject.builder();
                for (Map.Entry<String, String> entry : m.sections().entrySet()) {
                    putOptionalSanitizedString(sections, entry.getKey(), entry.getValue());
                }
                yield JsonObject.builder()
                        .put("role", "system")
                        .put("content", sanitizeText(m.content()))
                        .put("sections", sections.build())
                        .put("timestamp", m.timestamp().toString())
                        .build();
            }
            case UserMessage m -> JsonObject.builder()
                    .put("role", "user")
                    .put("content", contentBlocksToJson(m.content()))
                    .put("timestamp", m.timestamp().toString())
                    .build();
            case AssistantMessage m -> {
                JsonObject.Builder b = JsonObject.builder()
                        .put("role", "assistant")
                        .put("content", contentBlocksToJson(m.content()))
                        .put("api", m.api())
                        .put("provider", m.provider())
                        .put("model", m.model())
                        .put("usage", usageToJson(m.usage()))
                        .put("stopReason", m.stopReason().name())
                        .put("timestamp", m.timestamp().toString())
                        .put("durationMs", m.duration().toMillis());
                putOptionalString(b, "responseId", m.responseId());
                putOptionalSanitizedString(b, "errorMessage", m.errorMessage());
                yield b.build();
            }
            case ToolResultMessage m -> JsonObject.builder()
                    .put("role", "tool_result")
                    .put("toolCallId", m.toolCallId())
                    .put("toolName", m.toolName())
                    .put("content", contentBlocksToJson(m.content()))
                    .put("isError", m.isError())
                    .put("timestamp", m.timestamp().toString())
                    .put("durationMs", m.duration().toMillis())
                    .build();
            default -> throw new IllegalStateException(
                    "Unsupported Message type: " + message.getClass().getName());
        };
    }

    /** Encodes ordered content blocks while redacting binary attachment bodies and tool secrets. */
    private static JsonArray contentBlocksToJson(List<ContentBlock> blocks) {
        List<JsonValue> values = new ArrayList<>(blocks.size());
        for (ContentBlock block : blocks) {
            values.add(contentBlockToJson(block));
        }
        return JsonArray.of(values);
    }

    /** Encodes one {@link ContentBlock} safely for wire delivery. */
    private static JsonObject contentBlockToJson(ContentBlock block) {
        return switch (block) {
            case TextContent t -> {
                JsonObject.Builder b = JsonObject.builder()
                        .put("type", "text")
                        .put("text", sanitizeText(t.text()));
                putOptionalString(b, "textSignature", t.textSignature());
                yield b.build();
            }
            case ThinkingContent t -> JsonObject.builder()
                    .put("type", "thinking")
                    .put("thinking", sanitizeText(t.thinking()))
                    .put("redacted", t.redacted())
                    // AI-02: omit opaque thinkingSignature from user-facing SSE payloads.
                    .build();
            case ToolCall tc -> {
                JsonObject.Builder b = JsonObject.builder()
                        .put("type", "tool_call")
                        .put("id", tc.id())
                        .put("name", tc.name())
                        .put("arguments", sanitizeJsonObject(tc.arguments()));
                putOptionalSanitizedString(b, "argumentsError", tc.argumentsError());
                // AI-02: omit opaque thoughtSignature from user-facing SSE payloads.
                yield b.build();
            }
            case ImageContent image -> JsonObject.builder()
                    .put("type", "image")
                    .put("modality", image.modality().name())
                    .put("mimeType", image.mimeType())
                    .put("dataRedacted", true)
                    .build();
            case DocumentContent doc -> JsonObject.builder()
                    .put("type", "document")
                    .put("modality", doc.modality().name())
                    .put("mimeType", doc.mimeType())
                    .put("fileName", doc.fileName())
                    .put("dataRedacted", true)
                    .build();
            default -> throw new IllegalStateException(
                    "Unsupported ContentBlock type: " + block.getClass().getName());
        };
    }

    /** Encodes a {@link ToolResult} with recursively redacted details and content. */
    private static JsonObject toolResultToJson(ToolResult result) {
        return JsonObject.builder()
                .put("content", contentBlocksToJson(result.content()))
                .put("details", result.details() == null ? JsonNull.INSTANCE : sanitizeValue(result.details()))
                .put("isError", result.isError())
                .put("terminate", result.terminate())
                .put("durationMs", result.duration().toMillis())
                .build();
    }

    /** Encodes a {@link SuspensionBatch} and every item in ordinal order. */
    private JsonObject suspensionBatchToJson(SuspensionBatch batch) {
        List<JsonValue> items = new ArrayList<>(batch.items().size());
        for (SuspensionItem item : batch.items()) {
            items.add(suspensionItemToJson(item));
        }
        JsonObject.Builder builder = JsonObject.builder()
                .put("batchId", batch.batchId())
                .put("runKey", runKeyToJson(batch.run()))
                .put("revision", batch.revision())
                .put("state", batch.state().name())
                .put("items", JsonArray.of(items))
                .put("createdAt", batch.createdAt().toString());
        putOptionalInstant(builder, "readyAt", batch.readyAt());
        return builder.build();
    }

    /** Encodes one {@link SuspensionItem} with redacted request and answer payloads. */
    private JsonObject suspensionItemToJson(SuspensionItem item) {
        JsonObject.Builder builder = JsonObject.builder()
                .put("itemId", item.itemId())
                .put("ordinal", item.ordinal())
                .put("kind", item.kind().name())
                .put("state", item.state().name())
                .put("request", suspensionRequestToJson(item.request()))
                .put("answer", item.answer() == null ? JsonNull.INSTANCE : suspensionAnswerToJson(item.answer()));
        putOptionalString(builder, "intentId", item.intentId());
        putOptionalInstant(builder, "expiresAt", item.expiresAt());
        putOptionalString(builder, "actor", item.actor());
        putOptionalString(builder, "operationKey", item.operationKey());
        putOptionalInstant(builder, "decidedAt", item.decidedAt());
        return builder.build();
    }

    /** Encodes a typed {@link SuspensionRequest} payload. */
    private JsonObject suspensionRequestToJson(SuspensionRequest request) {
        return switch (request) {
            case ApprovalRequest r -> JsonObject.builder()
                    .put("kind", r.kind().name())
                    .put("toolCallId", r.toolCallId())
                    .put("toolName", r.toolName())
                    .put("argumentSummary", sanitizeObject(r.argumentSummary()))
                    .put("reason", sanitizeDiagnostic(r.reason()))
                    .build();
            case InputRequest r -> JsonObject.builder()
                    .put("kind", r.kind().name())
                    .put("title", r.title())
                    .put("description", sanitizeText(r.description()))
                    .put("schema", r.schema())
                    .build();
            case ChildWaitRequest r -> {
                List<JsonValue> children = new ArrayList<>(r.childRuns().size());
                for (RunKey child : r.childRuns()) {
                    children.add(runKeyToJson(child));
                }
                JsonObject.Builder b = JsonObject.builder()
                        .put("kind", r.kind().name())
                        .put("childRuns", JsonArray.of(children))
                        .put("requireAll", r.requireAll());
                putOptionalInstant(b, "waitUntil", r.waitUntil());
                yield b.build();
            }
            default -> throw new IllegalStateException(
                    "Unsupported SuspensionRequest type: " + request.getClass().getName());
        };
    }

    /** Encodes a typed {@link SuspensionAnswer} payload. */
    private JsonObject suspensionAnswerToJson(SuspensionAnswer answer) {
        return switch (answer) {
            case ApprovalAnswer a -> JsonObject.builder()
                    .put("kind", a.kind().name())
                    .put("approved", a.approved())
                    .put("reason", sanitizeDiagnostic(a.reason()))
                    .build();
            case InputSubmission a -> JsonObject.builder()
                    .put("kind", a.kind().name())
                    .put("values", sanitizeObject(a.values()))
                    .build();
            case ChildWaitResult a -> {
                List<JsonValue> outcomes = new ArrayList<>(a.outcomes().size());
                for (ChildOutcomeSummary outcome : a.outcomes()) {
                    JsonObject.Builder ob = JsonObject.builder()
                            .put("childKey", runKeyToJson(outcome.childKey()))
                            .put("state", outcome.state().name());
                    putOptionalSanitizedString(ob, "summaryText", outcome.summaryText());
                    ob.put(
                            "structuredValue",
                            outcome.structuredValue() == null
                                    ? JsonNull.INSTANCE
                                    : sanitizeObject(outcome.structuredValue()));
                    putOptionalSanitizedString(ob, "errorMessage", outcome.errorMessage());
                    outcomes.add(ob.build());
                }
                yield JsonObject.builder()
                        .put("kind", a.kind().name())
                        .put("outcomes", JsonArray.of(outcomes))
                        .put("timedOut", a.timedOut())
                        .build();
            }
            default -> throw new IllegalStateException(
                    "Unsupported SuspensionAnswer type: " + answer.getClass().getName());
        };
    }

    /** Encodes a {@link RunKey} identity tuple. */
    private JsonObject runKeyToJson(RunKey runKey) {
        return JsonObject.builder()
                .put("tenantId", runKey.tenantId())
                .put("userId", runKey.userId())
                .put("sessionId", runKey.sessionId())
                .put("runId", runKey.runId())
                .build();
    }

    /** Encodes an {@link ExecutionFence} lease descriptor. */
    private JsonObject fenceToJson(ExecutionFence fence) {
        return JsonObject.builder()
                .put("ownerId", fence.ownerId())
                .put("generation", fence.generation())
                .put("leaseUntil", fence.leaseUntil().toString())
                .build();
    }

    /** Encodes a redacted {@link RunProfileSnapshot} summary without secrets. */
    private JsonObject profileSnapshotToJson(RunProfileSnapshot profile) {
        List<JsonValue> candidates = new ArrayList<>(profile.candidateModels().size());
        for (ModelRef candidate : profile.candidateModels()) {
            candidates.add(modelRefToJson(candidate));
        }
        JsonObject.Builder builder = JsonObject.builder()
                .put("profileId", profile.profileId())
                .put("version", profile.version())
                .put("fingerprint", profile.fingerprint())
                .put("defaultModel", modelRefToJson(profile.defaultModel()))
                .put("candidateModels", JsonArray.of(candidates))
                .put("allowedTools", stringListToJson(profile.allowedTools()))
                .put("mcpServerIds", stringListToJson(profile.mcpServerIds()))
                .put("budget", budgetToJson(profile.budget()))
                .put("thinkingLevel", profile.thinkingLevel().name());
        putOptionalString(builder, "outputContractId", profile.outputContractId());
        return builder.build();
    }

    /** Encodes a {@link ModelRef} keeping credential lookup keys out of raw secret exposure. */
    private JsonObject modelRefToJson(ModelRef model) {
        return JsonObject.builder()
                .put("provider", model.provider())
                .put("model", model.model())
                .put("api", model.api())
                .build();
    }

    /** Encodes token usage counters. */
    private JsonObject usageToJson(Usage usage) {
        return JsonObject.builder()
                .put("inputTokens", usage.inputTokens())
                .put("outputTokens", usage.outputTokens())
                .put("cacheReadTokens", usage.cacheReadTokens())
                .put("cacheWriteTokens", usage.cacheWriteTokens())
                .put("reasoningTokens", usage.reasoningTokens())
                .put("totalTokens", usage.totalTokens())
                .build();
    }

    /** Encodes cumulative {@link RunAccounting} state. */
    private JsonObject accountingToJson(RunAccounting accounting) {
        return JsonObject.builder()
                .put("modelCalls", accounting.modelCalls())
                .put("toolCalls", accounting.toolCalls())
                .put("consumedUsage", usageToJson(accounting.consumedUsage()))
                .put("reservedUsage", usageToJson(accounting.reservedUsage()))
                .put("unknownUsagePresent", accounting.unknownUsagePresent())
                .put("turnCount", accounting.turnCount())
                .put("activeDurationMs", accounting.activeDuration().toMillis())
                .put(
                        "estimatedCost",
                        accounting.estimatedCost() == null
                                ? JsonNull.INSTANCE
                                : moneyToJson(accounting.estimatedCost()))
                .build();
    }

    /** Encodes active {@link RunBudget} caps. */
    private JsonObject budgetToJson(RunBudget budget) {
        JsonObject.Builder builder = JsonObject.builder();
        putOptionalInt(builder, "maxModelCalls", budget.maxModelCalls());
        putOptionalInt(builder, "maxToolCalls", budget.maxToolCalls());
        putOptionalLong(builder, "maxInputTokens", budget.maxInputTokens());
        putOptionalLong(builder, "maxOutputTokens", budget.maxOutputTokens());
        putOptionalLong(builder, "maxTotalTokens", budget.maxTotalTokens());
        putOptionalDurationMs(builder, "maxActiveDurationMs", budget.maxActiveDuration());
        putOptionalInstant(builder, "deadline", budget.deadline());
        builder.put(
                "maxCost",
                budget.maxCost() == null ? JsonNull.INSTANCE : moneyToJson(budget.maxCost()));
        return builder.build();
    }

    /** Encodes a {@link MoneyAmount} with exact decimal formatting. */
    private JsonObject moneyToJson(MoneyAmount amount) {
        return JsonObject.builder()
                .put("amount", amount.amount().toPlainString())
                .put("currency", amount.currency())
                .build();
    }

    /** Encodes a {@link ContextUsage} snapshot. */
    private JsonObject contextUsageToJson(ContextUsage usage) {
        JsonObject.Builder builder = JsonObject.builder()
                .put("systemTokens", usage.systemTokens())
                .put("toolSchemaTokens", usage.toolSchemaTokens())
                .put("responseSchemaTokens", usage.responseSchemaTokens())
                .put("conversationTokens", usage.conversationTokens())
                .put("toolObservationTokens", usage.toolObservationTokens())
                .put("attachmentTokens", usage.attachmentTokens())
                .put("estimatedInputTokens", usage.estimatedInputTokens())
                .put("effectiveInputTokens", usage.effectiveInputTokens())
                .put("inputLimitTokens", usage.inputLimitTokens())
                .put("triggerTokens", usage.triggerTokens())
                .put("targetTokens", usage.targetTokens())
                .put("contextWindowTokens", usage.contextWindowTokens())
                .put("outputReserveTokens", usage.outputReserveTokens())
                .put("source", usage.source().name())
                .put("compactionCount", usage.compactionCount());
        putOptionalString(builder, "latestCompactionEntryId", usage.latestCompactionEntryId());
        return builder.build();
    }

    /** Encodes a {@link CompactionOutcome} including summary token spend on skipped attempts. */
    private JsonObject compactionOutcomeToJson(CompactionOutcome outcome) {
        JsonObject.Builder builder = JsonObject.builder()
                .put("status", outcome.status().name())
                .put("summaryUsage", usageToJson(outcome.summaryUsage()))
                .put("durationMs", outcome.duration().toMillis());
        if (outcome.payload() != null) {
            builder.put("payload", sanitizeObject(outcome.payload().toJson()));
        } else {
            builder.putNull("payload");
        }
        putOptionalSanitizedString(builder, "reason", outcome.reason());
        return builder.build();
    }

    /** Encodes a terminal {@link AgentResult} with sanitized value and failure metadata. */
    private JsonObject agentResultToJson(AgentResult<?> result) {
        JsonObject.Builder builder = JsonObject.builder()
                .put("runKey", runKeyToJson(result.runKey()))
                .put("state", result.state().name())
                .put(
                        "finalMessage",
                        result.finalMessage() == null
                                ? JsonNull.INSTANCE
                                : messageToJson(result.finalMessage()))
                .put("value", encodeDynamicValue(result.value()))
                .put("usage", usageToJson(result.usage()))
                .put("accounting", accountingToJson(result.accounting()))
                .put("turnCount", result.turnCount())
                .put("activeDurationMs", result.activeDuration().toMillis())
                .put(
                        "failure",
                        result.failure() == null ? JsonNull.INSTANCE : exceptionToJson(result.failure()));
        putOptionalSanitizedString(builder, "terminationReason", result.terminationReason());
        return builder.build();
    }

    /** Encodes an arbitrary typed result value safely through {@link JsonCodec} and redaction. */
    private JsonValue encodeDynamicValue(Object value) {
        if (value == null) {
            return JsonNull.INSTANCE;
        }
        if (value instanceof JsonValue jsonValue) {
            return sanitizeValue(jsonValue);
        }
        if (value instanceof String text) {
            return new JsonString(sanitizeText(text));
        }
        if (value instanceof Boolean bool) {
            return JsonBoolean.of(bool);
        }
        if (value instanceof BigDecimal decimal) {
            return JsonNumber.of(decimal);
        }
        if (value instanceof Integer || value instanceof Long || value instanceof Short || value instanceof Byte) {
            return new JsonNumber(((Number) value).longValue());
        }
        if (value instanceof Double || value instanceof Float) {
            double numeric = ((Number) value).doubleValue();
            return Double.isFinite(numeric) ? new JsonNumber(numeric) : JsonNull.INSTANCE;
        }
        try {
            JsonValue parsed = jsonCodec.parse(jsonCodec.serialize(value));
            return sanitizeValue(parsed);
        } catch (RuntimeException ignored) {
            return new JsonString(sanitizeDiagnostic(String.valueOf(value)));
        }
    }

    /** Encodes a {@link JaException} with redacted message and retry hints. */
    private JsonObject exceptionToJson(JaException error) {
        JsonObject.Builder builder = JsonObject.builder()
                .put("code", error.code())
                .put("errorCode", error.errorCode().name())
                .put("retryable", error.retryable())
                .put("message", sanitizeDiagnostic(error.getMessage()));
        putOptionalInt(builder, "httpStatus", error.httpStatus());
        putOptionalDurationMs(builder, "retryAfterMs", error.retryAfter());
        return builder.build();
    }

    /** Recursively sanitizes any {@link JsonValue} subtype. */
    private static JsonValue sanitizeValue(JsonValue value) {
        if (value == null || value instanceof JsonNull) {
            return JsonNull.INSTANCE;
        }
        return switch (value) {
            case JsonObject obj -> sanitizeJsonObject(obj);
            case JsonArray arr -> {
                List<JsonValue> copy = new ArrayList<>(arr.size());
                for (JsonValue element : arr.values()) {
                    copy.add(sanitizeValue(element));
                }
                yield JsonArray.of(copy);
            }
            case JsonString str -> new JsonString(sanitizeText(str.value()));
            case JsonNumber number -> number;
            case JsonBoolean bool -> bool;
            case JsonNull nullValue -> nullValue;
            default -> throw new IllegalStateException(
                    "Unsupported JsonValue type: " + value.getClass().getName());
        };
    }

    /** Sanitizes text without truncating normal message content. */
    private static String sanitizeText(String text) {
        return text == null ? "" : SensitiveDataSanitizer.sanitize(text);
    }

    /** Sanitizes and bounds diagnostic or error text. */
    private static String sanitizeDiagnostic(String text) {
        return text == null ? "" : SensitiveDataSanitizer.sanitizeDiagnostic(text, MAX_ERROR_MESSAGE_CHARS);
    }

    /** Converts any string collection into an immutable {@link JsonArray}. */
    private static JsonArray stringListToJson(Iterable<String> items) {
        List<JsonValue> values = new ArrayList<>();
        for (String item : items) {
            values.add(new JsonString(item));
        }
        return JsonArray.of(values);
    }

    /** Writes an optional string field or explicit JSON null. */
    private static void putOptionalString(JsonObject.Builder builder, String key, String value) {
        if (value == null) {
            builder.putNull(key);
        } else {
            builder.put(key, value);
        }
    }

    /** Writes an optional sanitized string field or explicit JSON null. */
    private static void putOptionalSanitizedString(
            JsonObject.Builder builder, String key, String value) {
        if (value == null) {
            builder.putNull(key);
        } else {
            builder.put(key, sanitizeText(value));
        }
    }

    /** Writes an optional integer field or explicit JSON null. */
    private static void putOptionalInt(JsonObject.Builder builder, String key, Integer value) {
        if (value == null) {
            builder.putNull(key);
        } else {
            builder.put(key, value.longValue());
        }
    }

    /** Writes an optional long field or explicit JSON null. */
    private static void putOptionalLong(JsonObject.Builder builder, String key, Long value) {
        if (value == null) {
            builder.putNull(key);
        } else {
            builder.put(key, value);
        }
    }

    /** Writes an optional duration field in milliseconds or explicit JSON null. */
    private static void putOptionalDurationMs(
            JsonObject.Builder builder, String key, Duration value) {
        if (value == null) {
            builder.putNull(key);
        } else {
            builder.put(key, value.toMillis());
        }
    }

    /** Writes an optional ISO-8601 instant field or explicit JSON null. */
    private static void putOptionalInstant(JsonObject.Builder builder, String key, Instant value) {
        if (value == null) {
            builder.putNull(key);
        } else {
            builder.put(key, value.toString());
        }
    }
}
