/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store.codec;

import io.github.kongweiguang.ja.agent.session.attachment.AttachmentRef;
import io.github.kongweiguang.ja.agent.session.attachment.AttachmentResolver;
import io.github.kongweiguang.ja.agent.session.attachment.AttachmentWriter;
import io.github.kongweiguang.ja.agent.tool.ToolResult;

import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JsonArray;
import io.github.kongweiguang.ja.ai.json.JsonBoolean;
import io.github.kongweiguang.ja.ai.json.JsonNull;
import io.github.kongweiguang.ja.ai.json.JsonNumber;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.json.JsonString;
import io.github.kongweiguang.ja.ai.json.JsonValue;
import io.github.kongweiguang.ja.ai.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.model.AttachmentContent;
import io.github.kongweiguang.ja.ai.model.ContentBlock;
import io.github.kongweiguang.ja.ai.model.DocumentContent;
import io.github.kongweiguang.ja.ai.model.ImageContent;
import io.github.kongweiguang.ja.ai.model.MediaModality;
import io.github.kongweiguang.ja.ai.model.Message;
import io.github.kongweiguang.ja.ai.model.StopReason;
import io.github.kongweiguang.ja.ai.model.SystemMessage;
import io.github.kongweiguang.ja.ai.model.TextContent;
import io.github.kongweiguang.ja.ai.model.ThinkingContent;
import io.github.kongweiguang.ja.ai.model.ToolCall;
import io.github.kongweiguang.ja.ai.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.model.Usage;
import io.github.kongweiguang.ja.ai.model.UserMessage;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Canonical provider-neutral message codec shared by runtime append and durable store replay.
 *
 * @author kongweiguang
 */
public final class MessageCodec {
    /** Prevents instantiation of this codec holder. */
    private MessageCodec() {
    }

    /**
     * Decoded {@code result_json} envelope separating the durable business receipt from an optional
     * bounded safe projected output without requiring JDBC schema changes.
     *
     * @param result durable business tool result stored at the envelope top level
     * @param projectedResult optional bounded safe projected result, or {@code null} when absent
     */
    public record DecodedIntentResult(ToolResult result, ToolResult projectedResult) {
    }

    /**
     * Encodes a tool intent's durable business receipt and optional bounded safe projected output
     * into a backward-compatible JSON envelope reusing {@link StoreRecordCodec#toolResultToJson}.
     *
     * <p>The {@code projectedResult} key is written only when non-null so existing {@code result_json}
     * rows and legacy readers remain 100% compatible with zero JDBC DDL change.
     */
    public static JsonObject encodeIntentResultEnvelope(
            ToolResult result, ToolResult projectedResult) {
        Objects.requireNonNull(result, "result");
        JsonObject base = StoreRecordCodec.toolResultToJson(result);
        if (projectedResult == null) {
            return base;
        }
        JsonObject.Builder builder = JsonObject.builder();
        base.fields().forEach(builder::put);
        builder.put("projectedResult", StoreRecordCodec.toolResultToJson(projectedResult));
        return builder.build();
    }

    /**
     * Decodes a backward-compatible {@code result_json} envelope reusing
     * {@link StoreRecordCodec#toolResultFromJson}, returning {@code null} for
     * {@link DecodedIntentResult#projectedResult()} when the optional field is absent or null.
     */
    public static DecodedIntentResult decodeIntentResultEnvelope(JsonObject json) {
        Objects.requireNonNull(json, "json");
        ToolResult result = StoreRecordCodec.toolResultFromJson(json);
        JsonValue projectedValue = json.get("projectedResult");
        ToolResult projectedResult = (projectedValue == null || projectedValue instanceof JsonNull)
                ? null
                : StoreRecordCodec.toolResultFromJson(projectedValue);
        return new DecodedIntentResult(result, projectedResult);
    }

    /** Encodes every sealed message and content variant inline without vendor-specific types. */
    public static JsonObject toJson(Message message) {
        return toJson(message, null);
    }

