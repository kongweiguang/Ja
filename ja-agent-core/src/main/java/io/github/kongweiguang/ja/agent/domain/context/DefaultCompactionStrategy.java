/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.context;

import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.agent.domain.session.CompactionPayload;
import io.github.kongweiguang.ja.agent.domain.session.EntryType;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.domain.session.SessionTree;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Budget-driven compaction which retains recent complete turns and never cuts a tool pair apart.
 *
 * @author kongweiguang
 */
public final class DefaultCompactionStrategy implements CompactionStrategy {
    private final TokenEstimator tokenEstimator;
    private final SummaryGenerator summaryGenerator;
    private final ContextProjection contextProjection;

    /** Creates an offline deterministic strategy with Unicode-aware token estimation. */
    public DefaultCompactionStrategy() {
        this(new DefaultTokenEstimator(), SummaryGenerator.deterministic());
    }

    /** Creates a strategy with explicit estimation and summarization ports. */
    public DefaultCompactionStrategy(TokenEstimator tokenEstimator, SummaryGenerator summaryGenerator) {
        this.tokenEstimator = Objects.requireNonNull(tokenEstimator, "tokenEstimator");
        this.summaryGenerator = Objects.requireNonNull(summaryGenerator, "summaryGenerator");
        contextProjection = new ContextProjection();
    }

    /** Compacts only at or above the usable-window threshold and only when the summary reduces tokens. */
    @Override
    public Optional<CompactionPayload> compact(SessionTree tree, ContextBudget budget) {
        return compactInternal(tree, budget, false, CancellationToken.none());
    }

    /** Compacts below the automatic threshold when a complete older turn and a safe cut exist. */
    @Override
    public Optional<CompactionPayload> compactNow(SessionTree tree, ContextBudget budget) {
        return compactInternal(tree, budget, true, CancellationToken.none());
    }

    /** Compacts with an explicit cancellation token for model-backed summaries. */
    @Override
    public Optional<CompactionPayload> compact(
            SessionTree tree, ContextBudget budget, CancellationToken cancellation) {
        return compactInternal(tree, budget, false, cancellation);
    }

    /** Manually compacts with an explicit cancellation token for model-backed summaries. */
    @Override
    public Optional<CompactionPayload> compactNow(
            SessionTree tree, ContextBudget budget, CancellationToken cancellation) {
        return compactInternal(tree, budget, true, cancellation);
    }

    /** Selects a safe user-turn boundary and delegates summary creation to the configured strategy. */
    private Optional<CompactionPayload> compactInternal(
            SessionTree tree, ContextBudget budget, boolean force, CancellationToken cancellation) {
        Objects.requireNonNull(tree, "tree");
        Objects.requireNonNull(budget, "budget");
        Objects.requireNonNull(cancellation, "cancellation");
        List<SessionEntry> path = tree.activePath();
        List<Message> currentMessages = contextProjection.projectForCompaction(tree);
        long tokensBefore = tokenEstimator.estimateMessages(currentMessages);
        long threshold = (long) (budget.usableInputTokens() * budget.autoCompactThreshold());
        if (!force && tokensBefore < threshold) {
            return Optional.empty();
        }
        int previousCompaction = latestCompaction(path);
        List<Integer> userTurns = userTurnsAfter(path, previousCompaction);
        if (userTurns.size() <= budget.keepRecentTurns()) {
            return Optional.empty();
        }
        int desiredCut = userTurns.get(userTurns.size() - budget.keepRecentTurns());
        Integer safeCut = findSafeCut(path, userTurns, desiredCut);
        if (safeCut == null || safeCut <= 0 || safeCut >= path.size()) {
            return Optional.empty();
        }
        List<Message> removedMessages = projectPrefix(tree, path, safeCut);
        if (removedMessages.isEmpty()) {
            return Optional.empty();
        }
        String summary = Objects.requireNonNull(
                summaryGenerator.summarize(List.copyOf(removedMessages), cancellation),
                "summaryGenerator result");
        List<Message> retainedMessages = decodeRange(path, safeCut, path.size());
        long tokensAfter = Math.addExact(
                tokenEstimator.estimateText(summary) + 4L,
                tokenEstimator.estimateMessages(retainedMessages));
        if (!force && tokensAfter >= tokensBefore) {
            return Optional.empty();
        }
        return Optional.of(new CompactionPayload(
                path.get(safeCut).id(), summary, tokensBefore, tokensAfter));
    }

