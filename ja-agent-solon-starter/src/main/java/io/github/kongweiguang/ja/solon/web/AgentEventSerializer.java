/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.solon.web;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.error.SensitiveDataSanitizer;
import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonBoolean;
import io.github.kongweiguang.ja.ai.domain.json.JsonNull;
import io.github.kongweiguang.ja.ai.domain.json.JsonNumber;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.AttachmentContent;
import io.github.kongweiguang.ja.ai.domain.model.ContentBlock;
import io.github.kongweiguang.ja.ai.domain.model.DocumentContent;
import io.github.kongweiguang.ja.ai.domain.model.ImageContent;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.SystemMessage;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.ai.domain.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.domain.stream.SequencedEvent;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchView;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalRequest;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalResolution;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalView;
import io.github.kongweiguang.ja.agent.domain.context.ContextUsage;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.session.CompactionDetails;
import io.github.kongweiguang.ja.agent.domain.session.CompactionPayload;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Serializes the agent event union into a small, frontend-friendly JSON representation.
 *
 * <p>Only explicit fields are emitted. In particular, provider signatures, image payloads, exception
 * causes and stack traces, and complete internal message/result object graphs are never exposed.
 * External tool-argument summaries use a default-deny allowlist: only explicitly configured safe
 * diagnostic fields may expose bounded scalar values, credential-shaped keys are always redacted,
 * and every other field becomes type/length metadata without reading its raw value. Free-form tool
 * text plus assistant, result, and exception diagnostics pass through the shared credential sanitizer
 * before serialization.
 *
 * @author kongweiguang
 */
public final class AgentEventSerializer {
    private static final String REDACTED = "[redacted]";
    private static final int MAX_SAFE_ARGUMENT_STRING_LENGTH = 256;
    private static final int MAX_SAFE_ARGUMENT_KEYS = 64;
    private static final int MAX_SAFE_KEY_NAME_LENGTH = 128;
    private static final int MAX_DETAIL_STRING_LENGTH = 1024;
    private static final int MAX_DETAIL_BASE64_LENGTH = 512;
    private static final int MAX_DETAIL_COLLECTION_SIZE = 64;
    private static final int MAX_DETAIL_DEPTH = 6;
    /**
     * Explicit safe diagnostic fields exposed by default in external argument summaries.
     *
     * <p>The allowlist is intentionally narrow and mirrors the scalar projection semantics of
     * {@code DefaultApprovalArgumentProjector}: credentials are always redacted, allowlisted
     * scalars are sanitized and bounded, and every unknown field is metadata-only.
     */
    public static final Set<String> DEFAULT_SAFE_ARGUMENT_FIELDS = Set.of(
            "orderid", "order_id", "itemid", "item_id", "id", "name", "status", "action",
            "currency", "amount", "count", "limit", "page", "mode", "type");
    private static final String WILDCARD_TOOL = "*";
    private static final Set<String> SENSITIVE_KEY_WORDS = Set.of(
            "token", "secret", "secrets", "password", "passwd", "pwd", "apikey",
            "authorization", "credential", "credentials", "privatekey", "secretkey", "cookie");
    private static final Set<String> PAYLOAD_KEYS = Set.of(
            "data", "blob", "base64", "base64data", "rawpayload", "rawdata", "image",
            "images", "bytes", "binary", "binarydata", "body", "requestbody", "responsebody",
            "document", "documentdata", "content", "contents", "rawcontent", "query",
            "payload", "filedata", "imagedata", "blobdata", "attachmentdata");
    private static final Set<String> PAYLOAD_KEY_WORDS = Set.of(
            "data", "blob", "base64", "base64data", "payload", "image", "images", "bytes",
            "binary", "body", "document", "documents", "content", "contents", "query");
    private static final Set<String> SAFE_METADATA_KEYS = Set.of(
            "contenttypes", "contentcount", "attachmentcount", "metadata");

    private final ObjectMapper objectMapper;
    private final Map<String, Set<String>> allowedArgumentFieldsByTool;

    /** Creates a serializer with a clean Jackson mapper and the strict default allowlist. */
    public AgentEventSerializer() {
        this(new ObjectMapper());
    }

    /** Creates a serializer using the application's configured mapper and the strict default allowlist. */
    public AgentEventSerializer(ObjectMapper objectMapper) {
        this(objectMapper, DEFAULT_SAFE_ARGUMENT_FIELDS);
    }

    /** Creates a serializer with an explicit global allowlist of safe argument field names. */
    public AgentEventSerializer(Set<String> allowedArgumentFields) {
        this(new ObjectMapper(), allowedArgumentFields);
    }

    /** Creates a serializer with an explicit per-tool allowlist map and a clean mapper. */
    public AgentEventSerializer(Map<String, ? extends Collection<String>> allowedFieldsByTool) {
        this(new ObjectMapper(), allowedFieldsByTool);
    }

    /** Creates a serializer with a mapper and an explicit global allowlist of safe argument fields. */
    public AgentEventSerializer(ObjectMapper objectMapper, Set<String> allowedArgumentFields) {
        this(
                objectMapper,
                Map.of(WILDCARD_TOOL, Objects.requireNonNull(allowedArgumentFields, "allowedArgumentFields")));
    }

    /**
     * Creates a serializer with optional per-tool safe argument allowlists.
     *
     * <p>A {@code "*"} entry supplies the fallback allowlist for tools without a dedicated entry.
     * Passing an empty map leaves every non-sensitive field metadata-only, matching the strict
     * projection posture of {@code DefaultApprovalArgumentProjector.strictDefault()}.
     */
    public AgentEventSerializer(
            ObjectMapper objectMapper, Map<String, ? extends Collection<String>> allowedFieldsByTool) {
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
        this.allowedArgumentFieldsByTool = normalizeAllowlist(allowedFieldsByTool);
    }

