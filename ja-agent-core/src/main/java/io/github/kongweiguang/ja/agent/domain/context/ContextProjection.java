/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.context;

import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.SystemMessage;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.agent.domain.session.CompactionPayload;
import io.github.kongweiguang.ja.agent.domain.session.EntryType;
import io.github.kongweiguang.ja.agent.domain.session.MessageCodec;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionTree;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Projects the active tree path into model messages and enforces closed tool-call/result pairs.
 *
 * @author kongweiguang
 */
public final class ContextProjection {
    /** Creates a stateless projector. */
    public ContextProjection() {
    }

    /**
     * Applies only the latest compaction boundary, retaining its first-kept suffix and all later messages.
     *
     * <p>Earlier entries remain durable and visible through the tree API, but are replaced in this model
     * projection by one background system message. Orphan results are dropped and missing results are
     * closed with explicit errors so a provider never receives a dangling tool call.
     */
    public List<Message> project(SessionTree tree) {
        Objects.requireNonNull(tree, "tree");
        List<SessionEntry> path = tree.activePath();
        int compactionIndex = latestCompaction(path);
        if (compactionIndex < 0) {
            return closeToolPairs(decodeMessages(path, 0, path.size(), -1));
        }
        SessionEntry compactionEntry = path.get(compactionIndex);
        CompactionPayload compaction = CompactionPayload.fromJson(compactionEntry.payload());
        int firstKeptIndex = findEntry(path, compaction.firstKeptEntryId(), compactionIndex);
        int retainedStart = firstKeptIndex >= 0 ? firstKeptIndex : compactionIndex + 1;
        List<Message> messages = new ArrayList<>();
        messages.add(new SystemMessage(
                "Previous context summary:\n" + compaction.summary(),
                java.util.Map.of(),
                compactionEntry.createdAt()));
        messages.addAll(decodeMessages(path, retainedStart, compactionIndex, compactionIndex));
        messages.addAll(decodeMessages(path, compactionIndex + 1, path.size(), compactionIndex));
        return closeToolPairs(messages);
    }

    /**
     * Closes pending calls in encounter order and drops results whose originating call is absent.
     *
     * <p>Synthetic errors are projection-local and never appended to history; durable compaction remains
     * append-only while restarted or hand-built trees still produce a valid provider conversation.
     */
    public static List<Message> closeToolPairs(List<Message> input) {
        Objects.requireNonNull(input, "input");
        List<Message> closed = new ArrayList<>();
        List<ToolCall> pending = new ArrayList<>();
        for (Message message : input) {
            if (message instanceof ToolResultMessage result) {
                int matching = findCall(pending, result.toolCallId());
                if (matching < 0) {
                    continue;
                }
                closed.add(result);
                pending.remove(matching);
                continue;
            }
            if (!pending.isEmpty()) {
                appendSyntheticResults(closed, pending, timestampOf(message));
                pending.clear();
            }
            closed.add(message);
            if (message instanceof AssistantMessage assistant && assistant.hasToolCalls()) {
                pending.addAll(assistant.toolCalls());
            }
        }
        if (!pending.isEmpty()) {
            appendSyntheticResults(closed, pending, Instant.now());
        }
        return List.copyOf(closed);
    }

    /** Decodes message nodes in a range while ignoring compaction and extension-only entries. */
    private static List<Message> decodeMessages(
            List<SessionEntry> path, int start, int end, int ignoredCompactionIndex) {
        List<Message> messages = new ArrayList<>();
        for (int index = Math.max(0, start); index < Math.min(end, path.size()); index++) {
            if (index == ignoredCompactionIndex) {
                continue;
            }
            SessionEntry entry = path.get(index);
            if (entry.type() == EntryType.MESSAGE) {
                messages.add(MessageCodec.fromJson(entry.payload()));
            }
        }
        return messages;
    }

    /** Finds the latest compaction boundary in the active path. */
    private static int latestCompaction(List<SessionEntry> path) {
        for (int index = path.size() - 1; index >= 0; index--) {
            if (path.get(index).type() == EntryType.COMPACTION) {
                return index;
            }
        }
        return -1;
    }

    /** Finds a retained entry before the compaction boundary, rejecting ambiguous future references. */
    private static int findEntry(List<SessionEntry> path, String entryId, int beforeIndex) {
        for (int index = 0; index < beforeIndex; index++) {
            if (path.get(index).id().equals(entryId)) {
                return index;
            }
        }
        return -1;
    }

    /** Finds a pending call by provider correlation id. */
    private static int findCall(List<ToolCall> pending, String toolCallId) {
        for (int index = 0; index < pending.size(); index++) {
            if (pending.get(index).id().equals(toolCallId)) {
                return index;
            }
        }
        return -1;
    }

    /** Appends explicit error results for every unclosed call in original assistant order. */
    private static void appendSyntheticResults(
            List<Message> messages, List<ToolCall> pending, Instant timestamp) {
        for (ToolCall call : pending) {
            messages.add(new ToolResultMessage(
                    call.id(),
                    call.name(),
                    List.of(io.github.kongweiguang.ja.ai.domain.model.TextContent.of(
                            "Tool call closed by context projection because its result was absent")),
                    true,
                    timestamp,
                    Duration.ZERO));
        }
    }

    /** Returns a stable timestamp for synthetic closure at a message boundary. */
    private static Instant timestampOf(Message message) {
        if (message instanceof AssistantMessage assistant) {
            return assistant.timestamp();
        }
        if (message instanceof io.github.kongweiguang.ja.ai.domain.model.UserMessage user) {
            return user.timestamp();
        }
        if (message instanceof SystemMessage system) {
            return system.timestamp();
        }
        return Instant.now();
    }
}
