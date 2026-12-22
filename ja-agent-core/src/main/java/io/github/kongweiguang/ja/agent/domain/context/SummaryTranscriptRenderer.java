/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.context;

import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonBoolean;
import io.github.kongweiguang.ja.ai.domain.json.JsonNull;
import io.github.kongweiguang.ja.ai.domain.json.JsonNumber;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.ContentBlock;
import io.github.kongweiguang.ja.ai.domain.model.DocumentContent;
import io.github.kongweiguang.ja.ai.domain.model.ImageContent;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.SystemMessage;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import java.util.List;
import java.util.Objects;

/**
 * Deterministic transcript formatter for summarization inputs that omits thinking and opaque signatures.
 *
 * <p>Bounding tool arguments and results with code-point-safe head/tail slicing preserves key names,
 * errors, and trailing diagnostics without letting single large tool payloads crowd out other turns.
 *
 * @author kongweiguang
 */
public final class SummaryTranscriptRenderer {
    /** Maximum serialized characters retained per tool call argument object. */
    public static final int MAX_TOOL_ARGS_CHARS = 500;
    /** Maximum text characters retained per tool result message. */
    public static final int MAX_TOOL_RESULT_CHARS = 2_000;

    private static final double HEAD_RATIO = 0.6;

    /** Utility class; never instantiated. */
    private SummaryTranscriptRenderer() {
    }

    /** Renders an ordered list of messages into a line-oriented summary transcript. */
    public static String render(List<Message> messages) {
        Objects.requireNonNull(messages, "messages");
        StringBuilder transcript = new StringBuilder();
        for (Message message : messages) {
            String rendered = renderMessage(message);
            if (rendered.isEmpty()) {
                continue;
            }
            if (!transcript.isEmpty()) {
                transcript.append('\n');
            }
            transcript.append(rendered);
        }
        return transcript.toString();
    }

    /**
     * Renders one message with role labels, tool metadata, and attachment markers while excluding
     * {@code ThinkingContent}, opaque signatures, and raw base64 payloads.
     */
    public static String renderMessage(Message message) {
        Objects.requireNonNull(message, "message");
        if (message instanceof UserMessage user) {
            return renderUserMessage(user);
        }
        if (message instanceof AssistantMessage assistant) {
            return renderAssistantMessage(assistant);
        }
        if (message instanceof ToolResultMessage result) {
            return renderToolResult(result);
        }
        if (message instanceof SystemMessage system) {
            return "[System]: " + system.content();
        }
        return "";
    }

    /** Formats a user message with concatenated text and safe attachment markers. */
    private static String renderUserMessage(UserMessage user) {
        StringBuilder line = new StringBuilder();
        String text = concatText(user.content());
        String markers = attachmentMarkers(user.content());
        if (!text.isEmpty() || markers.isEmpty()) {
            line.append("[User]: ").append(text);
        }
        if (!markers.isEmpty()) {
            if (!line.isEmpty()) {
                line.append(' ');
            } else {
                line.append("[User]: ");
            }
            line.append(markers);
        }
        return line.toString();
    }

    /** Formats assistant visible text and every tool call while stripping thinking blocks. */
    private static String renderAssistantMessage(AssistantMessage assistant) {
        StringBuilder out = new StringBuilder();
        String text = assistant.text();
        if (!text.isBlank()) {
            out.append("[Assistant]: ").append(text);
        }
        for (ToolCall call : assistant.toolCalls()) {
            if (!out.isEmpty()) {
                out.append('\n');
            }
            out.append("[Assistant Tool Call]: ").append(call.name()).append('(');
            if (call.hasArgumentsError()) {
                out.append("[invalid arguments]");
            } else {
                out.append(truncateHeadTail(formatJson(call.arguments()), MAX_TOOL_ARGS_CHARS));
            }
            out.append(')');
        }
        return out.toString();
    }

    /** Formats a tool result with explicit OK/ERROR status and bounded head/tail body. */
    private static String renderToolResult(ToolResultMessage result) {
        String status = result.isError() ? "ERROR" : "OK";
        String body = truncateHeadTail(concatText(result.content()), MAX_TOOL_RESULT_CHARS);
        String markers = attachmentMarkers(result.content());
        StringBuilder out = new StringBuilder();
        out.append("[Tool Result | ")
                .append(safeMarkerText(result.toolName()))
                .append(" | ")
                .append(status)
                .append("]: ")
                .append(body);
        if (!markers.isEmpty()) {
            if (!body.isEmpty()) {
                out.append(' ');
            }
            out.append(markers);
        }
        return out.toString();
    }

    /** Concatenates visible text blocks in encounter order. */
    static String concatText(List<ContentBlock> content) {
        StringBuilder text = new StringBuilder();
        for (ContentBlock block : content) {
            if (block instanceof TextContent textContent) {
                text.append(textContent.text());
            }
        }
        return text.toString();
    }

    /** Produces bounded non-sensitive markers for inline image and document attachments. */
    private static String attachmentMarkers(List<ContentBlock> content) {
        StringBuilder markers = new StringBuilder();
        for (ContentBlock block : content) {
            String marker = null;
            if (block instanceof DocumentContent doc) {
                long sizeBytes = doc.base64Data().length() * 3L / 4L;
                marker = "[Attachment: "
                        + safeMarkerText(doc.mimeType())
                        + ", "
                        + safeMarkerText(doc.fileName())
                        + ", "
                        + sizeBytes
                        + " bytes]";
            } else if (block instanceof ImageContent image) {
                long sizeBytes = image.base64Data().length() * 3L / 4L;
                marker = "[Attachment: "
                        + safeMarkerText(image.mimeType())
                        + ", "
                        + sizeBytes
                        + " bytes]";
            }
            if (marker != null) {
                if (!markers.isEmpty()) {
                    markers.append(' ');
                }
                markers.append(marker);
            }
        }
        return markers.toString();
    }

