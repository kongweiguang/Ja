/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.session;

import io.github.kongweiguang.ja.agent.session.attachment.AttachmentRef;
import io.github.kongweiguang.ja.agent.session.attachment.AttachmentResolver;
import io.github.kongweiguang.ja.agent.session.attachment.AttachmentWriter;
import io.github.kongweiguang.ja.agent.store.codec.MessageCodec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JsonArray;
import io.github.kongweiguang.ja.ai.json.JsonNull;
import io.github.kongweiguang.ja.ai.json.JsonNumber;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.json.JsonString;
import io.github.kongweiguang.ja.ai.json.JsonValue;
import io.github.kongweiguang.ja.ai.model.AttachmentContent;
import io.github.kongweiguang.ja.ai.model.DocumentContent;
import io.github.kongweiguang.ja.ai.model.ImageContent;
import io.github.kongweiguang.ja.ai.model.MediaModality;
import io.github.kongweiguang.ja.ai.model.Message;
import io.github.kongweiguang.ja.ai.model.TextContent;
import io.github.kongweiguang.ja.ai.model.Usage;
import io.github.kongweiguang.ja.ai.model.UserMessage;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Verifies inline document compatibility and durable attachment-reference encoding in the message
 * codec, including metadata extraction and missing-resolver fail-fast behavior.
 *
 * @author kongweiguang
 */
class MessageCodecAttachmentTest {
    private static final Instant TIMESTAMP = Instant.parse("2026-01-01T02:03:04.567Z");
    private static final byte[] IMAGE_BYTES = {1, 2, 3, 4, 5};
    private static final byte[] PDF_BYTES = "%PDF-1.4 sample document".getBytes(StandardCharsets.UTF_8);
    private static final String IMAGE_BASE64 = Base64.getEncoder().encodeToString(IMAGE_BYTES);
    private static final String PDF_BASE64 = Base64.getEncoder().encodeToString(PDF_BYTES);

    /** Verifies legacy inline image and new inline document blocks round-trip without a writer. */
    @Test
    void inlineDocumentAndImageRoundTripWithoutExternalization() {
        ImageContent image = new ImageContent(IMAGE_BASE64, "image/png");
        DocumentContent document = new DocumentContent(PDF_BASE64, "application/pdf", "report.pdf");
        UserMessage message = new UserMessage(
                List.of(TextContent.of("hello"), image, document), TIMESTAMP);

        JsonObject json = MessageCodec.toJson(message);

        JsonArray content = json.getArray("content");
        assertNotNull(content);
        assertEquals(3, content.size());
        assertEquals("image", ((JsonObject) content.get(1)).getString("type"));
        JsonObject documentJson = (JsonObject) content.get(2);
        assertEquals("document", documentJson.getString("type"));
        assertEquals(PDF_BASE64, documentJson.getString("base64Data"));
        assertEquals("application/pdf", documentJson.getString("mimeType"));
        assertEquals("report.pdf", documentJson.getString("fileName"));
        assertTrue(MessageCodec.extractAttachmentRefs(json).isEmpty());

        Message decoded = MessageCodec.fromJson(json);
        assertEquals(message, decoded);
        Message decodedWithResolver = MessageCodec.fromJson(json, reference -> {
            throw new AssertionError("inline content must not invoke the resolver");
        });
        assertEquals(message, decodedWithResolver);
    }

    /** Verifies writer references, metadata extraction, resolver materialization, and failure without resolver. */
    @Test
    void attachmentReferencesRoundTripThroughWriterAndResolver() {
        ImageContent image = new ImageContent(IMAGE_BASE64, "image/png");
        DocumentContent document = new DocumentContent(PDF_BASE64, "application/pdf", "report.pdf");
        UserMessage message = new UserMessage(
                List.of(TextContent.of("attached"), image, document), TIMESTAMP);
        RecordingWriter writer = new RecordingWriter();

        JsonObject json = MessageCodec.toJson(message, writer);

        assertFalse(json.toString().contains(IMAGE_BASE64), "externalized JSON must not embed image base64");
        assertFalse(json.toString().contains(PDF_BASE64), "externalized JSON must not embed document base64");
        JsonArray content = json.getArray("content");
        assertEquals(3, content.size());
        JsonObject imageRefJson = (JsonObject) content.get(1);
        JsonObject documentRefJson = (JsonObject) content.get(2);
        assertEquals("attachment", imageRefJson.getString("type"));
        assertEquals("attachment", documentRefJson.getString("type"));
        assertEquals("IMAGE", imageRefJson.getString("modality"));
        assertInstanceOf(JsonNull.class, imageRefJson.get("fileName"));
        assertEquals("PDF", documentRefJson.getString("modality"));
        assertEquals("report.pdf", documentRefJson.getString("fileName"));
        assertEquals(2, writer.refs.size());
        assertEquals(IMAGE_BYTES.length, jsonLong(imageRefJson, "sizeBytes"));
        assertEquals(writer.refs.getFirst().sha256(), imageRefJson.getString("sha256"));

        List<AttachmentRef> extracted = MessageCodec.extractAttachmentRefs(json);
        assertEquals(writer.refs, extracted);
        assertEquals(MediaModality.IMAGE, extracted.getFirst().modality());
        assertNull(extracted.getFirst().fileName());
        assertEquals("report.pdf", extracted.get(1).fileName());
        assertEquals(64, extracted.get(1).sha256().length());

        List<AttachmentRef> resolvedReferences = new ArrayList<>();
        AttachmentResolver resolver = reference -> {
            resolvedReferences.add(reference);
            AttachmentContent resolved = writer.attachments.get(reference.attachmentId());
            assertNotNull(resolved, "resolver must be called with the persisted reference");
            return resolved;
        };
        Message decoded = MessageCodec.fromJson(json, resolver);
        assertEquals(message, decoded);
        assertEquals(writer.refs, resolvedReferences);

        JaException missingResolver = assertThrows(JaException.class, () -> MessageCodec.fromJson(json));
        assertEquals(JaErrorCode.PROTOCOL_ERROR, missingResolver.errorCode());
        assertTrue(missingResolver.getMessage().contains("AttachmentResolver is required"));

        JaException nullMaterialized = assertThrows(
                JaException.class, () -> MessageCodec.fromJson(json, reference -> null));
        assertEquals(JaErrorCode.PROTOCOL_ERROR, nullMaterialized.errorCode());
    }