    /** Creates an immutable, normalized per-tool allowlist copy for strict key matching. */
    private static Map<String, Set<String>> normalizeAllowlist(
            Map<String, ? extends Collection<String>> allowedFieldsByTool) {
        Objects.requireNonNull(allowedFieldsByTool, "allowedFieldsByTool");
        LinkedHashMap<String, Set<String>> copy = new LinkedHashMap<>();
        allowedFieldsByTool.forEach((toolName, fields) -> {
            Objects.requireNonNull(toolName, "toolName");
            Objects.requireNonNull(fields, "allowed fields");
            if (toolName.isBlank()) {
                throw new IllegalArgumentException("toolName cannot be blank");
            }
            LinkedHashSet<String> normalizedFields = new LinkedHashSet<>();
            for (String field : fields) {
                Objects.requireNonNull(field, "field name");
                if (field.isBlank()) {
                    throw new IllegalArgumentException("field name cannot be blank");
                }
                normalizedFields.add(normalizeArgumentKey(field));
            }
            copy.put(toolName, Collections.unmodifiableSet(normalizedFields));
        });
        return Collections.unmodifiableMap(copy);
    }

    /** Returns the safe allowlist for one tool, falling back to the wildcard entry when present. */
    private Set<String> allowedArgumentFields(String toolName) {
        if (toolName != null) {
            Set<String> fields = allowedArgumentFieldsByTool.get(toolName);
            if (fields != null) {
                return fields;
            }
        }
        Set<String> fallback = allowedArgumentFieldsByTool.get(WILDCARD_TOOL);
        return fallback == null ? Set.of() : fallback;
    }

    /**
     * Normalizes key names by lowercasing only, preserving all characters for exact allowlist
     * matching. Never strips Unicode letters, punctuation, or separators during authorization
     * decisions, so names like {@code "name备注"} or {@code "id_秘密"} never collide with
     * allowlisted {@code "name"} or {@code "id"}.
     */
    private static String normalizeArgumentKey(String key) {
        if (key == null) {
            return "";
        }
        return key.toLowerCase(Locale.ROOT);
    }

    /** Converts one domain event to a flat JSON object. */
    public ObjectNode toJsonNode(AgentEvent event) {
        Objects.requireNonNull(event, "event");
        ObjectNode node;
        switch (event) {
            case AgentEvent.RunStarted started -> node = base(event, started.sessionId(), started.runId());
            case AgentEvent.TurnStarted started -> {
                node = base(event, started.sessionId(), started.runId());
                node.put("turnIndex", started.turnIndex());
            }
            case AgentEvent.MessageStart started -> {
                node = base(event, started.sessionId(), started.runId());
                putMessage(node, started.message());
            }
            case AgentEvent.MessageDelta delta -> {
                node = base(event, delta.sessionId(), delta.runId());
                putDelta(node, delta.delta());
            }
            case AgentEvent.MessageEnd ended -> {
                node = base(event, ended.sessionId(), ended.runId());
                putMessage(node, ended.message());
            }
            case AgentEvent.ToolExecutionStart started -> {
                node = base(event, started.sessionId(), started.runId());
                node.put("toolCallId", started.toolCallId());
                node.put("toolName", started.toolName());
                node.set("arguments", projectArgumentSummary(started.toolName(), started.arguments()));
            }
            case AgentEvent.ToolExecutionUpdate update -> {
                node = base(event, update.sessionId(), update.runId());
                node.put("toolCallId", update.toolCallId());
                node.put("toolName", update.toolName());
                putToolResult(node, update.partial());
            }
            case AgentEvent.ToolExecutionEnd ended -> {
                node = base(event, ended.sessionId(), ended.runId());
                node.put("toolCallId", ended.toolCallId());
                node.put("toolName", ended.toolName());
                putToolResult(node, ended.result());
            }
            case AgentEvent.ContextUsageUpdated updated -> {
                node = base(event, updated.sessionId(), updated.runId());
                putContextUsage(node, updated.usage());
            }
            case AgentEvent.ContextCompactionStarted started -> {
                node = base(event, started.sessionId(), started.runId());
                node.put("trigger", started.trigger().name());
                node.put("tokensBefore", started.tokensBefore());
            }
            case AgentEvent.ContextCompacted compacted -> {
                node = base(event, compacted.sessionId(), compacted.runId());
                putContextCompacted(node, compacted.compaction());
            }
            case AgentEvent.ContextCompactionFailed failed -> {
                node = base(event, failed.sessionId(), failed.runId());
                node.put("trigger", failed.trigger().name());
                node.put("reason", sanitize(failed.reason()));
                node.put("recoverable", failed.recoverable());
            }
            case AgentEvent.TurnEnd ended -> {
                node = base(event, ended.sessionId(), ended.runId());
                node.put("turnIndex", ended.turnIndex());
                putAssistant(node, ended.assistantMessage());
                node.put("toolResultCount", ended.toolResults().size());
            }
            case AgentEvent.RunCompleted completed -> {
                node = base(event, completed.sessionId(), completed.runId());
                putResult(node, completed.result());
            }
            case AgentEvent.RunFailed failed -> {
                node = base(event, failed.sessionId(), failed.runId());
                node.put("state", failed.terminalState().name());
                putError(node, failed.error());
            }
            case AgentEvent.ApprovalRequested requested -> {
                node = base(event, requested.sessionId(), requested.runId());
                node.set("batch", approvalBatchNode(requested.batch()));
            }
            case AgentEvent.ApprovalResolved resolved -> {
                node = base(event, resolved.sessionId(), resolved.runId());
                node.put("batchVersion", resolved.batchVersion());
                node.set("approval", approvalViewNode(resolved.approval()));
            }
            case AgentEvent.RunSuspended suspended -> {
                node = base(event, suspended.sessionId(), suspended.runId());
                node.put("batchId", suspended.batchId());
                node.put("turnIndex", suspended.turnIndex());
            }
            case AgentEvent.RunResumed resumed -> {
                node = base(event, resumed.sessionId(), resumed.runId());
                node.put("batchId", resumed.batchId());
                node.put("turnIndex", resumed.turnIndex());
            }
            case AgentEvent.ModelCallStarted started -> {
                node = base(event, started.sessionId(), started.runId());
                node.put("turnIndex", started.turnIndex());
                node.put("attempt", started.attempt());
                node.put("provider", sanitize(started.provider()));
                node.put("api", sanitize(started.api()));
                node.put("model", sanitize(started.model()));
            }
            case AgentEvent.ModelCallEnded ended -> {
                node = base(event, ended.sessionId(), ended.runId());
                node.put("turnIndex", ended.turnIndex());
                node.put("attempt", ended.attempt());
                node.set("usage", usageNode(ended.usage()));
                node.put("durationMs", durationMillis(ended.duration()));
                node.put("outcome", sanitize(ended.outcome()));
            }
            case AgentEvent.OutputCorrectionRequested correction -> {
                node = base(event, correction.sessionId(), correction.runId());
                node.put("turnIndex", correction.turnIndex());
                node.put("attempt", correction.attempt());
                node.put("strategy", sanitize(correction.strategy()));
                node.put("reason", sanitize(correction.reason()));
            }
            case AgentEvent.SubRunEnded ended -> {
                node = base(event, ended.sessionId(), ended.runId());
                node.put("childSessionId", sanitize(ended.childSessionId()));
                node.put("childRunId", sanitize(ended.childRunId()));
                node.put("outcome", sanitize(ended.outcome()));
            }
            default -> throw new IllegalArgumentException("Unsupported agent event: " + event.getClass().getName());
        }
        return node;
    }

