/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.tool;

import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import io.github.kongweiguang.ja.ai.domain.model.AttachmentContent;
import io.github.kongweiguang.ja.ai.domain.model.ContentBlock;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.ThinkingContent;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Bounded UTF-8 head/tail projector which preserves both ends of large diagnostic output.
 *
 * @author kongweiguang
 */
public final class DefaultToolOutputProjector implements ToolOutputProjector {
    /** Default maximum model-facing UTF-8 output size: 64 KiB. */
    public static final int DEFAULT_MAX_BYTES = 64 * 1024;
    /** Default maximum model-facing line count. */
    public static final int DEFAULT_MAX_LINES = 2000;
    /** Smallest custom byte bound which can always contain the truncation summary and separators. */
    private static final int MIN_CUSTOM_MAX_BYTES = 256;

    private final int maxBytes;
    private final int maxLines;

    /** Creates the default 64 KiB and 2000-line protection boundary. */
    public DefaultToolOutputProjector() {
        this(DEFAULT_MAX_BYTES, DEFAULT_MAX_LINES);
    }

    /** Creates a custom boundary, primarily for embedded runtimes and deterministic boundary tests. */
    public DefaultToolOutputProjector(int maxBytes, int maxLines) {
        if (maxBytes < MIN_CUSTOM_MAX_BYTES || maxLines < 3) {
            throw new IllegalArgumentException(
                    "maxBytes must be at least " + MIN_CUSTOM_MAX_BYTES + " and maxLines must be at least 3");
        }
        this.maxBytes = maxBytes;
        this.maxLines = maxLines;
    }

    /**
     * Crops only when required and only when the tool explicitly remains prunable.
     *
     * <p>The summary is included inside the byte budget, and all cropping respects UTF-8 code-point
     * boundaries so Windows and multilingual output never ends with a malformed partial character.
     */
    @Override
    public ToolResult project(ToolCallContext context, AgentTool tool, ToolResult result) {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(tool, "tool");
        Objects.requireNonNull(result, "result");
        String original = flatten(result.content());
        int originalBytes = utf8Length(original);
        int originalLines = lineCount(original);
        boolean byteExceeded = originalBytes > maxBytes;
        boolean lineExceeded = originalLines > maxLines;
        if ((!byteExceeded && !lineExceeded) || !tool.flags().prunable()) {
            return result;
        }
        String reason = byteExceeded && lineExceeded
                ? "BYTE_AND_LINE_LIMIT"
                : byteExceeded ? "BYTE_LIMIT" : "LINE_LIMIT";
        String summary = "[tool output truncated: originalBytes=" + originalBytes
                + ", originalLines=" + originalLines + ", reason=" + reason + "]";
        CroppedText cropped = crop(original, summary, byteExceeded, lineExceeded);
        String projected = cropped.head() + "\n" + summary + "\n" + cropped.tail();
        JsonObject truncation = JsonObject.builder()
                .put("originalBytes", originalBytes)
                .put("originalLines", originalLines)
                .put("reason", reason)
                .put("headBytes", utf8Length(cropped.head()))
                .put("tailBytes", utf8Length(cropped.tail()))
                .build();
        return new ToolResult(
                withCroppedText(result.content(), projected),
                detailsWithTruncation(result.details(), truncation),
                result.isError(),
                result.terminate(),
                result.duration());
    }

    /** Selects disjoint head and tail regions while reserving space for the summary and separators. */
    private CroppedText crop(String original, String summary, boolean byteExceeded, boolean lineExceeded) {
        int contentByteBudget = Math.max(0, maxBytes - utf8Length(summary) - 2);
        if (lineExceeded) {
            int contentLineBudget = Math.max(1, maxLines - 3);
            List<String> lines = Arrays.asList(original.split("\\R", -1));
            int headLineCount = contentLineBudget / 2;
            int tailLineCount = contentLineBudget - headLineCount;
            String head = String.join("\n", lines.subList(0, headLineCount));
            String tail = tailLineCount == 0
                    ? ""
                    : String.join("\n", lines.subList(lines.size() - tailLineCount, lines.size()));
            if (utf8Length(head) + utf8Length(tail) > contentByteBudget) {
                int headByteBudget = contentByteBudget / 2;
                return new CroppedText(
                        utf8Prefix(head, headByteBudget),
                        utf8Suffix(tail, contentByteBudget - headByteBudget));
            }
            return new CroppedText(head, tail);
        }
        if (byteExceeded) {
            int headByteBudget = contentByteBudget / 2;
            return new CroppedText(
                    utf8Prefix(original, headByteBudget),
                    utf8Suffix(original, contentByteBudget - headByteBudget));
        }
        return new CroppedText(original, "");
    }