    /** Verifies metadata extraction ignores non-attachment blocks and reports malformed references. */
    @Test
    void extractAttachmentRefsPreservesOrderAndValidatesReferenceFields() {
        ImageContent image = new ImageContent(IMAGE_BASE64, "image/png");
        DocumentContent document = new DocumentContent(PDF_BASE64, "application/pdf", "report.pdf");
        UserMessage message = new UserMessage(List.of(image, document), TIMESTAMP);
        RecordingWriter writer = new RecordingWriter();
        JsonObject json = MessageCodec.toJson(message, writer);

        List<AttachmentRef> refs = MessageCodec.extractAttachmentRefs(json);
        assertEquals(2, refs.size());
        assertEquals(writer.refs, refs);
        assertNull(refs.getFirst().fileName());
        assertEquals("report.pdf", refs.get(1).fileName());
        assertEquals(IMAGE_BYTES.length, refs.getFirst().sizeBytes());

        JsonObject broken = JsonObject.builder()
                .put("type", "user")
                .put("content", JsonArray.of(JsonObject.builder()
                        .put("type", "attachment")
                        .put("attachmentId", "att-1")
                        .put("modality", "IMAGE")
                        .put("mimeType", "image/png")
                        .put("fileName", (JsonValue) JsonNull.INSTANCE)
                        .put("sizeBytes", 5)
                        .put("sha256", "not-a-digest")
                        .build()))
                .build();
        JaException malformed = assertThrows(
                JaException.class, () -> MessageCodec.extractAttachmentRefs(broken));
        assertEquals(JaErrorCode.PROTOCOL_ERROR, malformed.errorCode());
        assertThrows(JaException.class, () -> MessageCodec.extractAttachmentRefs(JsonString.of("not-an-object")));
    }

    /** Verifies the public usage helpers round-trip every accounting component. */
    @Test
    void publicUsageJsonHelpersRoundTrip() {
        Usage usage = new Usage(11, 7, 3, 2, 4, 18);

        JsonObject json = MessageCodec.usageToJson(usage);

        assertEquals(usage, MessageCodec.usageFromJson(json));
        assertEquals(11, jsonLong(json, "inputTokens"));
        assertEquals(18, jsonLong(json, "totalTokens"));
    }

    /** Reads one exact integer JSON field through the immutable number value. */
    private static long jsonLong(JsonObject object, String field) {
        return ((JsonNumber) object.get(field)).value().longValueExact();
    }

    /** Test writer computing deterministic references and retaining original content for resolution. */
    private static final class RecordingWriter implements AttachmentWriter {
        private final List<AttachmentRef> refs = new ArrayList<>();
        private final Map<String, AttachmentContent> attachments = new LinkedHashMap<>();

        /** Writes one attachment reference with a real SHA-256 digest of the decoded bytes. */
        @Override
        public AttachmentRef write(AttachmentContent content) {
            byte[] bytes = Base64.getDecoder().decode(content.base64Data());
            String attachmentId = "att-" + (refs.size() + 1);
            String fileName = content instanceof DocumentContent document ? document.fileName() : null;
            AttachmentRef reference = new AttachmentRef(
                    attachmentId,
                    content.modality(),
                    content.mimeType(),
                    fileName,
                    bytes.length,
                    sha256(bytes));
            refs.add(reference);
            attachments.put(attachmentId, content);
            return reference;
        }

        /** Computes the lowercase hexadecimal SHA-256 digest required by AttachmentRef. */
        private static String sha256(byte[] bytes) {
            try {
                return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            } catch (NoSuchAlgorithmException error) {
                throw new AssertionError(error);
            }
        }
    }
}
