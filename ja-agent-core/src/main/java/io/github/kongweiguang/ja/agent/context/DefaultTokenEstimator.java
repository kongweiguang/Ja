/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.context;

import io.github.kongweiguang.ja.agent.output.StructuredOutputJson;
import io.github.kongweiguang.ja.agent.session.attachment.AttachmentRef;
import io.github.kongweiguang.ja.ai.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.model.ContentBlock;
import io.github.kongweiguang.ja.ai.model.DocumentContent;
import io.github.kongweiguang.ja.ai.model.ImageContent;
import io.github.kongweiguang.ja.ai.model.MediaModality;
import io.github.kongweiguang.ja.ai.model.Message;
import io.github.kongweiguang.ja.ai.model.SystemMessage;
import io.github.kongweiguang.ja.ai.model.TextContent;
import io.github.kongweiguang.ja.ai.model.ThinkingContent;
import io.github.kongweiguang.ja.ai.model.ToolCall;
import io.github.kongweiguang.ja.ai.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.model.UserMessage;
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
    private static final long IMAGE_TOKEN_COST = 1024L;
    private static final long MIN_PDF_TOKENS = 256L;
    private static final long MAX_PDF_TOKENS = 16_384L;
    private static final long PDF_BYTES_PER_TOKEN = 512L;
    private static final long MIN_TEXT_DOCUMENT_TOKENS = 16L;
    private static final long TEXT_DOCUMENT_BYTES_PER_TOKEN = 4L;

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
            } else if (block instanceof ImageContent) {
                tokens += IMAGE_TOKEN_COST;
            } else if (block instanceof DocumentContent document) {
                tokens += estimateDocument(document);
            } else if (block instanceof ToolCall call) {
                tokens += TOOL_CALL_OVERHEAD + estimateText(call.id()) + estimateText(call.name())
                        + estimateText(StructuredOutputJson.canonical(call.arguments()));
                if (call.argumentsError() != null) {
                    tokens += estimateText(call.argumentsError());
                }
            }
        }
        return tokens;
    }

    /**
     * Estimates a tool declaration using canonical wire JSON for parameters so schema overhead
     * reflects serialized tokens rather than Java record {@code toString()} output.
     */
    @Override
    public long estimateTool(ToolDefinition definition) {
        Objects.requireNonNull(definition, "definition");
        return Math.addExact(
                estimateText(
                        definition.name()
                                + definition.description()
                                + StructuredOutputJson.canonical(definition.parameters())),
                4L);
    }

    /**
     * Estimates a persisted attachment reference from modality and byte size without loading bytes.
     *
     * <p>Shares the same cost model as inline {@link ImageContent} and {@link DocumentContent}
     * blocks so pre-resolution context accounting matches projected request usage.
     */
    @Override
    public long estimateAttachmentRef(AttachmentRef reference) {
        Objects.requireNonNull(reference, "reference");
        if (reference.modality() == MediaModality.IMAGE) {
            return IMAGE_TOKEN_COST;
        }
        return estimateDocumentBytes(reference.modality(), reference.sizeBytes(), reference.fileName());
    }

    /**
     * Estimates a document from payload length and modality without decoding its base64 body.
     *
     * <p>PDFs receive a bounded page-like budget while text documents approximate decoded UTF-8
     * bytes at four bytes per token plus file-name overhead. Computing decoded length from the
     * encoded string length avoids allocating or decoding large attachment payloads during compaction.
     */
    private long estimateDocument(DocumentContent document) {
        long decodedBytes = document.base64Data().length() * 3L / 4L;
        return estimateDocumentBytes(document.modality(), decodedBytes, document.fileName());
    }

    /** Applies the shared modality-aware byte-to-token budget formula for documents. */
    private long estimateDocumentBytes(MediaModality modality, long sizeBytes, String fileName) {
        if (modality == MediaModality.PDF) {
            long pdfTokens = Math.max(MIN_PDF_TOKENS, sizeBytes / PDF_BYTES_PER_TOKEN);
            return Math.min(MAX_PDF_TOKENS, pdfTokens);
        }
        long bodyTokens = Math.max(MIN_TEXT_DOCUMENT_TOKENS, sizeBytes / TEXT_DOCUMENT_BYTES_PER_TOKEN);
        long fileNameTokens = fileName == null ? 0L : estimateText(fileName);
        return Math.addExact(bodyTokens, fileNameTokens);
    }
}