    /** Converts a sequenced event and adds its replay metadata to the same flat object. */
    public ObjectNode toJsonNode(SequencedEvent<AgentEvent> sequenced) {
        Objects.requireNonNull(sequenced, "sequenced");
        ObjectNode node = toJsonNode(sequenced.event());
        node.put("sequence", sequenced.sequence());
        node.put("timestamp", sequenced.timestamp().toString());
        return node;
    }

    /** Returns a map view suitable for controller tests and other Jackson-independent callers. */
    public Map<String, Object> toDto(AgentEvent event) {
        return objectMapper.convertValue(toJsonNode(event), new TypeReference<>() {
        });
    }

    /** Returns a map view including sequence and timestamp metadata. */
    public Map<String, Object> toDto(SequencedEvent<AgentEvent> sequenced) {
        return objectMapper.convertValue(toJsonNode(sequenced), new TypeReference<>() {
        });
    }

    /** Serializes one event without exposing any checked Jackson exception to the SSE bridge. */
    public String serialize(AgentEvent event) {
        return write(toJsonNode(event));
    }

    /** Serializes one sequenced event for an SSE data frame. */
    public String serialize(SequencedEvent<AgentEvent> sequenced) {
        return write(toJsonNode(sequenced));
    }

    /** Serializes one sequenced event and adds explicit stream epoch metadata for SSE frames. */
    public String serialize(SequencedEvent<AgentEvent> sequenced, String streamEpoch) {
        return write(toJsonNode(sequenced, streamEpoch));
    }

    /**
     * Serializes one replayed event carrying the epoch reset decision as frame metadata.
     *
     * <p>The reset metadata stays on the first replayed frame instead of adding a synthetic frame,
     * so clients that reconnect with an older epoch replay the new stream from sequence one without
     * shifting sequence expectations.
     */
    public String serializeStreamReset(
            SequencedEvent<AgentEvent> sequenced,
            String streamEpoch,
            String previousStreamEpoch,
            long requestedAfterSequence) {
        ObjectNode node = toJsonNode(sequenced, streamEpoch);
        node.put("streamReset", true);
        node.put("requestedAfterSequence", requestedAfterSequence);
        if (previousStreamEpoch != null && !previousStreamEpoch.isBlank()) {
            node.put("previousStreamEpoch", previousStreamEpoch);
        }
        return write(node);
    }

    /** Serializes an explicit history-gap notice emitted before retained events are replayed. */
    public String serializeStreamGap(
            long requestedAfterSequence,
            long earliestAvailableSequence,
            String streamEpoch,
            String reason) {
        ObjectNode node = JsonNodeFactory.instance.objectNode();
        node.put("type", "stream_gap");
        node.put("requestedAfterSequence", requestedAfterSequence);
        node.put("earliestAvailableSequence", earliestAvailableSequence);
        if (streamEpoch != null && !streamEpoch.isBlank()) {
            node.put("streamEpoch", streamEpoch);
        }
        if (reason != null && !reason.isBlank()) {
            node.put("reason", reason);
        }
        return write(node);
    }