    /**
     * Encodes a message, optionally replacing binary attachment payloads with durable references.
     *
     * <p>When {@code writer} is non-null every {@link AttachmentContent} block is written through
     * {@link AttachmentWriter#write(AttachmentContent)} and encoded as a compact
     * {@code type=attachment} reference; when {@code writer} is null payloads remain inline for
     * backward-compatible persistence.
     *
     * @param message message to encode
     * @param writer optional attachment persistence callback
     * @return canonical JSON object
     */
    public static JsonObject toJson(Message message, AttachmentWriter writer) {
        Objects.requireNonNull(message, "message");
        if (message instanceof UserMessage user) {
            return JsonObject.builder()
                    .put("type", "user")
                    .put("content", contentToJson(user.content(), writer))
                    .put("timestamp", user.timestamp().toString())
                    .build();
        }
        if (message instanceof AssistantMessage assistant) {
            return JsonObject.builder()
                    .put("type", "assistant")
                    .put("content", contentToJson(assistant.content(), writer))
                    .put("api", assistant.api())
                    .put("provider", assistant.provider())
                    .put("model", assistant.model())
                    .put("responseId", nullable(assistant.responseId()))
                    .put("usage", usageToJson(assistant.usage()))
                    .put("stopReason", assistant.stopReason().name())
                    .put("errorMessage", nullable(assistant.errorMessage()))
                    .put("timestamp", assistant.timestamp().toString())
                    .put("duration", assistant.duration().toString())
                    .build();
        }
        if (message instanceof ToolResultMessage result) {
            return JsonObject.builder()
                    .put("type", "tool-result")
                    .put("toolCallId", result.toolCallId())
                    .put("toolName", result.toolName())
                    .put("content", contentToJson(result.content(), writer))
                    .put("isError", result.isError())
                    .put("timestamp", result.timestamp().toString())
                    .put("duration", result.duration().toString())
                    .build();
        }
        if (message instanceof SystemMessage system) {
            JsonObject.Builder sections = JsonObject.builder();
            system.sections().forEach((name, value) -> sections.put(name, nullable(value)));
            return JsonObject.builder()
                    .put("type", "system")
                    .put("content", system.content())
                    .put("sections", sections.build())
                    .put("timestamp", system.timestamp().toString())
                    .build();
        }
        throw JaException.protocolError("Unsupported message type: " + message.getClass().getName());
    }

    /** Decodes a persisted message with inline attachments and translates malformed data into a protocol failure. */
    public static Message fromJson(JsonValue value) {
        return fromJson(value, null);
    }

    /**
     * Decodes a persisted message, materializing attachment references through the supplied resolver.
     *
     * <p>Inline {@code image} and {@code document} blocks remain directly decodable for backward
     * compatibility. Encountering an {@code attachment} reference without a resolver fails fast
     * instead of silently dropping payload data.
     *
     * @param value persisted message JSON
     * @param resolver optional attachment resolver for {@code type=attachment} blocks
     * @return decoded message
     */
    public static Message fromJson(JsonValue value, AttachmentResolver resolver) {
        try {
            JsonObject object = requireObject(value, "message");
            String type = requiredString(object, "type");
            return switch (type) {
                case "user" -> new UserMessage(
                        contentFromJson(requiredArray(object, "content"), resolver),
                        Instant.parse(requiredString(object, "timestamp")));
                case "assistant" -> decodeAssistant(object, resolver);
                case "tool-result" -> new ToolResultMessage(
                        requiredString(object, "toolCallId"),
                        requiredString(object, "toolName"),
                        contentFromJson(requiredArray(object, "content"), resolver),
                        requiredBoolean(object, "isError"),
                        Instant.parse(requiredString(object, "timestamp")),
                        Duration.parse(requiredString(object, "duration")));
                case "system" -> decodeSystem(object);
                default -> throw JaException.protocolError("Unknown persisted message type: " + type);
            };
        } catch (JaException error) {
            throw error;
        } catch (RuntimeException error) {
            throw JaException.protocolError("Invalid persisted message: " + error.getMessage(), error);
        }
    }

    /** Decodes assistant metadata and usage while retaining nullable provider fields. */
    private static AssistantMessage decodeAssistant(JsonObject object, AttachmentResolver resolver) {
        return new AssistantMessage(
                contentFromJson(requiredArray(object, "content"), resolver),
                requiredString(object, "api"),
                requiredString(object, "provider"),
                requiredString(object, "model"),
                nullableString(object, "responseId"),
                usageFromJson(requireObject(object.get("usage"), "usage")),
                StopReason.valueOf(requiredString(object, "stopReason")),
                nullableString(object, "errorMessage"),
                Instant.parse(requiredString(object, "timestamp")),
                Duration.parse(requiredString(object, "duration")));
    }

    /** Decodes ordered system sections, preserving explicit null removal markers. */
    private static SystemMessage decodeSystem(JsonObject object) {
        Map<String, String> sections = new LinkedHashMap<>();
        requireObject(object.get("sections"), "sections")
                .fields()
                .forEach((name, value) -> sections.put(name, nullableStringValue(value)));
        return new SystemMessage(
                requiredString(object, "content"),
                sections,
                Instant.parse(requiredString(object, "timestamp")));
    }