    /** Finds the first user-turn candidate at or after the desired cut whose preceding tool pairs are closed. */
    private static Integer findSafeCut(List<SessionEntry> path, List<Integer> candidates, int desiredCut) {
        for (int candidate : candidates) {
            if (candidate < desiredCut) {
                continue;
            }
            if (isSafeCut(path, candidate)) {
                return candidate;
            }
        }
        return null;
    }

    /** Rejects orphan results and open calls in the segment following the previous compaction. */
    private static boolean isSafeCut(List<SessionEntry> path, int cutIndex) {
        int start = latestCompactionBefore(path, cutIndex) + 1;
        List<ToolCall> pending = new ArrayList<>();
        for (int index = start; index < cutIndex; index++) {
            SessionEntry entry = path.get(index);
            if (entry.type() != EntryType.MESSAGE) {
                continue;
            }
            Message message = ContextProjection.decodePersistedMessage(entry.payload(), null, false);
            if (message instanceof AssistantMessage assistant) {
                pending.addAll(assistant.toolCalls());
                continue;
            }
            if (message instanceof ToolResultMessage result) {
                int matching = findCall(pending, result.toolCallId());
                if (matching < 0) {
                    return false;
                }
                pending.remove(matching);
            }
        }
        return pending.isEmpty();
    }

    /** Projects the removed prefix without loading attachments so summaries never embed binary payloads. */
    private List<Message> projectPrefix(SessionTree tree, List<SessionEntry> path, int cutIndex) {
        SessionSnapshot current = tree.snapshot();
        SessionSnapshot prefixSnapshot = new SessionSnapshot(
                current.key(),
                current.version(),
                path.get(cutIndex - 1).id(),
                current.title(),
                current.metadata(),
                current.createdAt(),
                current.updatedAt());
        SessionTree prefix = new SessionTree(prefixSnapshot, path.subList(0, cutIndex));
        return contextProjection.projectForCompaction(prefix);
    }

    /** Returns user-message entry indexes after the latest compaction. */
    private static List<Integer> userTurnsAfter(List<SessionEntry> path, int previousCompaction) {
        List<Integer> indexes = new ArrayList<>();
        for (int index = previousCompaction + 1; index < path.size(); index++) {
            SessionEntry entry = path.get(index);
            if (entry.type() == EntryType.MESSAGE
                    && ContextProjection.decodePersistedMessage(entry.payload(), null, false)
                            instanceof UserMessage) {
                indexes.add(index);
            }
        }
        return indexes;
    }

    /** Decodes message entries in a range for retained-token estimation without loading attachments. */
    private static List<Message> decodeRange(List<SessionEntry> path, int start, int end) {
        List<Message> messages = new ArrayList<>();
        for (int index = start; index < end; index++) {
            SessionEntry entry = path.get(index);
            if (entry.type() == EntryType.MESSAGE) {
                messages.add(ContextProjection.decodePersistedMessage(entry.payload(), null, false));
            }
        }
        return ContextProjection.closeToolPairs(messages);
    }

    /** Finds the latest compaction in the full path. */
    private static int latestCompaction(List<SessionEntry> path) {
        return latestCompactionBefore(path, path.size());
    }

    /** Finds the latest compaction before an exclusive index. */
    private static int latestCompactionBefore(List<SessionEntry> path, int endIndex) {
        for (int index = Math.min(endIndex, path.size()) - 1; index >= 0; index--) {
            if (path.get(index).type() == EntryType.COMPACTION) {
                return index;
            }
        }
        return -1;
    }

    /** Finds a pending tool call by correlation id. */
    private static int findCall(List<ToolCall> pending, String toolCallId) {
        for (int index = 0; index < pending.size(); index++) {
            if (pending.get(index).id().equals(toolCallId)) {
                return index;
            }
        }
        return -1;
    }
}
