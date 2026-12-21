/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.context;

import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.ContentBlock;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.SystemMessage;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.agent.domain.session.AttachmentResolver;
import io.github.kongweiguang.ja.agent.domain.session.CompactionPayload;
import io.github.kongweiguang.ja.agent.domain.session.EntryType;
import io.github.kongweiguang.ja.agent.domain.session.MessageCodec;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionTree;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
        return project(tree, null);
    }

    /**
     * Projects retained history while materializing persisted attachment references on demand.
     *
     * <p>Only entries at or after the latest compaction boundary are decoded, so compacted-away
     * attachment payloads are never loaded into a model request.
     *
     * @param tree session tree to project
     * @param resolver optional callback materializing persisted attachment references
     * @return immutable provider-ready message list
     */
    public List<Message> project(SessionTree tree, AttachmentResolver resolver) {
        Objects.requireNonNull(tree, "tree");
        List<SessionEntry> path = tree.activePath();
        return projectPath(path, path.size(), resolver, true);
    }

    /**
     * Projects a frozen prefix of the active path for sub-run context seeding.
     *
     * <p>When {@code stopBeforeEntryId} is non-null the prefix ends strictly before that entry, which
     * excludes the currently executing assistant delegation call and prevents synthetic tool errors
     * from being fabricated for it. When it is null, any trailing assistant batch whose tool calls
     * remain open is removed from the prefix as a whole.
     *
     * <p>With {@code includeAttachments == false} attachment blocks and persisted attachment
     * references are replaced by a safe text marker without ever invoking the resolver, so a child
     * session cannot inherit parent binary payloads implicitly.
     *
     * @param tree session tree to project
     * @param stopBeforeEntryId optional active-path entry excluded together with everything after it
     * @param resolver optional callback materializing persisted attachment references when enabled
     * @param includeAttachments whether binary attachments may be materialized into the projection
     * @return immutable provider-ready message list
     */
    public List<Message> projectBeforeEntry(
            SessionTree tree,
            String stopBeforeEntryId,
            AttachmentResolver resolver,
            boolean includeAttachments) {
        Objects.requireNonNull(tree, "tree");
        List<SessionEntry> path = tree.activePath();
        int cutoff;
        if (stopBeforeEntryId != null) {
            cutoff = indexOfEntry(path, stopBeforeEntryId);
            if (cutoff < 0) {
                throw new IllegalArgumentException(
                        "Unknown active-path session entry: " + stopBeforeEntryId);
            }
        } else {
            cutoff = trimTrailingOpenToolBatch(path);
        }
        return projectPath(path, cutoff, resolver, includeAttachments);
    }

    /**
     * Projects a compaction-facing view which omits attachment bodies without requiring a resolver.
     *
     * @param tree session tree to project for summarization and token accounting
     * @return immutable message list whose attachments are safe text markers
     */
    List<Message> projectForCompaction(SessionTree tree) {
        Objects.requireNonNull(tree, "tree");
        List<SessionEntry> path = tree.activePath();
        return projectPath(path, path.size(), null, false);
    }

    /**
     * Decodes one persisted message node for internal projections such as compaction.
     *
     * @param payload persisted message JSON
     * @param resolver optional attachment resolver
     * @param includeAttachments whether persisted references and inline attachments are materialized
     * @return decoded message
     */
    static Message decodePersistedMessage(
            JsonValue payload, AttachmentResolver resolver, boolean includeAttachments) {
        if (includeAttachments) {
            return MessageCodec.fromJson(payload, resolver);
        }
        return MessageCodec.fromJson(omitAttachments(payload));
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

    /** Applies the latest compaction boundary within the selected prefix and closes valid tool pairs. */
    private List<Message> projectPath(
            List<SessionEntry> path,
            int endExclusive,
            AttachmentResolver resolver,
            boolean includeAttachments) {
        int end = Math.max(0, Math.min(endExclusive, path.size()));
        List<SessionEntry> prefix = path.subList(0, end);
        int compactionIndex = latestCompaction(prefix);
        if (compactionIndex < 0) {
            return closeToolPairs(decodeMessages(
                    prefix, 0, prefix.size(), -1, resolver, includeAttachments));
        }
        SessionEntry compactionEntry = prefix.get(compactionIndex);
        CompactionPayload compaction = CompactionPayload.fromJson(compactionEntry.payload());
        int firstKeptIndex = findEntry(prefix, compaction.firstKeptEntryId(), compactionIndex);
        int retainedStart = firstKeptIndex >= 0 ? firstKeptIndex : compactionIndex + 1;
        List<Message> messages = new ArrayList<>();
        messages.add(new SystemMessage(
                "Previous context summary:\n" + compaction.summary(),
                Map.of(),
                compactionEntry.createdAt()));
        messages.addAll(decodeMessages(
                prefix, retainedStart, compactionIndex, compactionIndex, resolver, includeAttachments));
        messages.addAll(decodeMessages(
                prefix, compactionIndex + 1, prefix.size(), compactionIndex, resolver, includeAttachments));
        return closeToolPairs(messages);
    }

    /** Decodes message nodes in a range while ignoring compaction and extension-only entries. */
    private static List<Message> decodeMessages(
            List<SessionEntry> path,
            int start,
            int end,
            int ignoredCompactionIndex,
            AttachmentResolver resolver,
            boolean includeAttachments) {
        List<Message> messages = new ArrayList<>();
        for (int index = Math.max(0, start); index < Math.min(end, path.size()); index++) {
            if (index == ignoredCompactionIndex) {
                continue;
            }
            SessionEntry entry = path.get(index);
            if (entry.type() == EntryType.MESSAGE) {
                messages.add(decodePersistedMessage(entry.payload(), resolver, includeAttachments));
            }
        }
        return sanitizeInvalidToolCallsForReplay(messages);
    }

    /**
     * Replaces historical invalid tool calls with protocol-valid empty-argument calls for replay.
     *
     * <p>Durable history keeps the original {@link ToolCall#invalid} diagnostic for audit fidelity,
     * but every provider serializer rejects {@code hasArgumentsError()} calls at the request boundary.
     * Without this projection-time sanitization, one malformed tool-call JSON would permanently
     * poison every subsequent turn in the session: the provider would throw
     * "Cannot replay invalid tool call arguments" before the model ever receives the corrective
     * {@link ToolResultMessage} error.
     *
     * <p>The sanitized call preserves the original {@code id} and {@code name} so the paired
     * historical {@link ToolResultMessage} still correlates cleanly. Arguments become
     * {@link JsonObject#empty()} and the error marker is cleared, making the call protocol-valid
     * for all three provider serializers (OpenAI Completions, OpenAI Responses, Anthropic Messages).
     * The model sees the empty-argument call alongside the error result and can self-correct.
     *
     * @param messages decoded historical messages
     * @return messages with invalid tool calls replaced by protocol-valid replay calls
     */
    private static List<Message> sanitizeInvalidToolCallsForReplay(List<Message> messages) {
        List<Message> sanitized = new ArrayList<>(messages.size());
        boolean changed = false;
        for (Message message : messages) {
            if (message instanceof AssistantMessage assistant && assistant.hasToolCalls()) {
                List<ContentBlock> content = new ArrayList<>(assistant.content().size());
                boolean assistantChanged = false;
                for (ContentBlock block : assistant.content()) {
                    if (block instanceof ToolCall call && call.hasArgumentsError()) {
                        content.add(ToolCall.of(call.id(), call.name(), JsonObject.empty()));
                        assistantChanged = true;
                    } else {
                        content.add(block);
                    }
                }
                if (assistantChanged) {
                    sanitized.add(new AssistantMessage(
                            content,
                            assistant.api(),
                            assistant.provider(),
                            assistant.model(),
                            assistant.responseId(),
                            assistant.usage(),
                            assistant.stopReason(),
                            assistant.errorMessage(),
                            assistant.timestamp(),
                            assistant.duration()));
                    changed = true;
                    continue;
                }
            }
            sanitized.add(message);
        }
        return changed ? List.copyOf(sanitized) : messages;
    }

    /**
     * Finds the trailing assistant tool-call batch that still has unmatched calls at the path tip.
     *
     * <p>Only persisted JSON is inspected, so unresolved attachment references never trigger loading.
     *
     * @param path active path entries
     * @return exclusive cutoff before the open trailing batch, or {@code path.size()} when none is open
     */
    private static int trimTrailingOpenToolBatch(List<SessionEntry> path) {
        List<String> pending = new ArrayList<>();
        int pendingBatchStart = -1;
        for (int index = 0; index < path.size(); index++) {
            SessionEntry entry = path.get(index);
            if (entry.type() != EntryType.MESSAGE || !(entry.payload() instanceof JsonObject payload)) {
                continue;
            }
            String type = optionalString(payload, "type");
            if ("tool-result".equals(type)) {
                String callId = optionalString(payload, "toolCallId");
                if (callId != null) {
                    int matching = pending.indexOf(callId);
                    if (matching >= 0) {
                        pending.remove(matching);
                    }
                }
                continue;
            }
            if (!pending.isEmpty()) {
                pending.clear();
                pendingBatchStart = -1;
            }
            if ("assistant".equals(type)) {
                List<String> calls = toolCallIds(payload);
                if (!calls.isEmpty()) {
                    pending.addAll(calls);
                    pendingBatchStart = index;
                }
            }
        }
        return !pending.isEmpty() && pendingBatchStart >= 0 ? pendingBatchStart : path.size();
    }

    /** Extracts tool-call correlation ids from persisted assistant content without decoding attachments. */
    private static List<String> toolCallIds(JsonObject payload) {
        JsonValue content = payload.get("content");
        if (!(content instanceof JsonArray array)) {
            return List.of();
        }
        List<String> ids = new ArrayList<>();
        for (JsonValue value : array.values()) {
            if (value instanceof JsonObject block && "tool-call".equals(optionalString(block, "type"))) {
                String id = optionalString(block, "id");
                if (id != null) {
                    ids.add(id);
                }
            }
        }
        return ids;
    }

    /**
     * Replaces persisted attachment references and inline attachment blocks with safe text markers.
     *
     * <p>The transform operates on JSON before codec decoding so an omitted attachment never invokes
     * an {@link AttachmentResolver} or carries a binary payload into model context.
     */
    private static JsonValue omitAttachments(JsonValue payload) {
        if (!(payload instanceof JsonObject object)) {
            return payload;
        }
        JsonValue content = object.get("content");
        if (!(content instanceof JsonArray array)) {
            return object;
        }
        List<JsonValue> blocks = new ArrayList<>(array.size());
        for (JsonValue value : array.values()) {
            if (value instanceof JsonObject block) {
                String type = optionalString(block, "type");
                if ("attachment".equals(type) || "image".equals(type) || "document".equals(type)) {
                    blocks.add(JsonObject.builder()
                            .put("type", "text")
                            .put("text", omittedAttachmentMarker(
                                    optionalString(block, "mimeType"),
                                    optionalString(block, "fileName")))
                            .build());
                    continue;
                }
            }
            blocks.add(value);
        }
        JsonObject.Builder builder = JsonObject.builder();
        for (Map.Entry<String, JsonValue> field : object.fields().entrySet()) {
            if ("content".equals(field.getKey())) {
                builder.put("content", JsonArray.of(blocks));
            } else {
                builder.put(field.getKey(), field.getValue());
            }
        }
        return builder.build();
    }

    /** Builds the non-sensitive marker used when attachments are intentionally excluded from context. */
    private static String omittedAttachmentMarker(String mimeType, String fileName) {
        String mime = safeMarkerText(
                mimeType == null || mimeType.isBlank() ? "unknown" : mimeType.strip());
        if (fileName == null || fileName.isBlank()) {
            return "[omitted attachment: " + mime + "]";
        }
        return "[omitted attachment: " + mime + ", " + safeMarkerText(fileName.strip()) + "]";
    }

    /** Replaces control characters so attachment markers cannot corrupt line-oriented transcripts. */
    private static String safeMarkerText(String text) {
        StringBuilder sanitized = new StringBuilder(text.length());
        for (int index = 0; index < text.length(); index++) {
            char character = text.charAt(index);
            sanitized.append(Character.isISOControl(character) ? '?' : character);
        }
        return sanitized.toString();
    }

    /** Reads a JSON string field when present, treating null and other types as absent metadata. */
    private static String optionalString(JsonObject object, String name) {
        JsonValue value = object.get(name);
        return value instanceof JsonString string ? string.value() : null;
    }

    /** Finds an entry by identity within the active path prefix. */
    private static int indexOfEntry(List<SessionEntry> path, String entryId) {
        for (int index = 0; index < path.size(); index++) {
            if (path.get(index).id().equals(entryId)) {
                return index;
            }
        }
        return -1;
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
                    List.of(TextContent.of(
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