    /** Encodes all content blocks in their original order, optionally externalizing attachments. */
    private static JsonArray contentToJson(List<ContentBlock> content, AttachmentWriter writer) {
        List<JsonValue> values = new ArrayList<>();
        for (ContentBlock block : content) {
            if (block instanceof TextContent text) {
                values.add(JsonObject.builder()
                        .put("type", "text")
                        .put("text", text.text())
                        .put("textSignature", nullable(text.textSignature()))
                        .build());
            } else if (block instanceof ThinkingContent thinking) {
                values.add(JsonObject.builder()
                        .put("type", "thinking")
                        .put("thinking", thinking.thinking())
                        .put("thinkingSignature", nullable(thinking.thinkingSignature()))
                        .put("redacted", thinking.redacted())
                        .build());
            } else if (block instanceof AttachmentContent attachment) {
                if (writer != null) {
                    AttachmentRef reference = writer.write(attachment);
                    if (reference == null) {
                        throw JaException.protocolError("AttachmentWriter returned null reference");
                    }
                    values.add(attachmentRefToJson(reference));
                } else if (attachment instanceof ImageContent image) {
                    values.add(JsonObject.builder()
                            .put("type", "image")
                            .put("base64Data", image.base64Data())
                            .put("mimeType", image.mimeType())
                            .build());
                } else if (attachment instanceof DocumentContent document) {
                    values.add(JsonObject.builder()
                            .put("type", "document")
                            .put("base64Data", document.base64Data())
                            .put("mimeType", document.mimeType())
                            .put("fileName", document.fileName())
                            .build());
                } else {
                    throw JaException.protocolError(
                            "Unsupported attachment type: " + attachment.getClass().getName());
                }
            } else if (block instanceof ToolCall call) {
                JsonObject.Builder callObject = JsonObject.builder()
                        .put("type", "tool-call")
                        .put("id", call.id())
                        .put("name", call.name())
                        .put("arguments", call.arguments())
                        .put("argumentsError", nullable(call.argumentsError()));
                if (call.thoughtSignature() != null) {
                    callObject.put("thoughtSignature", call.thoughtSignature());
                }
                values.add(callObject.build());
            } else {
                throw JaException.protocolError("Unsupported content type: " + block.getClass().getName());
            }
        }
        return JsonArray.of(values);
    }

    /** Decodes content blocks at the persistence trust boundary, resolving external references when needed. */
    private static List<ContentBlock> contentFromJson(JsonArray array, AttachmentResolver resolver) {
        List<ContentBlock> content = new ArrayList<>();
        for (JsonValue value : array.values()) {
            JsonObject object = requireObject(value, "content block");
            String type = requiredString(object, "type");
            switch (type) {
                case "text" -> content.add(new TextContent(
                        requiredString(object, "text"), nullableString(object, "textSignature")));
                case "thinking" -> content.add(new ThinkingContent(
                        requiredString(object, "thinking"),
                        nullableString(object, "thinkingSignature"),
                        requiredBoolean(object, "redacted")));
                case "image" -> content.add(new ImageContent(
                        requiredString(object, "base64Data"), requiredString(object, "mimeType")));
                case "document" -> content.add(new DocumentContent(
                        requiredString(object, "base64Data"),
                        requiredString(object, "mimeType"),
                        requiredString(object, "fileName")));
                case "attachment" -> {
                    AttachmentRef reference = attachmentRefFromJson(object);
                    if (resolver == null) {
                        throw JaException.protocolError(
                                "AttachmentResolver is required to materialize attachment reference: "
                                        + reference.attachmentId());
                    }
                    AttachmentContent resolved = resolver.resolve(reference);
                    if (resolved == null) {
                        throw JaException.protocolError(
                                "AttachmentResolver returned null for attachment reference: "
                                        + reference.attachmentId());
                    }
                    content.add(resolved);
                }
                case "tool-call" -> content.add(new ToolCall(
                        requiredString(object, "id"),
                        requiredString(object, "name"),
                        requireObject(object.get("arguments"), "arguments"),
                        nullableString(object, "argumentsError"),
                        nullableString(object, "thoughtSignature")));
                default -> throw JaException.protocolError("Unknown persisted content type: " + type);
            }
        }
        return List.copyOf(content);
    }

