/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.context;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.AttachmentContent;
import io.github.kongweiguang.ja.ai.domain.model.ContentBlock;
import io.github.kongweiguang.ja.ai.domain.model.DocumentContent;
import io.github.kongweiguang.ja.ai.domain.model.ImageContent;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.StopReason;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.agent.domain.session.AttachmentRef;
import io.github.kongweiguang.ja.agent.domain.session.AttachmentResolver;
import io.github.kongweiguang.ja.agent.domain.session.AttachmentWriter;
import io.github.kongweiguang.ja.agent.domain.session.CompactionPayload;
import io.github.kongweiguang.ja.agent.domain.session.EntryType;
import io.github.kongweiguang.ja.agent.domain.session.MessageCodec;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.domain.session.SessionTree;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Verifies frozen parent context excludes the executing delegation call and unauthorized attachments.
 *
 * @author kongweiguang
 */
class FrozenParentProjectionTest {
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private static final String SHA = "b".repeat(64);

    /** Excludes the executing delegate_subtask assistant node, omits attachments, and keeps the summary. */
    @Test
    void projectsBeforeDelegatingAssistantWithoutFakeErrorsOrAttachments() {
        Map<String, AttachmentContent> stored = new LinkedHashMap<>();
        List<AttachmentRef> written = new ArrayList<>();
        AttachmentWriter writer = content -> {
            String attachmentId = "att-" + (written.size() + 1);
            String fileName = content instanceof DocumentContent document ? document.fileName() : null;
            AttachmentRef reference = new AttachmentRef(
                    attachmentId,
                    content.modality(),
                    content.mimeType(),
                    fileName,
                    content.base64Data().length() * 3L / 4L,
                    SHA);
            written.add(reference);
            stored.put(attachmentId, content);
            return reference;
        };
        ImageContent oldImage = new ImageContent(encode("old"), "image/png");
        SessionEntry oldUser = persistedEntry(
                "e1", null, 1, new UserMessage(List.of(oldImage), NOW), writer);
        ImageContent keptImage = new ImageContent(encode("new-image"), "image/png");
        DocumentContent keptDocument = new DocumentContent(
                encode("%PDF-1.4 secret"), "application/pdf", "secret.pdf");
        SessionEntry retainedUser = persistedEntry(
                "e2",
                "e1",
                2,
                new UserMessage(
                        List.of(TextContent.of("latest"), keptImage, keptDocument),
                        NOW.plusSeconds(2)),
                writer);
        SessionEntry compaction = SessionEntry.compaction(
                "e3",
                "s",
                "e2",
                3,
                new CompactionPayload("e2", "frozen summary", 300, 80),
                NOW.plusSeconds(3));
        AssistantMessage delegate = assistant(
                "calling delegate",
                ToolCall.of("delegate-1", "delegate_subtask", JsonObject.builder()
                        .put("task", "child")
                        .build()),
                ToolCall.of("other-1", "other_tool", JsonObject.empty()));
        SessionEntry executing = SessionEntry.message(
                "e4", "s", "e3", 4, delegate, NOW.plusSeconds(4));
        SessionTree tree = tree(List.of(oldUser, retainedUser, compaction, executing));

        AttachmentResolver forbiddenResolver = reference -> {
            throw new AssertionError("omitted attachments must not invoke the resolver: " + reference);
        };

        List<Message> byEntryId = new ContextProjection()
                .projectBeforeEntry(tree, "e4", forbiddenResolver, false);
        List<Message> byTrailingBatch = new ContextProjection()
                .projectBeforeEntry(tree, null, forbiddenResolver, false);

        assertEquals(byEntryId, byTrailingBatch);
        UserMessage summary = assertInstanceOf(UserMessage.class, byEntryId.getFirst());
        assertTrue(((TextContent) summary.content().getFirst()).text().contains("frozen summary"));
        assertEquals(2, byEntryId.size());
        assertTrue(byEntryId.stream().noneMatch(ToolResultMessage.class::isInstance));
        assertTrue(byEntryId.stream().noneMatch(message -> message instanceof AssistantMessage assistant
                && assistant.toolCalls().stream()
                        .anyMatch(call -> call.name().equals("delegate_subtask"))));
        UserMessage latest = assertInstanceOf(UserMessage.class, byEntryId.get(1));
        assertTrue(latest.content().stream().noneMatch(AttachmentContent.class::isInstance));
        String markdown = latest.content().stream()
                .filter(TextContent.class::isInstance)
                .map(TextContent.class::cast)
                .map(TextContent::text)
                .reduce("", (left, right) -> left + "\n" + right);
        assertTrue(markdown.contains("[omitted attachment: image/png]"));
        assertTrue(markdown.contains("[omitted attachment: application/pdf, secret.pdf]"));
        assertFalse(markdown.contains(keptImage.base64Data()));
        assertFalse(markdown.contains(keptDocument.base64Data()));
    }