    /** Adds sequence, timestamp, and stream epoch metadata to one external event DTO. */
    public ObjectNode toJsonNode(SequencedEvent<AgentEvent> sequenced, String streamEpoch) {
        ObjectNode node = toJsonNode(sequenced);
        if (streamEpoch != null && !streamEpoch.isBlank()) {
            node.put("streamEpoch", streamEpoch);
        }
        return node;
    }

    /** Returns the stable SSE event name for every member of the sealed event union. */
    public static String eventName(AgentEvent event) {
        Objects.requireNonNull(event, "event");
        if (event instanceof AgentEvent.RunStarted) {
            return "run_started";
        }
        if (event instanceof AgentEvent.TurnStarted) {
            return "turn_started";
        }
        if (event instanceof AgentEvent.MessageStart) {
            return "message_start";
        }
        if (event instanceof AgentEvent.MessageDelta) {
            return "message_delta";
        }
        if (event instanceof AgentEvent.MessageEnd) {
            return "message_end";
        }
        if (event instanceof AgentEvent.ToolExecutionStart) {
            return "tool_start";
        }
        if (event instanceof AgentEvent.ToolExecutionUpdate) {
            return "tool_update";
        }
        if (event instanceof AgentEvent.ToolExecutionEnd) {
            return "tool_end";
        }
        if (event instanceof AgentEvent.ContextUsageUpdated) {
            return "context_usage_updated";
        }
        if (event instanceof AgentEvent.ContextCompactionStarted) {
            return "context_compaction_started";
        }
        if (event instanceof AgentEvent.ContextCompacted) {
            return "context_compacted";
        }
        if (event instanceof AgentEvent.ContextCompactionFailed) {
            return "context_compaction_failed";
        }
        if (event instanceof AgentEvent.TurnEnd) {
            return "turn_end";
        }
        if (event instanceof AgentEvent.RunCompleted) {
            return "run_completed";
        }
        if (event instanceof AgentEvent.RunFailed) {
            return "run_failed";
        }
        if (event instanceof AgentEvent.ApprovalRequested) {
            return "approval_requested";
        }
        if (event instanceof AgentEvent.ApprovalResolved) {
            return "approval_resolved";
        }
        if (event instanceof AgentEvent.RunSuspended) {
            return "run_suspended";
        }
        if (event instanceof AgentEvent.RunResumed) {
            return "run_resumed";
        }
        if (event instanceof AgentEvent.ModelCallStarted) {
            return "model_call_started";
        }
        if (event instanceof AgentEvent.ModelCallEnded) {
            return "model_call_ended";
        }
        if (event instanceof AgentEvent.OutputCorrectionRequested) {
            return "output_correction_requested";
        }
        if (event instanceof AgentEvent.SubRunEnded) {
            return "sub_run_ended";
        }
        throw new IllegalArgumentException("Unsupported agent event: " + event.getClass().getName());
    }

    /** Creates the common correlation envelope without serializing the event implementation. */
    private static ObjectNode base(AgentEvent event, String sessionId, String runId) {
        ObjectNode node = JsonNodeFactory.instance.objectNode();
        node.put("type", eventName(event));
        node.put("sessionId", sessionId);
        node.put("runId", runId);
        return node;
    }

    /** Writes a JSON node and translates Jackson's checked failure into an illegal state. */
    private String write(ObjectNode node) {
        try {
            return objectMapper.writeValueAsString(node);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Cannot serialize agent event", error);
        }
    }

    /** Adds only safe, useful fields from a message union member. */
    private static void putMessage(ObjectNode node, Message message) {
        if (message instanceof UserMessage user) {
            node.put("messageType", "user");
            node.put("text", sanitize(textOf(user.content())));
            putAttachments(node, user.content());
        } else if (message instanceof AssistantMessage assistant) {
            node.put("messageType", "assistant");
            putAssistant(node, assistant);
        } else if (message instanceof SystemMessage) {
            // System instructions and named sections are deliberately not echoed to clients.
            node.put("messageType", "system");
        } else if (message instanceof ToolResultMessage result) {
            node.put("messageType", "tool");
            node.put("toolCallId", result.toolCallId());
            node.put("toolName", result.toolName());
            node.put("text", sanitize(textOf(result.content())));
            putAttachments(node, result.content());
            node.put("isError", result.isError());
            node.put("durationMillis", result.duration().toMillis());
        } else {
            throw new IllegalArgumentException("Unsupported message: " + message.getClass().getName());
        }
    }

    /** Adds visible assistant output and accounting while omitting replay signatures and images. */
    private static void putAssistant(ObjectNode node, AssistantMessage message) {
        node.put("text", sanitize(message.text()));
        putAttachments(node, message.content());
        node.put("toolCallCount", message.toolCalls().size());
        node.put("stopReason", message.stopReason().name());
        if (message.errorMessage() != null) {
            node.put("errorMessage", sanitize(message.errorMessage()));
        }
        putUsage(node, message.usage());
    }

    /** Adds context accounting breakdown fields and policy thresholds for live usage gauges. */
    private static void putContextUsage(ObjectNode node, ContextUsage usage) {
        node.put("systemTokens", usage.systemTokens());
        node.put("toolSchemaTokens", usage.toolSchemaTokens());
        node.put("responseSchemaTokens", usage.responseSchemaTokens());
        node.put("conversationTokens", usage.conversationTokens());
        node.put("toolObservationTokens", usage.toolObservationTokens());
        node.put("attachmentTokens", usage.attachmentTokens());
        node.put("estimatedInputTokens", usage.estimatedInputTokens());
        node.put("effectiveInputTokens", usage.effectiveInputTokens());
        node.put("inputLimitTokens", usage.inputLimitTokens());
        node.put("triggerTokens", usage.triggerTokens());
        node.put("targetTokens", usage.targetTokens());
        node.put("contextWindowTokens", usage.contextWindowTokens());
        node.put("outputReserveTokens", usage.outputReserveTokens());
        node.put("utilizationRatio", usage.utilizationRatio());
        node.put("estimateSource", usage.source().name());
        if (usage.latestCompactionEntryId() != null) {
            node.put("latestCompactionEntryId", usage.latestCompactionEntryId());
        } else {
            node.putNull("latestCompactionEntryId");
        }
        node.put("compactionCount", usage.compactionCount());
    }

