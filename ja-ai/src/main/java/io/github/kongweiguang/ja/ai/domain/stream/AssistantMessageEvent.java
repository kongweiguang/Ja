/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.stream;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.StopReason;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import java.util.Objects;

/**
 * Ordered assistant streaming protocol; every update carries an immutable partial snapshot.
 *
 * @author kongweiguang
 */
public sealed interface AssistantMessageEvent {
    /** Validates a non-negative content index for nested event records. */
    static void requireContentIndex(int contentIndex) {
        if (contentIndex < 0) {
            throw new IllegalArgumentException("contentIndex cannot be negative");
        }
    }

    /** Starts one logical assistant response. */
    record Start(AssistantMessage partial) implements AssistantMessageEvent {
        public Start {
            Objects.requireNonNull(partial, "partial");
        }
    }

    /** Starts a text block. */
    record TextStart(int contentIndex, AssistantMessage partial) implements AssistantMessageEvent {
        public TextStart {
            requireContentIndex(contentIndex);
            Objects.requireNonNull(partial, "partial");
        }
    }

    /** Appends a text delta. */
    record TextDelta(int contentIndex, String delta, AssistantMessage partial)
            implements AssistantMessageEvent {
        public TextDelta {
            requireContentIndex(contentIndex);
            Objects.requireNonNull(delta, "delta");
            Objects.requireNonNull(partial, "partial");
        }
    }

    /** Completes a text block with its authoritative content. */
    record TextEnd(int contentIndex, String content, AssistantMessage partial)
            implements AssistantMessageEvent {
        public TextEnd {
            requireContentIndex(contentIndex);
            Objects.requireNonNull(content, "content");
            Objects.requireNonNull(partial, "partial");
        }
    }

    /** Starts a reasoning block. */
    record ThinkingStart(int contentIndex, AssistantMessage partial) implements AssistantMessageEvent {
        public ThinkingStart {
            requireContentIndex(contentIndex);
            Objects.requireNonNull(partial, "partial");
        }
    }

    /** Appends a reasoning delta. */
    record ThinkingDelta(int contentIndex, String delta, AssistantMessage partial)
            implements AssistantMessageEvent {
        public ThinkingDelta {
            requireContentIndex(contentIndex);
            Objects.requireNonNull(delta, "delta");
            Objects.requireNonNull(partial, "partial");
        }
    }

    /** Completes a reasoning block. */
    record ThinkingEnd(int contentIndex, String content, AssistantMessage partial)
            implements AssistantMessageEvent {
        public ThinkingEnd {
            requireContentIndex(contentIndex);
            Objects.requireNonNull(content, "content");
            Objects.requireNonNull(partial, "partial");
        }
    }

    /** Starts a tool call and identifies its content position. */
    record ToolCallStart(
            int contentIndex, String toolCallId, String toolName, AssistantMessage partial)
            implements AssistantMessageEvent {
        public ToolCallStart {
            requireContentIndex(contentIndex);
            Objects.requireNonNull(toolCallId, "toolCallId");
            Objects.requireNonNull(toolName, "toolName");
            Objects.requireNonNull(partial, "partial");
        }
    }

    /** Appends raw JSON argument text without prematurely parsing a fragment. */
    record ToolCallDelta(int contentIndex, String delta, AssistantMessage partial)
            implements AssistantMessageEvent {
        public ToolCallDelta {
            requireContentIndex(contentIndex);
            Objects.requireNonNull(delta, "delta");
            Objects.requireNonNull(partial, "partial");
        }
    }

    /** Completes a tool call with parsed arguments or an explicit arguments error. */
    record ToolCallEnd(int contentIndex, ToolCall toolCall, AssistantMessage partial)
            implements AssistantMessageEvent {
        public ToolCallEnd {
            requireContentIndex(contentIndex);
            Objects.requireNonNull(toolCall, "toolCall");
            Objects.requireNonNull(partial, "partial");
        }
    }

    /** Successfully terminates the response. */
    record Done(StopReason reason, AssistantMessage message) implements AssistantMessageEvent {
        public Done {
            Objects.requireNonNull(reason, "reason");
            Objects.requireNonNull(message, "message");
        }
    }

    /** Terminates the response with both a displayable message and structured cause. */
    record Error(StopReason reason, AssistantMessage errorMessage, JaException cause)
            implements AssistantMessageEvent {
        public Error {
            Objects.requireNonNull(reason, "reason");
            Objects.requireNonNull(errorMessage, "errorMessage");
            Objects.requireNonNull(cause, "cause");
        }
    }
}
