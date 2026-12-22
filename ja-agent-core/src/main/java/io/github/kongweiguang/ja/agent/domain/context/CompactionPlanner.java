/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.context;

import io.github.kongweiguang.ja.agent.domain.session.CompactionPayload;
import io.github.kongweiguang.ja.agent.domain.session.EntryType;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.domain.session.SessionTree;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Tier 2 compaction planner operating over {@link ContextProjection#effectiveHistory(SessionTree)}.
 *
 * <p>Scanning effective history instead of only entries after the previous compaction marker ensures
 * previously retained turns stay eligible for repeated compaction and keeps tool calls paired with
 * results across old boundaries. Oversized single turns can split between completed tool exchanges.
 *
 * @author kongweiguang
 */
public final class CompactionPlanner {
    private final ContextProjection contextProjection;

    /** Creates a planner sharing the canonical effective-history projection rules. */
    public CompactionPlanner() {
        this(new ContextProjection());
    }

    /** Creates a planner with an explicit projection helper. */
    public CompactionPlanner(ContextProjection contextProjection) {
        this.contextProjection = Objects.requireNonNull(contextProjection, "contextProjection");
    }

    /** Atomic group of session entries that must never be split across a compaction cut. */
    public sealed interface ContextGroup
            permits UserGroup, AssistantTextGroup, ToolExchangeGroup {
        /** Ordered entries belonging to this atomic group. */
        List<SessionEntry> entries();

        /** Total estimated tokens including message overhead and attachment metadata budgets. */
        long tokens();

        /** Estimated tokens attributable to attachment references and inline attachment blocks. */
        long attachmentTokens();

        /** Estimated tokens attributable to tool-result observations inside this group. */
        long toolObservationTokens();
    }

    /** Single user message group marking a natural turn boundary. */
    public record UserGroup(
            SessionEntry entry, long tokens, long attachmentTokens, long toolObservationTokens)
            implements ContextGroup {
        /** Validates the underlying session entry. */
        public UserGroup {
            Objects.requireNonNull(entry, "entry");
        }

        /** Returns the single user entry. */
        @Override
        public List<SessionEntry> entries() {
            return List.of(entry);
        }
    }

    /** Assistant text-only message or standalone system message group. */
    public record AssistantTextGroup(SessionEntry entry, long tokens, long attachmentTokens)
            implements ContextGroup {
        /** Validates the underlying session entry. */
        public AssistantTextGroup {
            Objects.requireNonNull(entry, "entry");
        }

        /** Returns the single entry. */
        @Override
        public List<SessionEntry> entries() {
            return List.of(entry);
        }

        /** Text-only assistant groups contain no tool observations. */
        @Override
        public long toolObservationTokens() {
            return 0L;
        }
    }

    /**
     * Assistant tool-call message grouped atomically with its matching results (and any entries
     * interleaved between call and result so replay safety can never be broken).
     */
    public record ToolExchangeGroup(
            SessionEntry assistantEntry,
            List<SessionEntry> resultEntries,
            long tokens,
            long attachmentTokens,
            long toolObservationTokens)
            implements ContextGroup {
        /** Copies the paired result/interleaved entries defensively. */
        public ToolExchangeGroup {
            Objects.requireNonNull(assistantEntry, "assistantEntry");
            resultEntries = List.copyOf(Objects.requireNonNull(resultEntries, "resultEntries"));
        }

        /** Returns the originating assistant entry followed by its paired entries. */
        @Override
        public List<SessionEntry> entries() {
            List<SessionEntry> all = new ArrayList<>(1 + resultEntries.size());
            all.add(assistantEntry);
            all.addAll(resultEntries);
            return List.copyOf(all);
        }
    }

    /**
     * Executable compaction plan containing the exact prefix/suffix split and accounting totals.
     *
     * @param expectedSnapshot session snapshot observed when planning for CAS commit safety
     * @param previousCompactionId active previous compaction entry id, or null on first compaction
     * @param previousSummary prior summary text supplied separately from {@code removedMessages}
     * @param firstKeptEntryId id of the first retained entry after the new compaction boundary
     * @param removedMessages complete messages strictly before the retained suffix (or split turn)
     * @param turnPrefixMessages early messages of a split user turn, empty when {@code splitTurn} is false
     * @param retainedEntries entries retained verbatim starting at {@code firstKeptEntryId}
     * @param splitTurn whether the cut splits inside an active user turn
     * @param removedMessageCount count of message entries replaced by the summary
     * @param retainedMessageCount count of message entries kept verbatim
     * @param tokensBefore apples-to-apples heuristic input tokens before compaction
     * @param attachmentTokensBefore estimated attachment tokens in effective history before compaction
     * @param toolObservationTokensBefore estimated tool-observation tokens before compaction
     */
    public record CompactionPlan(
            SessionSnapshot expectedSnapshot,
            String previousCompactionId,
            String previousSummary,
            String firstKeptEntryId,
            List<Message> removedMessages,
            List<Message> turnPrefixMessages,
            List<SessionEntry> retainedEntries,
            boolean splitTurn,
            int removedMessageCount,
            int retainedMessageCount,
            long tokensBefore,
            long attachmentTokensBefore,
            long toolObservationTokensBefore) {
        /** Copies lists defensively and validates required boundary metadata. */
        public CompactionPlan {
            Objects.requireNonNull(expectedSnapshot, "expectedSnapshot");
            Objects.requireNonNull(firstKeptEntryId, "firstKeptEntryId");
            removedMessages = List.copyOf(Objects.requireNonNull(removedMessages, "removedMessages"));
            turnPrefixMessages =
                    List.copyOf(Objects.requireNonNull(turnPrefixMessages, "turnPrefixMessages"));
            retainedEntries = List.copyOf(Objects.requireNonNull(retainedEntries, "retainedEntries"));
        }
    }

    /** Explicit planner outcome distinguishing a safe compaction plan from a skip decision. */
    public sealed interface PlanOutcome permits PlanOutcome.Planned, PlanOutcome.NoPlan {
        /** A safe compaction cut was selected. */
        record Planned(CompactionPlan plan) implements PlanOutcome {
            /** Validates the non-null plan. */
            public Planned {
                Objects.requireNonNull(plan, "plan");
            }
        }

        /** No compaction boundary should be appended. */
        record NoPlan(CompactionOutcome.SkipReason reason) implements PlanOutcome {
            /** Validates the non-null skip reason. */
            public NoPlan {
                Objects.requireNonNull(reason, "reason");
            }
        }
    }

    /** Internal decoded message wrapper keeping the original session entry and token breakdown. */
    private record DecodedEntry(
            SessionEntry entry,
            Message message,
            long tokens,
            long attachmentTokens,
            long toolObservationTokens) {
    }

    /**
     * Selects a replay-safe compaction cut over {@link ContextProjection#effectiveHistory(SessionTree)}
     * without decoding binary attachment bodies.
     */
    public PlanOutcome plan(
            SessionTree tree,
            ContextPolicy policy,
            TokenEstimator estimator,
            CompactionTrigger trigger,
            long fixedRequestTokens,
            long currentEffectiveTokens,
            EstimateSource estimateSource) {
        Objects.requireNonNull(tree, "tree");
        Objects.requireNonNull(policy, "policy");
        Objects.requireNonNull(estimator, "estimator");
        Objects.requireNonNull(trigger, "trigger");
        Objects.requireNonNull(estimateSource, "estimateSource");

        long triggerTokens = policy.triggerTokens();
        if (trigger == CompactionTrigger.THRESHOLD && !policy.autoEnabled()) {
            return new PlanOutcome.NoPlan(CompactionOutcome.SkipReason.DISABLED);
        }
        if (trigger == CompactionTrigger.THRESHOLD && currentEffectiveTokens < triggerTokens) {
            return new PlanOutcome.NoPlan(CompactionOutcome.SkipReason.BELOW_THRESHOLD);
        }

        List<SessionEntry> activePath = tree.activePath();
        if (!activePath.isEmpty()
                && activePath.getLast().type() == EntryType.COMPACTION
                && trigger != CompactionTrigger.OVERFLOW) {
            return new PlanOutcome.NoPlan(CompactionOutcome.SkipReason.ALREADY_COMPACTED);
        }

        ContextProjection.EffectiveHistory effective = contextProjection.effectiveHistory(tree);
        List<SessionEntry> effectiveEntries = effective.effectiveEntries();
        List<DecodedEntry> decoded = decodeEntries(effectiveEntries, estimator);
        if (decoded.isEmpty()) {
            return new PlanOutcome.NoPlan(CompactionOutcome.SkipReason.NOTHING_TO_COMPACT);
        }

        List<ContextGroup> groups = partitionGroups(decoded);
        if (groups.size() <= 1) {
            return new PlanOutcome.NoPlan(CompactionOutcome.SkipReason.NOTHING_TO_COMPACT);
        }

        CompactionPayload latestPayload = effective.latestPayload();
        String previousCompactionId = effective.latestCompaction() == null
                ? null
                : effective.latestCompaction().id();
        String previousSummary = latestPayload == null ? null : latestPayload.summary();
        long previousSummaryTokens = effective.latestCompaction() == null
                ? 0L
                : estimator.estimate(ContextProjection.formatSummaryMessage(
                        previousSummary, effective.latestCompaction().createdAt()));

        long historyTokens = 0L;
        long attachmentTokensBefore = 0L;
        long toolObservationTokensBefore = 0L;
        for (ContextGroup group : groups) {
            historyTokens = Math.addExact(historyTokens, group.tokens());
            attachmentTokensBefore = Math.addExact(attachmentTokensBefore, group.attachmentTokens());
            toolObservationTokensBefore =
                    Math.addExact(toolObservationTokensBefore, group.toolObservationTokens());
        }
        long tokensBefore = Math.addExact(
                Math.addExact(Math.max(0L, fixedRequestTokens), previousSummaryTokens),
                historyTokens);

        long targetTokens = policy.targetTokens();
        long targetHistoryBudget = Math.max(1L, targetTokens - Math.max(0L, fixedRequestTokens));
        long keepBudget = Math.min(policy.keepRecentTokens(), targetHistoryBudget);
        if (trigger == CompactionTrigger.OVERFLOW) {
            keepBudget = Math.max(1L, keepBudget / 2L);
        }

        int totalUserMessages = countUserMessages(decoded);
        long effectiveMeasure = Math.max(currentEffectiveTokens, tokensBefore);
        int candidateCut = chooseCandidateCut(
                groups,
                decoded,
                totalUserMessages,
                policy.budget().keepRecentTurns(),
                keepBudget,
                trigger,
                triggerTokens,
                effectiveMeasure);

        if (candidateCut < 0) {
            if (trigger == CompactionTrigger.MANUAL && effectiveMeasure < keepBudget) {
                return new PlanOutcome.NoPlan(CompactionOutcome.SkipReason.NOTHING_TO_COMPACT);
            }
            return new PlanOutcome.NoPlan(CompactionOutcome.SkipReason.NO_SAFE_BOUNDARY);
        }

        Map<String, DecodedEntry> decodedById = indexDecoded(decoded);
        int safeCut = findSafeCutGroupIndex(groups, candidateCut, decodedById);
        if (safeCut <= 0 || safeCut >= groups.size()) {
            return new PlanOutcome.NoPlan(CompactionOutcome.SkipReason.NO_SAFE_BOUNDARY);
        }

        String firstKeptEntryId = groups.get(safeCut).entries().getFirst().id();
        List<SessionEntry> retainedEntries = sliceFromEntryId(effectiveEntries, firstKeptEntryId);

        int enclosingUserGroup = findEnclosingUserGroupBefore(groups, safeCut);
        boolean splitTurn = enclosingUserGroup >= 0 && !(groups.get(safeCut) instanceof UserGroup);

        List<Message> removedMessages;
        List<Message> turnPrefixMessages;
        if (splitTurn) {
            removedMessages = flattenMessages(groups, 0, enclosingUserGroup, decodedById);
            turnPrefixMessages = flattenMessages(groups, enclosingUserGroup, safeCut, decodedById);
        } else {
            removedMessages = flattenMessages(groups, 0, safeCut, decodedById);
            turnPrefixMessages = List.of();
        }

        int removedMessageCount = countMessageEntries(groups, 0, safeCut);
        int retainedMessageCount = countMessageEntries(retainedEntries);

        return new PlanOutcome.Planned(new CompactionPlan(
                tree.snapshot(),
                previousCompactionId,
                previousSummary,
                firstKeptEntryId,
                removedMessages,
                turnPrefixMessages,
                retainedEntries,
                splitTurn,
                removedMessageCount,
                retainedMessageCount,
                tokensBefore,
                attachmentTokensBefore,
                toolObservationTokensBefore));
    }

    /**
     * Decodes message entries without resolving attachment bytes while preserving attachment token
     * estimates on each decoded wrapper.
     */
    private static List<DecodedEntry> decodeEntries(
            List<SessionEntry> effectiveEntries, TokenEstimator estimator) {
        List<DecodedEntry> decoded = new ArrayList<>(effectiveEntries.size());
        for (SessionEntry entry : effectiveEntries) {
            if (entry.type() != EntryType.MESSAGE) {
                continue;
            }
            Message message = ContextProjection.decodePersistedMessage(entry.payload(), null, false);
            long messageTokens = estimator.estimate(message);
            long attachTokens = ContextProjection.estimateAttachmentTokens(entry, estimator);
            long totalTokens = Math.addExact(messageTokens, attachTokens);
            long toolTokens = message instanceof ToolResultMessage ? messageTokens : 0L;
            decoded.add(new DecodedEntry(entry, message, totalTokens, attachTokens, toolTokens));
        }
        return decoded;
    }

    /**
     * Partitions decoded effective entries into atomic groups so no assistant tool call can be
     * separated from its matching tool results even when entries are interleaved across boundaries.
     */
    private static List<ContextGroup> partitionGroups(List<DecodedEntry> decoded) {
        // Pre-index the last matching result position for every tool call id across effective history.
        Map<String, Integer> lastResultIndex = new LinkedHashMap<>();
        for (int index = 0; index < decoded.size(); index++) {
            if (decoded.get(index).message() instanceof ToolResultMessage result) {
                lastResultIndex.put(result.toolCallId(), index);
            }
        }

        List<ContextGroup> groups = new ArrayList<>();
        int index = 0;
        while (index < decoded.size()) {
            DecodedEntry current = decoded.get(index);
            if (current.message() instanceof UserMessage) {
                groups.add(new UserGroup(
                        current.entry(),
                        current.tokens(),
                        current.attachmentTokens(),
                        current.toolObservationTokens()));
                index++;
                continue;
            }
            if (current.message() instanceof AssistantMessage assistant && assistant.hasToolCalls()) {
                int spanEnd = computeExchangeSpanEnd(decoded, index, lastResultIndex);
                long tokens = current.tokens();
                long attachTokens = current.attachmentTokens();
                long toolTokens = current.toolObservationTokens();
                List<SessionEntry> paired = new ArrayList<>(spanEnd - index);
                for (int next = index + 1; next <= spanEnd; next++) {
                    DecodedEntry member = decoded.get(next);
                    paired.add(member.entry());
                    tokens = Math.addExact(tokens, member.tokens());
                    attachTokens = Math.addExact(attachTokens, member.attachmentTokens());
                    toolTokens = Math.addExact(toolTokens, member.toolObservationTokens());
                }
                groups.add(new ToolExchangeGroup(
                        current.entry(), paired, tokens, attachTokens, toolTokens));
                index = spanEnd + 1;
                continue;
            }
            groups.add(new AssistantTextGroup(
                    current.entry(), current.tokens(), current.attachmentTokens()));
            index++;
        }
        return groups;
    }

    /**
     * Expands an assistant tool-call span transitively over any nested tool calls encountered before
     * the last matched result so concurrent or interleaved exchanges remain one atomic group.
     */
    private static int computeExchangeSpanEnd(
            List<DecodedEntry> decoded, int startIndex, Map<String, Integer> lastResultIndex) {
        int spanEnd = startIndex;
        for (int cursor = startIndex; cursor <= spanEnd; cursor++) {
            if (decoded.get(cursor).message() instanceof AssistantMessage assistant
                    && assistant.hasToolCalls()) {
                for (ToolCall call : assistant.toolCalls()) {
                    Integer resultIndex = lastResultIndex.get(call.id());
                    if (resultIndex != null && resultIndex > spanEnd) {
                        spanEnd = resultIndex;
                    }
                }
            }
        }
        return spanEnd;
    }

    /** Chooses the initial group cut index using turn-retention semantics with split-turn fallback. */
    private static int chooseCandidateCut(
            List<ContextGroup> groups,
            List<DecodedEntry> decoded,
            int totalUserMessages,
            int keepRecentTurns,
            long keepBudget,
            CompactionTrigger trigger,
            long triggerTokens,
            long effectiveMeasure) {
        if (totalUserMessages > keepRecentTurns) {
            int targetUserOrdinal = totalUserMessages - keepRecentTurns;
            String targetUserEntryId = entryIdOfUserOrdinal(decoded, targetUserOrdinal);
            int desiredGroup = findGroupContainingEntry(groups, targetUserEntryId);
            int turnBoundary = findFirstUserGroupAtOrAfter(groups, desiredGroup);
            if (trigger != CompactionTrigger.OVERFLOW
                    && turnBoundary > 0
                    && suffixTokens(groups, turnBoundary) <= keepBudget) {
                return turnBoundary;
            }
            return walkBackwardByBudget(groups, keepBudget);
        }

        // Case B: user turns <= keepRecentTurns — avoid splitting tiny manual compactions, otherwise
        // enable split-turn compaction between completed groups inside oversized turns.
        if (trigger == CompactionTrigger.MANUAL && effectiveMeasure < keepBudget) {
            return -1;
        }
        if (effectiveMeasure >= triggerTokens
                || trigger == CompactionTrigger.OVERFLOW
                || suffixTokens(groups, 0) > keepBudget) {
            return walkBackwardByBudget(groups, keepBudget);
        }
        return -1;
    }

    /**
     * Walks backward accumulating group tokens up to {@code keepBudget}, always retaining at least
     * the newest group.
     */
    private static int walkBackwardByBudget(List<ContextGroup> groups, long keepBudget) {
        long accumulated = 0L;
        int keepFrom = groups.size() - 1;
        for (int index = groups.size() - 1; index >= 1; index--) {
            long groupTokens = groups.get(index).tokens();
            if (index < groups.size() - 1 && accumulated + groupTokens > keepBudget) {
                break;
            }
            accumulated = Math.addExact(accumulated, groupTokens);
            keepFrom = index;
            if (accumulated >= keepBudget) {
                break;
            }
        }
        return keepFrom;
    }

    /**
     * Finds the earliest safe cut index at or after {@code startGroup} where both the removed
     * prefix and retained suffix have zero dangling tool calls and zero orphan tool results.
     */
    private static int findSafeCutGroupIndex(
            List<ContextGroup> groups, int startGroup, Map<String, DecodedEntry> decodedById) {
        for (int cut = Math.max(1, startGroup); cut < groups.size(); cut++) {
            List<Message> removed = flattenMessages(groups, 0, cut, decodedById);
            List<Message> retained = flattenMessages(groups, cut, groups.size(), decodedById);
            if (!removed.isEmpty() && isSafePartition(removed, retained)) {
                return cut;
            }
        }
        return -1;
    }

    /** Validates both sides of a candidate partition independently for complete tool pairing. */
    static boolean isSafePartition(List<Message> removed, List<Message> retained) {
        return isSafeSegment(removed) && isSafeSegment(retained);
    }

    /** Returns true only when every tool call closes inside the segment and no result is orphaned. */
    private static boolean isSafeSegment(List<Message> messages) {
        List<String> pending = new ArrayList<>();
        for (Message message : messages) {
            if (message instanceof AssistantMessage assistant && assistant.hasToolCalls()) {
                for (ToolCall call : assistant.toolCalls()) {
                    pending.add(call.id());
                }
            } else if (message instanceof ToolResultMessage result) {
                int match = pending.indexOf(result.toolCallId());
                if (match < 0) {
                    return false;
                }
                pending.remove(match);
            }
        }
        return pending.isEmpty();
    }

    /** Counts user messages across the decoded effective history, including interleaved ones. */
    private static int countUserMessages(List<DecodedEntry> decoded) {
        int count = 0;
        for (DecodedEntry entry : decoded) {
            if (entry.message() instanceof UserMessage) {
                count++;
            }
        }
        return count;
    }

    /** Returns the session entry id of the {@code ordinal}-th (0-based) user message. */
    private static String entryIdOfUserOrdinal(List<DecodedEntry> decoded, int ordinal) {
        int seen = 0;
        for (DecodedEntry entry : decoded) {
            if (entry.message() instanceof UserMessage) {
                if (seen == ordinal) {
                    return entry.entry().id();
                }
                seen++;
            }
        }
        return null;
    }

    /** Finds the group containing the given entry id. */
    private static int findGroupContainingEntry(List<ContextGroup> groups, String entryId) {
        if (entryId == null) {
            return -1;
        }
        for (int index = 0; index < groups.size(); index++) {
            for (SessionEntry entry : groups.get(index).entries()) {
                if (entryId.equals(entry.id())) {
                    return index;
                }
            }
        }
        return -1;
    }

    /** Finds the first standalone {@link UserGroup} at or after {@code fromIndex}. */
    private static int findFirstUserGroupAtOrAfter(List<ContextGroup> groups, int fromIndex) {
        for (int index = Math.max(0, fromIndex); index < groups.size(); index++) {
            if (groups.get(index) instanceof UserGroup) {
                return index;
            }
        }
        return -1;
    }

    /** Finds the latest {@link UserGroup} strictly before {@code cutIndex}, or -1 when absent. */
    private static int findEnclosingUserGroupBefore(List<ContextGroup> groups, int cutIndex) {
        for (int index = cutIndex - 1; index >= 0; index--) {
            if (groups.get(index) instanceof UserGroup) {
                return index;
            }
        }
        return -1;
    }

    /** Sums estimated tokens across groups from {@code startGroup} through the end. */
    private static long suffixTokens(List<ContextGroup> groups, int startGroup) {
        long total = 0L;
        for (int index = Math.max(0, startGroup); index < groups.size(); index++) {
            total = Math.addExact(total, groups.get(index).tokens());
        }
        return total;
    }

    /** Flattens decoded messages for the group range {@code [startGroup, endGroup)}. */
    private static List<Message> flattenMessages(
            List<ContextGroup> groups,
            int startGroup,
            int endGroup,
            Map<String, DecodedEntry> decodedById) {
        List<Message> messages = new ArrayList<>();
        for (int index = startGroup; index < endGroup; index++) {
            for (SessionEntry entry : groups.get(index).entries()) {
                DecodedEntry decoded = decodedById.get(entry.id());
                if (decoded != null) {
                    messages.add(decoded.message());
                }
            }
        }
        return messages;
    }

    /** Indexes decoded entries by id for O(1) lookup without re-decoding JSON payloads. */
    private static Map<String, DecodedEntry> indexDecoded(List<DecodedEntry> decoded) {
        Map<String, DecodedEntry> map = new LinkedHashMap<>(decoded.size());
        for (DecodedEntry entry : decoded) {
            map.put(entry.entry().id(), entry);
        }
        return map;
    }

    /** Retains all effective entries starting at {@code firstKeptEntryId}, preserving non-messages. */
    private static List<SessionEntry> sliceFromEntryId(
            List<SessionEntry> effectiveEntries, String firstKeptEntryId) {
        for (int index = 0; index < effectiveEntries.size(); index++) {
            if (firstKeptEntryId.equals(effectiveEntries.get(index).id())) {
                return List.copyOf(effectiveEntries.subList(index, effectiveEntries.size()));
            }
        }
        return List.of();
    }

    /** Counts message entries in the given group range. */
    private static int countMessageEntries(List<ContextGroup> groups, int start, int end) {
        int count = 0;
        for (int index = start; index < end; index++) {
            count += groups.get(index).entries().size();
        }
        return count;
    }

    /** Counts entries of type {@link EntryType#MESSAGE}. */
    private static int countMessageEntries(List<SessionEntry> entries) {
        int count = 0;
        for (SessionEntry entry : entries) {
            if (entry.type() == EntryType.MESSAGE) {
                count++;
            }
        }
        return count;
    }
}
