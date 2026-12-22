/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.run.RunKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.DocumentContent;
import io.github.kongweiguang.ja.ai.domain.model.ImageContent;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/**
 * Verifies tool output cropping measures only text and preserves binary attachment blocks verbatim.
 *
 * @author kongweiguang
 */
class AttachmentToolProjectionTest {
    /** Crops oversized text while preserving image and document attachments byte-for-byte. */
    @Test
    void cropsOnlyTextAndPreservesAttachmentsIntact() {
        String head = "HEAD-" + "a".repeat(1000);
        String tail = "TAIL-" + "b".repeat(1000);
        String largeText = head + "中".repeat(40_000) + tail;
        ImageContent image = new ImageContent(largeBase64("image-payload"), "image/png");
        DocumentContent document = new DocumentContent(
                largeBase64("document-payload"), "application/pdf", "large.pdf");
        ToolResult original = ToolResult.of(
                List.of(TextContent.of(largeText), image, document), null, false);

        ToolResult projected = new DefaultToolOutputProjector()
                .project(context(), tool(ToolFlags.defaults()), original);

        assertEquals(3, projected.content().size());
        TextContent cropped = assertInstanceOf(TextContent.class, projected.content().get(0));
        assertTrue(cropped.text().startsWith("HEAD-"));
        assertTrue(cropped.text().endsWith(tail));
        assertTrue(cropped.text().contains("reason=BYTE_LIMIT"));
        assertFalse(cropped.text().contains(image.base64Data()));
        assertFalse(cropped.text().contains(document.base64Data()));
        assertTrue(utf8Length(cropped.text()) <= DefaultToolOutputProjector.DEFAULT_MAX_BYTES);
        assertEquals(image, projected.content().get(1));
        assertEquals(document, projected.content().get(2));
        JsonObject truncation = ((JsonObject) projected.details()).getObject("truncation");
        assertEquals("BYTE_LIMIT", truncation.getString("reason"));
    }

    /** Crops line-overflow text while keeping attachments untouched. */
    @Test
    void lineCroppingPreservesAttachments() {
        String largeLines = IntStream.range(0, 2500)
                .mapToObj(index -> "line-" + index)
                .collect(Collectors.joining("\n"));
        ImageContent image = new ImageContent("aW1hZ2U=", "image/png");
        DocumentContent document = new DocumentContent("dGV4dA==", "text/plain", "notes.txt");
        ToolResult original = ToolResult.of(
                List.of(TextContent.of(largeLines), image, document), null, false);

        ToolResult projected = new DefaultToolOutputProjector()
                .project(context(), tool(ToolFlags.defaults()), original);

        TextContent cropped = assertInstanceOf(TextContent.class, projected.content().getFirst());
        assertTrue(cropped.text().startsWith("line-0\n"));
        assertTrue(cropped.text().endsWith("line-2499"));
        assertTrue(cropped.text().contains("reason=LINE_LIMIT"));
        assertEquals(image, projected.content().get(1));
        assertEquals(document, projected.content().get(2));
    }

    /** Excludes attachment bytes from budget measurement so small text returns the original result. */
    @Test
    void attachmentPayloadDoesNotTriggerCroppingForSmallText() {
        ImageContent image = new ImageContent("A".repeat(200_000), "image/png");
        DocumentContent document = new DocumentContent(
                "A".repeat(200_000), "text/plain", "huge.txt");
        ToolResult result = ToolResult.of(
                List.of(TextContent.of("ok"), image, document), null, false);

        ToolResult projected = new DefaultToolOutputProjector()
                .project(context(), tool(ToolFlags.defaults()), result);

        assertSame(result, projected);
        assertEquals(image, projected.content().get(1));
        assertEquals(document, projected.content().get(2));
    }

    /** Keeps non-prunable results identical even when oversized text sits next to attachments. */
    @Test
    void nonPrunableResultKeepsAttachmentsAndTextUnchanged() {
        ImageContent image = new ImageContent("aW1hZ2U=", "image/png");
        ToolResult result = ToolResult.of(
                List.of(
                        TextContent.of("x".repeat(DefaultToolOutputProjector.DEFAULT_MAX_BYTES + 1)),
                        image),
                null,
                false);

        ToolResult projected = new DefaultToolOutputProjector()
                .project(context(), tool(ToolFlags.builder().prunable(false).build()), result);

        assertSame(result, projected);
        assertEquals(image, projected.content().get(1));
    }

    /** Creates deterministic large base64 payload text. */
    private static String largeBase64(String seed) {
        return Base64.getEncoder().encodeToString(
                seed.repeat(6000).getBytes(StandardCharsets.UTF_8));
    }

    /** Creates explicit call context for the projector port. */
    private static ToolCallContext context() {
        SessionKey sessionKey = SessionKey.of("session");
        return new ToolCallContext(
                sessionKey, RunKey.of(sessionKey, "run"), "call", "exec-call", 0, null, null);
    }

    /** Creates a tool with the supplied pruning flags. */
    private static AgentTool tool(ToolFlags flags) {
        return Tools.define(
                "tool",
                "tool",
                JsonObject.builder().put("type", "object").build(),
                flags,
                (context, arguments, cancellation, updates) -> CompletableFuture.completedFuture(
                        ToolResult.text("unused")));
    }

    /** Counts actual UTF-8 bytes rather than Java characters. */
    private static int utf8Length(String text) {
        return text.getBytes(StandardCharsets.UTF_8).length;
    }
}
