/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.spring.web;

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
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import java.time.Duration;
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
 * Credential-shaped keys in tool arguments and details are redacted recursively, and free-form
 * tool text plus assistant, result, and exception diagnostics pass through the shared credential
 * sanitizer before serialization.
 *
 * @author kongweiguang
 */
public final class AgentEventSerializer {
    private static final String REDACTED = "[redacted]";
    private static final Set<String> SENSITIVE_KEYS = Set.of(
            "xapikey", "xauthtoken", "sessiontoken", "bearertoken", "signingsecret",
            "webhooksecret", "auth", "apikey", "authorization", "accesstoken", "refreshtoken",
            "token", "secret", "password", "passwd", "credential", "credentials",
            "privatekey", "clientsecret");
    private static final List<String> SENSITIVE_KEY_SUFFIXES = List.of(
            "apikey", "secret", "password", "privatekey", "token");
    private static final Set<String> NON_SENSITIVE_TOKEN_KEYS = Set.of(
            "totaltokens", "inputtokens", "outputtokens", "maxtokens", "reasoningtokens",
            "cachereadtokens", "cachewritetokens", "totaltoken", "inputtoken", "outputtoken",
            "maxtoken", "reasoningtoken", "cachereadtoken", "cachewritetoken");

    private final ObjectMapper objectMapper;

    /** Creates a serializer with a clean Jackson mapper. */
    public AgentEventSerializer() {
        this(new ObjectMapper());
    }

    /** Creates a serializer using the application's configured mapper. */
    public AgentEventSerializer(ObjectMapper objectMapper) {
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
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
                node.set("arguments", jsonValue(started.arguments()));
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
            case AgentEvent.ContextCompacted compacted -> {
                node = base(event, compacted.sessionId(), compacted.runId());
                node.put("firstKeptEntryId", compacted.compaction().firstKeptEntryId());
                node.put("summary", sanitize(compacted.compaction().summary()));
                node.put("tokensBefore", compacted.compaction().tokensBefore());
                node.put("tokensAfter", compacted.compaction().tokensAfter());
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
        if (event instanceof AgentEvent.ContextCompacted) {
            return "context_compacted";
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

    /** Adds a tool call with recursively redacted arguments and no provider signature material. */
    private void putToolCall(ObjectNode node, ToolCall call) {
        node.put("toolCallId", call.id());
        node.put("toolName", call.name());
        node.set("arguments", jsonValue(call.arguments()));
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
            node.set("details", jsonValue(result.details()));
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
    private static ObjectNode approvalBatchNode(ApprovalBatchView batch) {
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
    private static ObjectNode approvalViewNode(ApprovalView view) {
        ApprovalRequest request = view.request();
        ObjectNode node = JsonNodeFactory.instance.objectNode();
        node.put("approvalId", request.approvalId());
        node.put("toolCallId", request.toolCallId());
        node.put("toolName", sanitize(request.toolName()));
        node.put("reason", sanitize(request.reason()));
        node.put("status", view.status().name());
        node.put("createdAt", request.createdAt().toString());
        node.put("expiresAt", request.expiresAt().toString());
        node.set("argumentSummary", jsonValue(request.argumentSummary()));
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

    /** Converts domain JSON recursively, redacting credential-shaped object keys. */
    private static JsonNode jsonValue(JsonValue value) {
        if (value == null || value instanceof JsonNull) {
            return JsonNodeFactory.instance.nullNode();
        }
        if (value instanceof JsonString string) {
            return JsonNodeFactory.instance.textNode(sanitize(string.value()));
        }
        if (value instanceof JsonNumber number) {
            return JsonNodeFactory.instance.numberNode(number.value());
        }
        if (value instanceof JsonBoolean bool) {
            return JsonNodeFactory.instance.booleanNode(bool.value());
        }
        if (value instanceof JsonArray array) {
            com.fasterxml.jackson.databind.node.ArrayNode node = JsonNodeFactory.instance.arrayNode();
            array.values().forEach(item -> node.add(jsonValue(item)));
            return node;
        }
        if (value instanceof JsonObject object) {
            ObjectNode node = JsonNodeFactory.instance.objectNode();
            object.fields().forEach((key, item) -> {
                if (isSensitiveKey(key)) {
                    node.put(key, REDACTED);
                } else {
                    node.set(key, jsonValue(item));
                }
            });
            return node;
        }
        throw new IllegalArgumentException("Unsupported JSON value: " + value.getClass().getName());
    }

    /** Applies the shared credential sanitizer to every free-form text or diagnostic value. */
    private static String sanitize(String value) {
        return SensitiveDataSanitizer.sanitize(value);
    }

    /**
     * Returns whether a key commonly carries a credential rather than ordinary model output.
     *
     * <p>Normalization removes punctuation so header names such as {@code x-api-key} and
     * {@code x-auth-token} match the same rules as camelCase keys. Known token accounting fields
     * are excluded explicitly so harmless limits like {@code maxTokens} stay visible to clients.
     */
    private static boolean isSensitiveKey(String key) {
        String normalized = key.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
        if (SENSITIVE_KEYS.contains(normalized)) {
            return true;
        }
        if (NON_SENSITIVE_TOKEN_KEYS.contains(normalized)) {
            return false;
        }
        for (String suffix : SENSITIVE_KEY_SUFFIXES) {
            if (normalized.endsWith(suffix)) {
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