    /** Materializes retained attachments only when explicitly allowed and still excludes the delegation call. */
    @Test
    void materializesRetainedAttachmentsWhenIncluded() {
        List<AttachmentRef> written = new ArrayList<>();
        Map<String, AttachmentContent> stored = new LinkedHashMap<>();
        AttachmentWriter writer = content -> {
            String attachmentId = "att-" + (written.size() + 1);
            String fileName = content instanceof DocumentContent document ? document.fileName() : null;
            AttachmentRef reference = new AttachmentRef(
                    attachmentId,
                    content.modality(),
                    content.mimeType(),
                    fileName,
                    content.base64Data().length() * 3L / 4L,
                    SHA);
            written.add(reference);
            stored.put(attachmentId, content);
            return reference;
        };
        ImageContent oldImage = new ImageContent(encode("old"), "image/png");
        SessionEntry oldUser = persistedEntry(
                "e1", null, 1, new UserMessage(List.of(oldImage), NOW), writer);
        ImageContent keptImage = new ImageContent(encode("kept"), "image/png");
        SessionEntry retainedUser = persistedEntry(
                "e2", "e1", 2, new UserMessage(List.of(keptImage), NOW.plusSeconds(2)), writer);
        SessionEntry compaction = SessionEntry.compaction(
                "e3",
                "s",
                "e2",
                3,
                new CompactionPayload("e2", "summary", 100, 50),
                NOW.plusSeconds(3));
        AssistantMessage delegate = assistant(
                "delegating",
                ToolCall.of("delegate-1", "delegate_subtask", JsonObject.empty()));
        SessionEntry executing = SessionEntry.message(
                "e4", "s", "e3", 4, delegate, NOW.plusSeconds(4));
        SessionTree tree = tree(List.of(oldUser, retainedUser, compaction, executing));
        List<AttachmentRef> resolvedReferences = new ArrayList<>();
        AttachmentResolver resolver = reference -> {
            resolvedReferences.add(reference);
            return stored.get(reference.attachmentId());
        };

        List<Message> projected = new ContextProjection()
                .projectBeforeEntry(tree, "e4", resolver, true);

        assertEquals(List.of(written.get(1)), resolvedReferences);
        UserMessage latest = assertInstanceOf(UserMessage.class, projected.get(1));
        assertEquals(keptImage, latest.content().getFirst());
        assertTrue(projected.stream().noneMatch(ToolResultMessage.class::isInstance));
        assertTrue(projected.stream().noneMatch(message -> message instanceof AssistantMessage assistant
                && assistant.toolCalls().stream()
                        .anyMatch(call -> call.name().equals("delegate_subtask"))));
    }

    /** Closes earlier incomplete pairs while still trimming the trailing open delegation batch. */
    @Test
    void closesEarlierIncompletePairsButNotTrailingOpenBatch() {
        ImageContent inlineImage = new ImageContent("aW5saW5l", "image/png");
        SessionEntry e1 = SessionEntry.message(
                "e1",
                "s",
                null,
                1,
                new UserMessage(List.of(TextContent.of("turn"), inlineImage), NOW),
                NOW.plusSeconds(1));
        SessionEntry oldCall = SessionEntry.message(
                "e2",
                "s",
                "e1",
                2,
                assistant("old call", ToolCall.of("old-1", "old_tool", JsonObject.empty())),
                NOW.plusSeconds(2));
        SessionEntry nextTurn = SessionEntry.message(
                "e3", "s", "e2", 3, UserMessage.text("next turn"), NOW.plusSeconds(3));
        SessionEntry delegate = SessionEntry.message(
                "e4",
                "s",
                "e3",
                4,
                assistant(
                        "delegate",
                        ToolCall.of("delegate-1", "delegate_subtask", JsonObject.empty())),
                NOW.plusSeconds(4));
        SessionTree tree = tree(List.of(e1, oldCall, nextTurn, delegate));

        List<Message> projected = new ContextProjection().projectBeforeEntry(
                tree,
                null,
                reference -> {
                    throw new AssertionError("inline omission must not invoke resolver");
                },
                false);

        List<ToolResultMessage> results = projected.stream()
                .filter(ToolResultMessage.class::isInstance)
                .map(ToolResultMessage.class::cast)
                .toList();
        assertEquals(1, results.size());
        assertEquals("old-1", results.getFirst().toolCallId());
        assertTrue(results.getFirst().isError());
        assertTrue(projected.stream().noneMatch(message -> message instanceof ToolResultMessage result
                && result.toolCallId().equals("delegate-1")));
        assertTrue(projected.stream().noneMatch(message -> message instanceof AssistantMessage assistant
                && assistant.toolCalls().stream()
                        .anyMatch(call -> call.name().equals("delegate_subtask"))));
        UserMessage first = assertInstanceOf(UserMessage.class, projected.getFirst());
        assertTrue(first.content().stream().noneMatch(AttachmentContent.class::isInstance));
        assertTrue(first.content().stream().anyMatch(block -> block instanceof TextContent text
                && text.text().equals("[omitted attachment: image/png]")));
    }

    /** Creates an assistant message carrying ordered tool calls. */
    private static AssistantMessage assistant(String text, ToolCall... calls) {
        List<ContentBlock> content = new ArrayList<>();
        content.add(TextContent.of(text));
        content.addAll(List.of(calls));
        return new AssistantMessage(
                content,
                "mock",
                "mock",
                "test",
                null,
                Usage.ZERO,
                StopReason.TOOL_USE,
                null,
                NOW,
                Duration.ZERO);
    }

    /** Creates a message entry whose attachments are persisted as durable references. */
    private static SessionEntry persistedEntry(
            String id,
            String parentId,
            long revision,
            Message message,
            AttachmentWriter writer) {
        return new SessionEntry(
                id,
                "s",
                parentId,
                revision,
                EntryType.MESSAGE,
                MessageCodec.toJson(message, writer),
                NOW.plusSeconds(revision));
    }

    /** Builds a Snapshot and tree for session {@code s}. */
    private static SessionTree tree(List<SessionEntry> entries) {
        String tipEntryId = entries.getLast().id();
        SessionSnapshot snapshot = new SessionSnapshot(
                SessionKey.of("s"),
                entries.size(),
                tipEntryId,
                null,
                "title",
                Map.of(),
                NOW,
                NOW.plusSeconds(entries.size()),
                null);
        return new SessionTree(snapshot, entries);
    }

    /** Encodes UTF-8 fixture bytes as base64. */
    private static String encode(String text) {
        return Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }
}