    /**
     * Extracts attachment metadata references from persisted message JSON without loading payloads.
     *
     * <p>Only {@code type=attachment} blocks contribute references; inline legacy blocks are ignored
     * because they carry no durable attachment identity. Results preserve content-block order.
     *
     * @param messageJson persisted message JSON
     * @return immutable attachment references in encounter order
     */
    public static List<AttachmentRef> extractAttachmentRefs(JsonValue messageJson) {
        if (!(messageJson instanceof JsonObject object)) {
            throw JaException.protocolError("Expected message JSON object");
        }
        JsonValue content = object.get("content");
        if (content == null || content instanceof JsonNull || content instanceof JsonString) {
            return List.of();
        }
        if (!(content instanceof JsonArray array)) {
            throw JaException.protocolError("Expected message content array");
        }
        List<AttachmentRef> references = new ArrayList<>();
        for (JsonValue value : array.values()) {
            JsonObject block = requireObject(value, "content block");
            String type = requiredString(block, "type");
            if ("attachment".equals(type)) {
                references.add(attachmentRefFromJson(block));
            }
        }
        return List.copyOf(references);
    }

    /** Encodes one durable attachment reference into canonical persisted JSON. */
    private static JsonObject attachmentRefToJson(AttachmentRef reference) {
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

    /** Decodes and validates one durable attachment reference without resolving binary content. */
    private static AttachmentRef attachmentRefFromJson(JsonObject object) {
        try {
            String modalityName = requiredString(object, "modality");
            MediaModality modality;
            try {
                modality = MediaModality.valueOf(modalityName);
            } catch (IllegalArgumentException error) {
                throw JaException.protocolError("Unknown attachment modality: " + modalityName, error);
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
            throw JaException.protocolError("Invalid attachment reference: " + error.getMessage(), error);
        }
    }

    /** Encodes all usage components, including subset accounting fields. */
    public static JsonObject usageToJson(Usage usage) {
        Objects.requireNonNull(usage, "usage");
        return JsonObject.builder()
                .put("inputTokens", usage.inputTokens())
                .put("outputTokens", usage.outputTokens())
                .put("cacheReadTokens", usage.cacheReadTokens())
                .put("cacheWriteTokens", usage.cacheWriteTokens())
                .put("reasoningTokens", usage.reasoningTokens())
                .put("totalTokens", usage.totalTokens())
                .build();
    }

    /** Decodes exact non-negative usage values. */
    public static Usage usageFromJson(JsonObject object) {
        Objects.requireNonNull(object, "usage");
        return new Usage(
                requiredLong(object, "inputTokens"),
                requiredLong(object, "outputTokens"),
                requiredLong(object, "cacheReadTokens"),
                requiredLong(object, "cacheWriteTokens"),
                requiredLong(object, "reasoningTokens"),
                requiredLong(object, "totalTokens"));
    }

    /** Converts a nullable Java string to a JSON string or explicit JSON null. */
    private static JsonValue nullable(String value) {
        return value == null ? JsonNull.INSTANCE : new JsonString(value);
    }

    /** Reads a required string or throws a persistence-format error. */
    private static String requiredString(JsonObject object, String name) {
        if (!(object.get(name) instanceof JsonString string)) {
            throw JaException.protocolError("Expected string field: " + name);
        }
        return string.value();
    }

    /** Reads a nullable string while rejecting other JSON types. */
    private static String nullableString(JsonObject object, String name) {
        return nullableStringValue(object.get(name));
    }

    /** Reads a nullable string value while rejecting other JSON types. */
    private static String nullableStringValue(JsonValue value) {
        if (value == null || value instanceof JsonNull) {
            return null;
        }
        if (value instanceof JsonString string) {
            return string.value();
        }
        throw JaException.protocolError("Expected nullable string field");
    }

    /** Reads a required object value. */
    private static JsonObject requireObject(JsonValue value, String name) {
        if (!(value instanceof JsonObject object)) {
            throw JaException.protocolError("Expected object field: " + name);
        }
        return object;
    }

    /** Reads a required array value. */
    private static JsonArray requiredArray(JsonObject object, String name) {
        if (!(object.get(name) instanceof JsonArray array)) {
            throw JaException.protocolError("Expected array field: " + name);
        }
        return array;
    }

    /** Reads a required boolean value. */
    private static boolean requiredBoolean(JsonObject object, String name) {
        if (!(object.get(name) instanceof JsonBoolean bool)) {
            throw JaException.protocolError("Expected boolean field: " + name);
        }
        return bool.value();
    }

    /** Reads an exact long value without silently truncating decimals. */
    private static long requiredLong(JsonObject object, String name) {
        if (!(object.get(name) instanceof JsonNumber number)) {
            throw JaException.protocolError("Expected numeric field: " + name);
        }
        return number.value().longValueExact();
    }
}
