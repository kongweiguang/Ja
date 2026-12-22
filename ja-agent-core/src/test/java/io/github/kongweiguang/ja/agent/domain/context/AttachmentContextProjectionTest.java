/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.context;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.AttachmentContent;
import io.github.kongweiguang.ja.ai.domain.model.DocumentContent;
import io.github.kongweiguang.ja.ai.domain.model.ImageContent;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.agent.domain.session.AttachmentRef;
import io.github.kongweiguang.ja.agent.domain.session.AttachmentResolver;
import io.github.kongweiguang.ja.agent.domain.session.AttachmentWriter;
import io.github.kongweiguang.ja.agent.domain.session.CompactionPayload;
import io.github.kongweiguang.ja.agent.domain.session.MessageCodec;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.domain.session.SessionTree;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Verifies retained attachment reference materialization and compaction-boundary isolation.
 *
 * @author kongweiguang
 */
class AttachmentContextProjectionTest {
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private static final String SHA = "a".repeat(64);

    /** Materializes only attachments retained after the latest compaction boundary. */
    @Test
    void materializesRetainedAttachmentReferencesWithoutLoadingCompactedAwayAttachments() {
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
        ImageContent oldImage = new ImageContent(encode("old-image"), "image/png");
        SessionEntry oldUser = persistedEntry(
                "e1",
                null,
                1,
                new UserMessage(List.of(TextContent.of("old"), oldImage), NOW),
                writer,
                "s");
        SessionEntry oldAnswer = SessionEntry.message(
                "e2", "s", "e1", 2, UserMessage.text("old-answer"), NOW.plusSeconds(2));
        ImageContent keptImage = new ImageContent(encode("kept-image"), "image/png");
        DocumentContent keptDocument = new DocumentContent(
                encode("%PDF-1.4 kept"), "application/pdf", "kept.pdf");
        SessionEntry retainedUser = persistedEntry(
                "e3",
                "e2",
                3,
                new UserMessage(
                        List.of(TextContent.of("latest"), keptImage, keptDocument),
                        NOW.plusSeconds(3)),
                writer,
                "s");
        SessionEntry compaction = SessionEntry.compaction(
                "e4",
                "s",
                "e3",
                4,
                new CompactionPayload("e3", "retained summary", 500, 100),
                NOW.plusSeconds(4));
        SessionTree tree = tree("e4", List.of(oldUser, oldAnswer, retainedUser, compaction));

        List<AttachmentRef> resolvedReferences = new ArrayList<>();
        AttachmentResolver resolver = reference -> {
            resolvedReferences.add(reference);
            return stored.get(reference.attachmentId());
        };

        List<Message> projected = new ContextProjection().project(tree, resolver);

        assertEquals(List.of(written.get(1), written.get(2)), resolvedReferences);
        assertEquals(2, projected.size());
        UserMessage summary = assertInstanceOf(UserMessage.class, projected.getFirst());
        assertTrue(((TextContent) summary.content().getFirst()).text().contains("retained summary"));
        UserMessage latest = assertInstanceOf(UserMessage.class, projected.get(1));
        assertEquals(3, latest.content().size());
        assertEquals(TextContent.of("latest"), latest.content().get(0));
        assertEquals(keptImage, latest.content().get(1));
        assertEquals(keptDocument, latest.content().get(2));
        assertTrue(projected.stream().noneMatch(message -> message instanceof UserMessage user
                && user.content().stream().anyMatch(block -> block instanceof ImageContent image
                        && image.base64Data().equals(oldImage.base64Data()))));
    }

    /** Verifies compaction-facing projection safely replaces attachment bodies without a resolver. */
    @Test
    void compactionViewDoesNotRequireResolverOrLeakBase64IntoSummary() {
        String imageBase64 = encode("old-image");
        SessionEntry e1 = SessionEntry.message(
                "e1",
                "s",
                null,
                1,
                new UserMessage(
                        List.of(
                                TextContent.of("old"),
                                new ImageContent(imageBase64, "image/png")),
                        NOW),
                NOW.plusSeconds(1));
        SessionEntry e2 = SessionEntry.message(
                "e2", "s", "e1", 2, UserMessage.text("recent"), NOW.plusSeconds(2));
        SessionEntry e3 = SessionEntry.message(
                "e3", "s", "e2", 3, UserMessage.text("latest"), NOW.plusSeconds(3));
        SessionTree tree = tree("e3", List.of(e1, e2, e3));

        CompactionOutcome outcome = new DefaultCompactionStrategy().compact(
                tree,
                ContextPolicy.fromBudget(new ContextBudget(100, 10, 0.80, 1)),
                CompactionRequest.manual(),
                0L,
                1_000L,
                EstimateSource.HEURISTIC,
                CancellationToken.none());

        assertTrue(outcome.isApplied());
        assertTrue(!outcome.payload().summary().contains(imageBase64));
        List<Message> view = new ContextProjection().projectForCompaction(tree);
        assertTrue(view.stream().noneMatch(message -> message instanceof UserMessage user
                && user.content().stream().anyMatch(block -> block instanceof AttachmentContent)));
        assertTrue(view.stream().anyMatch(message -> message instanceof UserMessage user
                && user.content().stream().anyMatch(block -> block instanceof TextContent text
                        && text.text().startsWith("[omitted attachment: image/png"))));
    }

    /** Creates a message entry whose attachments are persisted as durable references. */
    private static SessionEntry persistedEntry(
            String id,
            String parentId,
            long revision,
            Message message,
            AttachmentWriter writer,
            String sessionId) {
        JsonObject payload = MessageCodec.toJson(message, writer);
        return new SessionEntry(
                id,
                sessionId,
                parentId,
                revision,
                io.github.kongweiguang.ja.agent.domain.session.EntryType.MESSAGE,
                payload,
                NOW.plusSeconds(revision));
    }

    /** Builds a Snapshot and tree for session {@code s}. */
    private static SessionTree tree(String tipEntryId, List<SessionEntry> entries) {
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