    /**
     * Truncates text to approximately {@code maxChars} using a 60/40 head/tail split without
     * splitting UTF-16 surrogate pairs.
     */
    static String truncateHeadTail(String text, int maxChars) {
        Objects.requireNonNull(text, "text");
        if (maxChars <= 0) {
            return "";
        }
        if (text.length() <= maxChars) {
            return text;
        }
        int headTarget = Math.max(0, (int) Math.ceil(maxChars * HEAD_RATIO));
        int tailTarget = Math.max(0, maxChars - headTarget);
        int headEnd = clampCodePointBoundaryBackward(text, headTarget);
        int tailStart = clampCodePointBoundaryForward(text, text.length() - tailTarget);
        if (tailStart < headEnd) {
            tailStart = headEnd;
        }
        int omitted = tailStart - headEnd;
        if (omitted <= 0) {
            return text;
        }
        String marker = " ... [" + omitted + " chars omitted] ... ";
        if (marker.length() >= omitted) {
            return text;
        }
        return text.substring(0, headEnd) + marker + text.substring(tailStart);
    }

    /** Truncates text strictly from the tail, keeping the newest characters safely on code points. */
    static String truncateTail(String text, int maxChars) {
        Objects.requireNonNull(text, "text");
        if (maxChars <= 0) {
            return "";
        }
        if (text.length() <= maxChars) {
            return text;
        }
        String prefix = "[...]\n";
        int bodyLimit = Math.max(0, maxChars - prefix.length());
        int start = clampCodePointBoundaryForward(text, text.length() - bodyLimit);
        return prefix + text.substring(start);
    }

    /** Truncates text strictly from the head without splitting UTF-16 surrogate pairs. */
    static String truncateHead(String text, int maxChars) {
        Objects.requireNonNull(text, "text");
        if (maxChars <= 0) {
            return "";
        }
        if (text.length() <= maxChars) {
            return text;
        }
        int bodyLimit = Math.max(0, maxChars - 1);
        int end = clampCodePointBoundaryBackward(text, bodyLimit);
        return text.substring(0, end) + "…";
    }

    /** Steps back one char if {@code index} lands in the middle of a surrogate pair. */
    static int clampCodePointBoundaryBackward(String text, int index) {
        int clamped = Math.max(0, Math.min(index, text.length()));
        if (clamped > 0
                && clamped < text.length()
                && Character.isLowSurrogate(text.charAt(clamped))
                && Character.isHighSurrogate(text.charAt(clamped - 1))) {
            return clamped - 1;
        }
        return clamped;
    }

    /** Steps forward one char if {@code index} lands in the middle of a surrogate pair. */
    static int clampCodePointBoundaryForward(String text, int index) {
        int clamped = Math.max(0, Math.min(index, text.length()));
        if (clamped > 0
                && clamped < text.length()
                && Character.isLowSurrogate(text.charAt(clamped))
                && Character.isHighSurrogate(text.charAt(clamped - 1))) {
            return clamped + 1;
        }
        return clamped;
    }

    /** Replaces ISO control characters so marker metadata cannot corrupt transcript lines. */
    private static String safeMarkerText(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        StringBuilder sanitized = new StringBuilder(text.length());
        for (int index = 0; index < text.length(); index++) {
            char character = text.charAt(index);
            sanitized.append(Character.isISOControl(character) ? '?' : character);
        }
        return sanitized.toString();
    }

    /** Renders a domain JSON value as compact JSON without relying on record {@code toString()}. */
    static String formatJson(JsonValue value) {
        StringBuilder out = new StringBuilder();
        appendJson(out, value);
        return out.toString();
    }

    /** Recursively appends compact JSON representation for any {@link JsonValue} subtype. */
    private static void appendJson(StringBuilder out, JsonValue value) {
        if (value == null || value instanceof JsonNull) {
            out.append("null");
        } else if (value instanceof JsonBoolean bool) {
            out.append(bool.value());
        } else if (value instanceof JsonNumber number) {
            out.append(number.value().toPlainString());
        } else if (value instanceof JsonString string) {
            appendJsonString(out, string.value());
        } else if (value instanceof JsonArray array) {
            out.append('[');
            boolean first = true;
            for (JsonValue item : array.values()) {
                if (!first) {
                    out.append(',');
                }
                first = false;
                appendJson(out, item);
            }
            out.append(']');
        } else if (value instanceof JsonObject object) {
            out.append('{');
            boolean first = true;
            for (var entry : object.fields().entrySet()) {
                if (!first) {
                    out.append(',');
                }
                first = false;
                appendJsonString(out, entry.getKey());
                out.append(':');
                appendJson(out, entry.getValue());
            }
            out.append('}');
        }
    }

    /** Escapes a JSON string literal so quotes and control characters remain valid. */
    private static void appendJsonString(StringBuilder out, String text) {
        out.append('"');
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            switch (ch) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (ch < 0x20) {
                        out.append(String.format("\\u%04x", (int) ch));
                    } else {
                        out.append(ch);
                    }
                }
            }
        }
        out.append('"');
    }
}
