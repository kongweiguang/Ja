/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.context;

import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.ContentBlock;
import io.github.kongweiguang.ja.ai.domain.model.ImageContent;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.SystemMessage;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.ThinkingContent;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Deterministic Unicode-aware estimator: about four ASCII characters or one multibyte character per token.
 *
 * @author kongweiguang
 */
public final class DefaultTokenEstimator implements TokenEstimator {
    private static final long MESSAGE_OVERHEAD = 4L;
    private static final long BLOCK_OVERHEAD = 2L;
    private static final long TOOL_CALL_OVERHEAD = 6L;

    /** Creates a stateless estimator. */
    public DefaultTokenEstimator() {
    }

    /** Estimates weighted code points with ceiling division and no provider-specific tokenizer. */
    @Override
    public long estimateText(String text) {
        Objects.requireNonNull(text, "text");
        long weightedCharacters = 0L;
        for (int offset = 0; offset < text.length();) {
            int codePoint = text.codePointAt(offset);
            weightedCharacters = Math.addExact(weightedCharacters, codePoint < 128 ? 1L : 4L);
            offset += Character.charCount(codePoint);
        }
        return (weightedCharacters + 3L) / 4L;
    }

    /** Includes message, block, tool-call, argument, and system-section overhead. */
    @Override
    public long estimate(Message message) {
        Objects.requireNonNull(message, "message");
        long tokens = MESSAGE_OVERHEAD;
        if (message instanceof UserMessage user) {
            return tokens + estimateContent(user.content());
        }
        if (message instanceof AssistantMessage assistant) {
            return tokens + estimateContent(assistant.content());
        }
        if (message instanceof ToolResultMessage result) {
            return tokens + estimateText(result.toolCallId()) + estimateText(result.toolName())
                    + estimateContent(result.content());
        }
        if (message instanceof SystemMessage system) {
            tokens += estimateText(system.content());
            for (Map.Entry<String, String> section : system.sections().entrySet()) {
                tokens += estimateText(section.getKey());
                if (section.getValue() != null) {
                    tokens += estimateText(section.getValue());
                }
            }
            return tokens;
        }
        return tokens + estimateText(message.toString());
    }

    /** Estimates every content variant, including malformed tool calls which still consume context. */
    private long estimateContent(List<ContentBlock> content) {
        long tokens = 0L;
        for (ContentBlock block : content) {
            tokens += BLOCK_OVERHEAD;
            if (block instanceof TextContent text) {
                tokens += estimateText(text.text());
            } else if (block instanceof ThinkingContent thinking) {
                tokens += estimateText(thinking.thinking());
            } else if (block instanceof ImageContent image) {
                tokens += estimateText(image.base64Data()) + estimateText(image.mimeType());
            } else if (block instanceof ToolCall call) {
                tokens += TOOL_CALL_OVERHEAD + estimateText(call.id()) + estimateText(call.name())
                        + estimateText(call.arguments().toString());
                if (call.argumentsError() != null) {
                    tokens += estimateText(call.argumentsError());
                }
            }
        }
        return tokens;
    }
}
