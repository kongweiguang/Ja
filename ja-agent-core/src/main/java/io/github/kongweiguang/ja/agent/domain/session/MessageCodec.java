/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.session;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonBoolean;
import io.github.kongweiguang.ja.ai.domain.json.JsonNull;
import io.github.kongweiguang.ja.ai.domain.json.JsonNumber;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.ContentBlock;
import io.github.kongweiguang.ja.ai.domain.model.ImageContent;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.StopReason;
import io.github.kongweiguang.ja.ai.domain.model.SystemMessage;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.ThinkingContent;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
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

    /** Encodes every sealed message and content variant without vendor-specific types. */
    public static JsonObject toJson(Message message) {
        Objects.requireNonNull(message, "message");
        if (message instanceof UserMessage user) {
            return JsonObject.builder()
                    .put("type", "user")
                    .put("content", contentToJson(user.content()))
                    .put("timestamp", user.timestamp().toString())
                    .build();
        }
        if (message instanceof AssistantMessage assistant) {
            return JsonObject.builder()
                    .put("type", "assistant")
                    .put("content", contentToJson(assistant.content()))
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
                    .put("content", contentToJson(result.content()))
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

    /** Decodes a persisted message and translates malformed data into a protocol failure. */
    public static Message fromJson(JsonValue value) {
        try {
            JsonObject object = requireObject(value, "message");
            String type = requiredString(object, "type");
            return switch (type) {
                case "user" -> new UserMessage(
                        contentFromJson(requiredArray(object, "content")),
                        Instant.parse(requiredString(object, "timestamp")));
                case "assistant" -> decodeAssistant(object);
                case "tool-result" -> new ToolResultMessage(
                        requiredString(object, "toolCallId"),
                        requiredString(object, "toolName"),
                        contentFromJson(requiredArray(object, "content")),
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
    private static AssistantMessage decodeAssistant(JsonObject object) {
        return new AssistantMessage(
                contentFromJson(requiredArray(object, "content")),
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

    /** Encodes all content blocks in their original order. */
    private static JsonArray contentToJson(List<ContentBlock> content) {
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
            } else if (block instanceof ImageContent image) {
                values.add(JsonObject.builder()
                        .put("type", "image")
                        .put("base64Data", image.base64Data())
                        .put("mimeType", image.mimeType())
                        .build());
            } else if (block instanceof ToolCall call) {
                values.add(JsonObject.builder()
                        .put("type", "tool-call")
                        .put("id", call.id())
                        .put("name", call.name())
                        .put("arguments", call.arguments())
                        .put("argumentsError", nullable(call.argumentsError()))
                        .build());
            } else {
                throw JaException.protocolError("Unsupported content type: " + block.getClass().getName());
            }
        }
        return JsonArray.of(values);
    }

    /** Decodes content blocks at the persistence trust boundary. */
    private static List<ContentBlock> contentFromJson(JsonArray array) {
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
                case "tool-call" -> content.add(new ToolCall(
                        requiredString(object, "id"),
                        requiredString(object, "name"),
                        requireObject(object.get("arguments"), "arguments"),
                        nullableString(object, "argumentsError")));
                default -> throw JaException.protocolError("Unknown persisted content type: " + type);
            }
        }
        return List.copyOf(content);
    }

    /** Encodes all usage components, including subset accounting fields. */
    private static JsonObject usageToJson(Usage usage) {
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
    private static Usage usageFromJson(JsonObject object) {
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