    /** Adds backward-compatible compaction fields plus saved token count and optional sanitized details. */
    private static void putContextCompacted(ObjectNode node, CompactionPayload compaction) {
        node.put("firstKeptEntryId", compaction.firstKeptEntryId());
        node.put("summary", sanitize(compaction.summary()));
        node.put("tokensBefore", compaction.tokensBefore());
        node.put("tokensAfter", compaction.tokensAfter());
        node.put("savedTokens", Math.max(0L, compaction.tokensBefore() - compaction.tokensAfter()));
        CompactionDetails details = compaction.details();
        if (details == null) {
            return;
        }
        ObjectNode detailsNode = node.putObject("details");
        if (details.trigger() != null) {
            detailsNode.put("trigger", details.trigger());
        }
        if (details.strategy() != null) {
            detailsNode.put("strategy", details.strategy());
        }
        detailsNode.put("splitTurn", details.splitTurn());
        detailsNode.put("removedMessages", details.removedMessages());
        detailsNode.put("retainedMessages", details.retainedMessages());
        detailsNode.put("durationMillis", details.durationMillis());
        if (details.estimateSource() != null) {
            detailsNode.put("estimateSource", details.estimateSource());
        }
        if (details.customInstructions() != null) {
            detailsNode.put("customInstructions", sanitize(details.customInstructions()));
        }
    }

    /** Adds token accounting as top-level fields rather than leaking the complete message object. */
    private static void putUsage(ObjectNode node, Usage usage) {
        node.put("inputTokens", usage.inputTokens());
        node.put("outputTokens", usage.outputTokens());
        node.put("cacheReadTokens", usage.cacheReadTokens());
        node.put("cacheWriteTokens", usage.cacheWriteTokens());
        node.put("reasoningTokens", usage.reasoningTokens());
        node.put("totalTokens", usage.totalTokens());
    }

    /** Projects one provider-native assistant delta into safe frontend fields. */
    private void putDelta(ObjectNode node, AssistantMessageEvent delta) {
        if (delta instanceof AssistantMessageEvent.Start start) {
            node.put("deltaType", "start");
            putAssistant(node, start.partial());
        } else if (delta instanceof AssistantMessageEvent.TextStart start) {
            node.put("deltaType", "text_start");
            node.put("contentIndex", start.contentIndex());
        } else if (delta instanceof AssistantMessageEvent.TextDelta text) {
            node.put("deltaType", "text_delta");
            node.put("contentIndex", text.contentIndex());
            node.put("delta", sanitize(text.delta()));
        } else if (delta instanceof AssistantMessageEvent.TextEnd text) {
            node.put("deltaType", "text_end");
            node.put("contentIndex", text.contentIndex());
            node.put("text", sanitize(text.content()));
        } else if (delta instanceof AssistantMessageEvent.ThinkingStart thinking) {
            node.put("deltaType", "thinking_start");
            node.put("contentIndex", thinking.contentIndex());
        } else if (delta instanceof AssistantMessageEvent.ThinkingDelta thinking) {
            node.put("deltaType", "thinking_delta");
            node.put("contentIndex", thinking.contentIndex());
            node.put("delta", sanitize(thinking.delta()));
        } else if (delta instanceof AssistantMessageEvent.ThinkingEnd thinking) {
            node.put("deltaType", "thinking_end");
            node.put("contentIndex", thinking.contentIndex());
            node.put("text", sanitize(thinking.content()));
        } else if (delta instanceof AssistantMessageEvent.ToolCallStart call) {
            node.put("deltaType", "tool_call_start");
            node.put("contentIndex", call.contentIndex());
            node.put("toolCallId", call.toolCallId());
            node.put("toolName", call.toolName());
        } else if (delta instanceof AssistantMessageEvent.ToolCallDelta call) {
            // Raw argument fragments can contain credentials and are not safe to replay to browsers.
            node.put("deltaType", "tool_call_delta");
            node.put("contentIndex", call.contentIndex());
            node.put("argumentCharacters", call.delta().length());
        } else if (delta instanceof AssistantMessageEvent.ToolCallEnd call) {
            node.put("deltaType", "tool_call_end");
            node.put("contentIndex", call.contentIndex());
            putToolCall(node, call.toolCall());
        } else if (delta instanceof AssistantMessageEvent.Done done) {
            node.put("deltaType", "done");
            node.put("stopReason", done.reason().name());
            putAssistant(node, done.message());
        } else if (delta instanceof AssistantMessageEvent.Error error) {
            node.put("deltaType", "error");
            node.put("stopReason", error.reason().name());
            putError(node, error.cause());
        } else {
            throw new IllegalArgumentException("Unsupported assistant delta: " + delta.getClass().getName());
        }
    }