    /** Replaces textual blocks with the cropped text while preserving every attachment block verbatim. */
    private static List<ContentBlock> withCroppedText(
            List<ContentBlock> originalContent, String projectedText) {
        List<ContentBlock> projected = new ArrayList<>(originalContent.size() + 1);
        boolean textInserted = false;
        for (ContentBlock block : originalContent) {
            if (block instanceof AttachmentContent) {
                projected.add(block);
                continue;
            }
            if (!textInserted) {
                projected.add(TextContent.of(projectedText));
                textInserted = true;
            }
        }
        if (!textInserted) {
            projected.add(TextContent.of(projectedText));
        }
        return List.copyOf(projected);
    }

    /**
     * Flattens textual blocks only for measurement and exceptional cropping.
     *
     * <p>Binary attachments never enter the measured text so their base64 bodies cannot inflate
     * budgets, leak into logs, or be corrupted into truncated pseudo-text. Small results remain
     * untouched by returning the original instance before this projection is ever built.
     */
    private static String flatten(List<ContentBlock> content) {
        StringBuilder text = new StringBuilder();
        for (ContentBlock block : content) {
            if (block instanceof AttachmentContent) {
                continue;
            }
            String rendered;
            if (block instanceof TextContent textContent) {
                rendered = textContent.text();
            } else if (block instanceof ThinkingContent thinking) {
                rendered = thinking.thinking();
            } else if (block instanceof ToolCall call) {
                rendered = call.name() + ' ' + call.arguments();
            } else {
                continue;
            }
            if (!text.isEmpty()) {
                text.append('\n');
            }
            text.append(rendered);
        }
        return text.toString();
    }

    /** Adds structured truncation telemetry without discarding existing object details. */
    private static JsonValue detailsWithTruncation(JsonValue details, JsonObject truncation) {
        JsonObject.Builder builder = JsonObject.builder();
        if (details instanceof JsonObject object) {
            object.fields().forEach(builder::put);
        } else if (details != null) {
            builder.put("originalDetails", details);
        }
        return builder.put("truncation", truncation).build();
    }

    /** Counts Unicode line breaks consistently with the cropping split. */
    private static int lineCount(String text) {
        return text.split("\\R", -1).length;
    }

    /** Computes exact UTF-8 bytes without allocating an encoded copy. */
    private static int utf8Length(String text) {
        int bytes = 0;
        for (int offset = 0; offset < text.length();) {
            int codePoint = text.codePointAt(offset);
            bytes += utf8Length(codePoint);
            offset += Character.charCount(codePoint);
        }
        return bytes;
    }

    /** Returns the UTF-8 width of one Unicode code point. */
    private static int utf8Length(int codePoint) {
        if (codePoint <= 0x7f) {
            return 1;
        }
        if (codePoint <= 0x7ff) {
            return 2;
        }
        if (codePoint <= 0xffff) {
            return 3;
        }
        return 4;
    }

    /** Takes the longest prefix which fits without splitting a code point. */
    private static String utf8Prefix(String text, int maxBytes) {
        int bytes = 0;
        int end = 0;
        while (end < text.length()) {
            int codePoint = text.codePointAt(end);
            int codePointBytes = utf8Length(codePoint);
            if (bytes + codePointBytes > maxBytes) {
                break;
            }
            bytes += codePointBytes;
            end += Character.charCount(codePoint);
        }
        return text.substring(0, end);
    }

    /** Takes the longest suffix which fits without splitting a code point. */
    private static String utf8Suffix(String text, int maxBytes) {
        int bytes = 0;
        int start = text.length();
        while (start > 0) {
            int codePoint = text.codePointBefore(start);
            int codePointBytes = utf8Length(codePoint);
            if (bytes + codePointBytes > maxBytes) {
                break;
            }
            bytes += codePointBytes;
            start -= Character.charCount(codePoint);
        }
        return text.substring(start);
    }

    /** Immutable head/tail selection. */
    private record CroppedText(String head, String tail) {
    }
}
