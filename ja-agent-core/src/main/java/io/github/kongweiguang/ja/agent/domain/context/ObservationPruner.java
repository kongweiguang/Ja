/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.context;

import io.github.kongweiguang.ja.ai.domain.model.ContentBlock;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Tier 1 stateless request-local pruner that deterministically masks stale large tool outputs.
 *
 * <p>Never mutates persisted session history; keeps the newest {@code protectedToolTokens} of tool
 * results verbatim so the active working set remains intact while older oversized observations are
 * replaced with code-point-safe head/tail previews to stabilize prompt caches and token budgets.
 *
 * @author kongweiguang
 */
public final class ObservationPruner {
    /** Default preview character budget preserved for pruned historical tool outputs. */
    public static final int DEFAULT_MAX_PREVIEW_CHARS = 1_200;

    private static final double HEAD_RATIO = 0.6;

    /**
     * Request-local pruning output pairing the transformed message list with savings accounting.
     *
     * @param messages immutable message list with older oversized tool outputs masked
     * @param prunedCount number of tool-result messages whose text was shortened
     * @param tokensSaved total estimated tokens saved across pruned messages
     */
    public record PruningOutcome(List<Message> messages, int prunedCount, long tokensSaved) {
        /** Copies the message list defensively and rejects negative counters. */
        public PruningOutcome {
            messages = List.copyOf(Objects.requireNonNull(messages, "messages"));
            if (prunedCount < 0) {
                throw new IllegalArgumentException("prunedCount cannot be negative");
            }
            if (tokensSaved < 0L) {
                throw new IllegalArgumentException("tokensSaved cannot be negative");
            }
        }
    }

    /** Creates a stateless observation pruner. */
    public ObservationPruner() {
    }

    /** Prunes stale tool outputs using {@link #DEFAULT_MAX_PREVIEW_CHARS}. */
    public PruningOutcome prune(
            List<Message> messages, TokenEstimator estimator, int protectedToolTokens) {
        return prune(messages, estimator, protectedToolTokens, DEFAULT_MAX_PREVIEW_CHARS);
    }

    /**
     * Walks backward protecting the newest {@code protectedToolTokens} of tool results and masking
     * older oversized text observations while preserving correlation metadata and non-text blocks.
     */
    public PruningOutcome prune(
            List<Message> messages,
            TokenEstimator estimator,
            int protectedToolTokens,
            int maxPreviewChars) {
        Objects.requireNonNull(messages, "messages");
        Objects.requireNonNull(estimator, "estimator");
        if (protectedToolTokens < 0) {
            throw new IllegalArgumentException("protectedToolTokens cannot be negative");
        }
        if (maxPreviewChars <= 0) {
            throw new IllegalArgumentException("maxPreviewChars must be positive");
        }
        if (messages.isEmpty()) {
            return new PruningOutcome(messages, 0, 0L);
        }

        List<Message> result = new ArrayList<>(messages);
        long protectedAccumulated = 0L;
        boolean protecting = protectedToolTokens > 0;
        int prunedCount = 0;
        long tokensSaved = 0L;

        for (int index = messages.size() - 1; index >= 0; index--) {
            Message message = messages.get(index);
            if (!(message instanceof ToolResultMessage toolResult)) {
                continue;
            }
            long originalTokens = estimator.estimate(toolResult);
            if (protecting) {
                // Always keep the single newest result when any protection budget exists; for older
                // results, stop protecting monotonically once cumulative tokens exceed the budget.
                if (protectedAccumulated == 0L
                        || protectedAccumulated + originalTokens <= protectedToolTokens) {
                    protectedAccumulated = Math.addExact(protectedAccumulated, originalTokens);
                    continue;
                }
                protecting = false;
            }

            ToolResultMessage pruned = pruneToolResult(toolResult, maxPreviewChars);
            if (pruned == null) {
                continue;
            }
            long prunedTokens = estimator.estimate(pruned);
            result.set(index, pruned);
            prunedCount++;
            if (originalTokens > prunedTokens) {
                tokensSaved = Math.addExact(tokensSaved, originalTokens - prunedTokens);
            }
        }

        if (prunedCount == 0) {
            return new PruningOutcome(messages, 0, 0L);
        }
        return new PruningOutcome(result, prunedCount, tokensSaved);
    }

    /**
     * Masks combined text blocks of one tool result while keeping non-text blocks at their positions.
     *
     * @return replaced message when pruning strictly reduces text length, or null to keep untouched
     */
    private static ToolResultMessage pruneToolResult(ToolResultMessage message, int maxPreviewChars) {
        String combined = SummaryTranscriptRenderer.concatText(message.content());
        if (combined.length() <= maxPreviewChars) {
            return null;
        }
        String preview = buildPreview(combined, maxPreviewChars);
        if (preview.length() >= combined.length()) {
            return null;
        }

        List<ContentBlock> blocks = new ArrayList<>(message.content().size());
        boolean textEmitted = false;
        for (ContentBlock block : message.content()) {
            if (block instanceof TextContent) {
                if (!textEmitted) {
                    blocks.add(TextContent.of(preview));
                    textEmitted = true;
                }
            } else {
                blocks.add(block);
            }
        }
        return new ToolResultMessage(
                message.toolCallId(),
                message.toolName(),
                blocks,
                message.isError(),
                message.timestamp(),
                message.duration());
    }

    /** Builds a deterministic 60/40 code-point-safe head/tail preview with omitted character count. */
    private static String buildPreview(String text, int maxPreviewChars) {
        int headTarget = Math.max(0, (int) Math.ceil(maxPreviewChars * HEAD_RATIO));
        int tailTarget = Math.max(0, maxPreviewChars - headTarget);
        int headEnd = SummaryTranscriptRenderer.clampCodePointBoundaryBackward(text, headTarget);
        int tailStart = SummaryTranscriptRenderer.clampCodePointBoundaryForward(
                text, text.length() - tailTarget);
        if (tailStart < headEnd) {
            tailStart = headEnd;
        }
        int omitted = tailStart - headEnd;
        if (omitted <= 0) {
            return text;
        }
        return text.substring(0, headEnd)
                + "\n[... older tool output pruned: "
                + omitted
                + " chars omitted ...]\n"
                + text.substring(tailStart);
    }
}