    /**
     * Adds a tool call with only bounded safe argument metadata and no raw provider arguments.
     *
     * <p>ToolCallEnd arrives before approval, so raw argument values may contain credentials or
     * binary bodies. Top-level keys and the fail-closed summary projection are the only details
     * exposed; nested values collapse to type/length metadata like the approval projector.
     */
    private void putToolCall(ObjectNode node, ToolCall call) {
        node.put("toolCallId", call.id());
        node.put("toolName", call.name());
        JsonObject arguments = call.arguments();
        node.set("argumentKeys", argumentKeys(arguments));
        JsonNode summary = projectArgumentSummary(call.name(), arguments);
        node.set("arguments", summary);
        node.set("argumentSummary", summary);
        if (call.hasArgumentsError()) {
            node.put("argumentsError", "Invalid tool arguments");
        }
    }

    /** Adds safe tool outcome fields and redacted optional details. */
    private void putToolResult(ObjectNode node, ToolResult result) {
        node.put("text", sanitize(result.text()));
        putAttachments(node, result.content());
        node.put("isError", result.isError());
        node.put("terminate", result.terminate());
        node.put("durationMillis", result.duration().toMillis());
        if (result.details() != null) {
            node.set("details", safeDetailValue(result.details()));
        }
    }

    /** Adds terminal result accounting without serializing the complete persisted message list. */
    private static void putResult(ObjectNode node, AgentResult result) {
        node.put("state", result.state().name());
        node.put("turns", result.turns());
        node.put("durationMillis", result.duration().toMillis());
        node.put("newMessageCount", result.newMessages().size());
        if (result.errorMessage() != null) {
            node.put("errorMessage", sanitize(result.errorMessage()));
        }
        if (result.finalMessage() != null) {
            putAssistant(node, result.finalMessage());
        }
        // Terminal accounting is authoritative and must not be overwritten by the last message.
        putUsage(node, result.totalUsage());
    }

    /** Adds only the safe diagnostic contract of a Ja exception, never its cause or stack trace. */
    private static void putError(ObjectNode node, JaException error) {
        node.put("error", sanitize(error.getMessage()));
        node.put("errorCode", error.errorCode().code());
        node.put("code", error.code());
        node.put("retryable", error.retryable());
        if (error.httpStatus() != null) {
            node.put("httpStatus", error.httpStatus());
        }
    }

    /** Emits the safe approval batch snapshot without raw tool arguments or session internals. */
    private ObjectNode approvalBatchNode(ApprovalBatchView batch) {
        ObjectNode node = JsonNodeFactory.instance.objectNode();
        node.put("batchId", batch.batchId());
        node.put("runId", batch.runId());
        node.put("batchVersion", batch.batchVersion());
        node.put("expectedSessionVersion", batch.expectedSessionVersion());
        node.put("serverTime", batch.serverTime().toString());
        ArrayNode approvals = node.putArray("approvals");
        for (ApprovalView view : batch.approvals()) {
            approvals.add(approvalViewNode(view));
        }
        return node;
    }

    /** Projects only client-safe approval fields and redacts any secret in the argument summary. */
    private ObjectNode approvalViewNode(ApprovalView view) {
        ApprovalRequest request = view.request();
        ObjectNode node = JsonNodeFactory.instance.objectNode();
        node.put("approvalId", request.approvalId());
        node.put("toolCallId", request.toolCallId());
        node.put("toolName", sanitize(request.toolName()));
        node.put("reason", sanitize(request.reason()));
        node.put("status", view.status().name());
        node.put("createdAt", request.createdAt().toString());
        node.put("expiresAt", request.expiresAt().toString());
        node.set(
                "argumentSummary",
                projectArgumentSummary(request.toolName(), request.argumentSummary()));
        ApprovalResolution resolution = view.resolution();
        if (resolution == null) {
            node.putNull("resolution");
        } else {
            node.set("resolution", approvalResolutionNode(resolution));
        }
        return node;
    }

    /** Emits the recorded decision metadata with free-form explanation text sanitized. */
    private static ObjectNode approvalResolutionNode(ApprovalResolution resolution) {
        ObjectNode node = JsonNodeFactory.instance.objectNode();
        node.put("approvalId", resolution.approvalId());
        node.put("decision", resolution.decision().name());
        node.put("decidedBy", sanitize(resolution.decidedBy()));
        node.put("reason", sanitize(resolution.reason()));
        node.put("decidedAt", resolution.decidedAt().toString());
        return node;
    }

    /** Builds the nested safe token accounting object used by model-call telemetry events. */
    private static ObjectNode usageNode(Usage usage) {
        ObjectNode node = JsonNodeFactory.instance.objectNode();
        putUsage(node, usage);
        return node;
    }

    /** Converts a duration to milliseconds without throwing for extreme event-supplied durations. */
    private static long durationMillis(Duration duration) {
        try {
            return duration.toMillis();
        } catch (ArithmeticException overflow) {
            return duration.isNegative() ? Long.MIN_VALUE : Long.MAX_VALUE;
        }
    }

    /**
     * Emits only safe attachment metadata and never reads base64 payloads for SSE clients.
     *
     * <p>Attachment bodies are intentionally excluded from browser frames; clients that need an
     * upload preview already own the local file reference.
     */
    private static void putAttachments(ObjectNode node, List<ContentBlock> content) {
        List<AttachmentContent> attachments = content.stream()
                .filter(AttachmentContent.class::isInstance)
                .map(AttachmentContent.class::cast)
                .toList();
        if (attachments.isEmpty()) {
            return;
        }
        ArrayNode array = node.putArray("attachments");
        for (AttachmentContent attachment : attachments) {
            ObjectNode item = JsonNodeFactory.instance.objectNode();
            if (attachment instanceof ImageContent image) {
                item.put("type", "image");
                item.put("mimeType", image.mimeType());
            } else if (attachment instanceof DocumentContent document) {
                item.put("type", "document");
                item.put("mimeType", document.mimeType());
                item.put("fileName", document.fileName());
            } else {
                item.put("type", attachment.modality().name().toLowerCase(Locale.ROOT));
                item.put("mimeType", attachment.mimeType());
            }
            array.add(item);
        }
    }

    /**
     * Single external-event argument projection with strict default-deny allowlist semantics.
     *
     * <p>This mirrors {@code DefaultApprovalArgumentProjector}: sensitive names become
     * {@code [redacted]}, explicitly allowlisted scalar fields are credential-sanitized and bounded,
     * and every other field carries only JSON type and structural length metadata. Fail closed for
     * unknown field names prevents arbitrary business values from leaking into browser frames.
     */
    private ObjectNode projectArgumentSummary(String toolName, JsonObject arguments) {
        ObjectNode projected = JsonNodeFactory.instance.objectNode();
        if (arguments == null) {
            return projected;
        }
        Set<String> allowedFields = allowedArgumentFields(toolName);
        int fields = 0;
        for (Map.Entry<String, JsonValue> entry : arguments.fields().entrySet()) {
            if (fields++ >= MAX_SAFE_ARGUMENT_KEYS) {
                break;
            }
            String key = entry.getKey();
            JsonValue value = entry.getValue();
            if (isSensitiveKey(key)) {
                projected.put(key, REDACTED);
            } else if (allowedFields.contains(normalizeArgumentKey(key))) {
                projected.set(key, allowlistedArgumentValue(value));
            } else {
                projected.set(key, metadataNode(value));
            }
        }
        return projected;
    }

    /** Emits only bounded sanitized top-level argument key names for client diagnostics. */
    private static ArrayNode argumentKeys(JsonObject arguments) {
        ArrayNode keys = JsonNodeFactory.instance.arrayNode();
        if (arguments == null) {
            return keys;
        }
        int count = 0;
        for (String key : arguments.fields().keySet()) {
            if (count++ >= MAX_SAFE_ARGUMENT_KEYS) {
                break;
            }
            String sanitized = sanitize(key);
            if (sanitized.length() > MAX_SAFE_KEY_NAME_LENGTH) {
                sanitized = sanitized.substring(0, MAX_SAFE_KEY_NAME_LENGTH);
            }
            keys.add(sanitized);
        }
        return keys;
    }

    /** Projects one allowlisted argument field while collapsing complex or oversized values. */
    private static JsonNode allowlistedArgumentValue(JsonValue value) {
        if (value == null || value instanceof JsonNull) {
            return JsonNodeFactory.instance.nullNode();
        }
        if (value instanceof JsonString string) {
            if (string.value().length() > MAX_SAFE_ARGUMENT_STRING_LENGTH) {
                return metadataNode(value);
            }
            return JsonNodeFactory.instance.textNode(sanitize(string.value()));
        }
        if (value instanceof JsonNumber number) {
            if (number.value().toString().length() > MAX_SAFE_ARGUMENT_STRING_LENGTH) {
                return metadataNode(value);
            }
            return JsonNodeFactory.instance.numberNode(number.value());
        }
        if (value instanceof JsonBoolean bool) {
            return JsonNodeFactory.instance.booleanNode(bool.value());
        }
        return metadataNode(value);
    }

    /** Projects ToolResult details recursively while redacting binary payload keys and large Base64 text. */
    private static JsonNode safeDetailValue(JsonValue value) {
        return safeDetailNode(value, 0);
    }

    /** Recursively bounds details depth, collection sizes, string lengths, and binary/credential fields. */
    private static JsonNode safeDetailNode(JsonValue value, int depth) {
        if (value == null || value instanceof JsonNull) {
            return JsonNodeFactory.instance.nullNode();
        }
        if (depth > MAX_DETAIL_DEPTH) {
            return metadataNode(value);
        }
        if (value instanceof JsonString string) {
            String raw = string.value();
            if (looksBase64Like(raw)) {
                return JsonNodeFactory.instance.textNode(REDACTED);
            }
            String sanitized = sanitize(raw);
            if (sanitized.length() > MAX_DETAIL_STRING_LENGTH) {
                sanitized = sanitized.substring(0, MAX_DETAIL_STRING_LENGTH - 3) + "...";
            }
            return JsonNodeFactory.instance.textNode(sanitized);
        }
        if (value instanceof JsonNumber number) {
            return JsonNodeFactory.instance.numberNode(number.value());
        }
        if (value instanceof JsonBoolean bool) {
            return JsonNodeFactory.instance.booleanNode(bool.value());
        }
        if (value instanceof JsonArray array) {
            ArrayNode node = JsonNodeFactory.instance.arrayNode();
            int count = 0;
            for (JsonValue item : array.values()) {
                if (count++ >= MAX_DETAIL_COLLECTION_SIZE) {
                    break;
                }
                node.add(safeDetailNode(item, depth + 1));
            }
            return node;
        }
        if (value instanceof JsonObject object) {
            ObjectNode node = JsonNodeFactory.instance.objectNode();
            int count = 0;
            for (Map.Entry<String, JsonValue> entry : object.fields().entrySet()) {
                if (count++ >= MAX_DETAIL_COLLECTION_SIZE) {
                    break;
                }
                String key = entry.getKey();
                if (isSensitiveKey(key) || isPayloadKey(key)) {
                    node.put(key, REDACTED);
                } else {
                    node.set(key, safeDetailNode(entry.getValue(), depth + 1));
                }
            }
            return node;
        }
        throw new IllegalArgumentException("Unsupported JSON value: " + value.getClass().getName());
    }

    /** Builds bounded type/length metadata without retaining the underlying value. */
    private static ObjectNode metadataNode(JsonValue value) {
        ObjectNode metadata = JsonNodeFactory.instance.objectNode();
        metadata.put("redacted", true);
        metadata.put("type", jsonType(value));
        metadata.put("length", jsonLength(value));
        return metadata;
    }

    /** Returns the JSON type name for metadata-only placeholders. */
    private static String jsonType(JsonValue value) {
        if (value == null || value instanceof JsonNull) {
            return "null";
        }
        if (value instanceof JsonString) {
            return "string";
        }
        if (value instanceof JsonNumber) {
            return "number";
        }
        if (value instanceof JsonBoolean) {
            return "boolean";
        }
        if (value instanceof JsonArray) {
            return "array";
        }
        if (value instanceof JsonObject) {
            return "object";
        }
        return "unknown";
    }

    /** Returns a safe structural length for a domain JSON value. */
    private static long jsonLength(JsonValue value) {
        if (value == null || value instanceof JsonNull) {
            return 0L;
        }
        if (value instanceof JsonString string) {
            return string.value().length();
        }
        if (value instanceof JsonNumber number) {
            return number.value().toString().length();
        }
        if (value instanceof JsonBoolean bool) {
            return bool.value() ? 4L : 5L;
        }
        if (value instanceof JsonArray array) {
            return array.size();
        }
        if (value instanceof JsonObject object) {
            return object.size();
        }
        return 0L;
    }

    /** Returns whether a key conventionally carries an inline body, binary data, or query payload. */
    private static boolean isPayloadKey(String key) {
        if (key == null) {
            return false;
        }
        String normalized = key.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
        if (SAFE_METADATA_KEYS.contains(normalized)) {
            return false;
        }
        if (PAYLOAD_KEYS.contains(normalized)) {
            return true;
        }
        for (String word : keyWords(key)) {
            if (PAYLOAD_KEY_WORDS.contains(word)) {
                return true;
            }
        }
        return false;
    }

    /** Splits camelCase and separator-delimited keys so compound payload names are recognized. */
    private static List<String> keyWords(String key) {
        List<String> words = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (int index = 0; index < key.length(); index++) {
            char character = key.charAt(index);
            if (!Character.isLetterOrDigit(character)) {
                flushWord(current, words);
                continue;
            }
            if (Character.isUpperCase(character)
                    && current.length() > 0
                    && index > 0
                    && (Character.isLowerCase(key.charAt(index - 1))
                            || Character.isDigit(key.charAt(index - 1)))) {
                flushWord(current, words);
            }
            current.append(Character.toLowerCase(character));
        }
        flushWord(current, words);
        return words;
    }

    /** Moves one accumulated key word into the list and resets the buffer. */
    private static void flushWord(StringBuilder current, List<String> words) {
        if (current.length() > 0) {
            words.add(current.toString().toLowerCase(Locale.ROOT));
            current.setLength(0);
        }
    }

    /** Recognizes long Base64 or data-URL payloads that should never be emitted in details. */
    private static boolean looksBase64Like(String value) {
        if (value == null || value.length() <= MAX_DETAIL_BASE64_LENGTH) {
            return false;
        }
        String trimmed = value.trim();
        if (trimmed.length() <= MAX_DETAIL_BASE64_LENGTH) {
            return false;
        }
        if (trimmed.regionMatches(true, 0, "data:", 0, 5)) {
            return trimmed.toLowerCase(Locale.ROOT).contains(";base64,");
        }
        boolean padding = false;
        for (int index = 0; index < trimmed.length(); index++) {
            char character = trimmed.charAt(index);
            if (character == '=') {
                padding = true;
                continue;
            }
            if (padding) {
                return false;
            }
            boolean allowed = character >= 'A' && character <= 'Z'
                    || character >= 'a' && character <= 'z'
                    || character >= '0' && character <= '9'
                    || character == '+' || character == '/'
                    || character == '-' || character == '_';
            if (!allowed) {
                return false;
            }
        }
        return true;
    }

    /** Applies the shared credential sanitizer to every free-form text or diagnostic value. */
    private static String sanitize(String value) {
        return SensitiveDataSanitizer.sanitize(value);
    }

    /**
     * Classifies credential-bearing keys with the shared sanitizer predicate and word boundaries.
     *
     * <p>This matches {@code DefaultApprovalArgumentProjector} so names such as
     * {@code authorizationHeader} or {@code tokenValue} are redacted even when they are not exact
     * matches, while plural token-accounting names remain non-sensitive metadata/allowlist inputs.
     */
    private static boolean isSensitiveKey(String key) {
        if (SensitiveDataSanitizer.isSensitiveKeyName(key)) {
            return true;
        }
        if (key == null) {
            return false;
        }
        List<String> words = keyWords(key);
        for (String word : words) {
            if (SENSITIVE_KEY_WORDS.contains(word)) {
                return true;
            }
        }
        for (int index = 0; index + 1 < words.size(); index++) {
            if (SENSITIVE_KEY_WORDS.contains(words.get(index) + words.get(index + 1))) {
                return true;
            }
        }
        return false;
    }

    /** Concatenates only visible text blocks; image bytes and opaque signatures are intentionally omitted. */
    private static String textOf(List<ContentBlock> content) {
        StringBuilder text = new StringBuilder();
        content.stream()
                .filter(TextContent.class::isInstance)
                .map(TextContent.class::cast)
                .forEach(block -> text.append(block.text()));
        return text.toString();
    }
}
