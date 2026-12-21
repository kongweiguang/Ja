/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.application.media;

import static io.github.kongweiguang.ja.ai.application.media.MediaTestFixtures.base64;
import static io.github.kongweiguang.ja.ai.application.media.MediaTestFixtures.document;
import static io.github.kongweiguang.ja.ai.application.media.MediaTestFixtures.gif;
import static io.github.kongweiguang.ja.ai.application.media.MediaTestFixtures.jpeg;
import static io.github.kongweiguang.ja.ai.application.media.MediaTestFixtures.minimalPdf;
import static io.github.kongweiguang.ja.ai.application.media.MediaTestFixtures.png;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.model.DocumentContent;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Tests magic-number and structural checks against spoofed MIME declarations, invalid UTF-8, and
 * malformed JSON.
 *
 * @author kongweiguang
 */
class AttachmentMagicNumberTest {
    private final AttachmentReader reader = AttachmentReader.withDefaults();
    private final AttachmentPolicy policy = AttachmentPolicy.withDefaults();

    /** Verifies executable and HTML payloads cannot masquerade as PNG or PDF. */
    @Test
    void rejectsExecutableAndHtmlMasqueradingAsImagesOrPdf() {
        byte[] exe = new byte[] {'M', 'Z', (byte) 0x90, 0x00, 0x03, 0x00, 0x00, 0x00};
        byte[] html = "<html><body>not an image</body></html>"
                .getBytes(StandardCharsets.UTF_8);
        byte[] text = "just plain text".getBytes(StandardCharsets.UTF_8);

        assertInvalid(() -> reader.readImage(new ByteArrayInputStream(exe), "image/png"));
        assertInvalid(() -> reader.readImage(new ByteArrayInputStream(html), "image/png"));
        assertInvalid(() -> reader.readImage(new ByteArrayInputStream(text), "image/png"));
        assertInvalid(() -> reader.readDocument(
                new ByteArrayInputStream(exe), "fake.pdf", "application/pdf"));
        assertInvalid(() -> reader.readDocument(
                new ByteArrayInputStream(html), "fake.pdf", "application/pdf"));
        assertInvalid(() -> reader.readDocument(
                new ByteArrayInputStream(text), "fake.pdf", "application/pdf"));
    }

    /** Verifies supported image formats cannot masquerade as one another. */
    @Test
    void rejectsCrossFormatImageSpoofing() {
        byte[] pngBytes = png(2, 2);
        byte[] jpegBytes = jpeg(2, 2);
        byte[] gifBytes = gif(2, 2);

        assertInvalid(() -> reader.readImage(new ByteArrayInputStream(pngBytes), "image/jpeg"));
        assertInvalid(() -> reader.readImage(new ByteArrayInputStream(jpegBytes), "image/png"));
        assertInvalid(() -> reader.readImage(new ByteArrayInputStream(gifBytes), "image/webp"));
        assertInvalid(() -> reader.readImage(new ByteArrayInputStream(pngBytes), "image/gif"));

        assertInvalid(() -> policy.validate(
                new io.github.kongweiguang.ja.ai.domain.model.ImageContent(
                        base64(pngBytes), "image/jpeg")));
    }

    /** Verifies PDF, PNG, JPEG, and ZIP bytes cannot masquerade as text documents. */
    @Test
    void rejectsDisguisedBinaryHeadersInTextDocuments() {
        byte[] pdfBytes = minimalPdf();
        byte[] pngBytes = png(1, 1);
        byte[] jpegBytes = jpeg(1, 1);
        byte[] zipBytes = new byte[] {0x50, 0x4B, 0x03, 0x04, 0x14, 0x00, 0x00, 0x00};

        assertInvalid(() -> reader.readDocument(
                new ByteArrayInputStream(pdfBytes), "notes.txt", "text/plain"));
        assertInvalid(() -> reader.readDocument(
                new ByteArrayInputStream(pngBytes), "notes.md", "text/markdown"));
        assertInvalid(() -> reader.readDocument(
                new ByteArrayInputStream(jpegBytes), "rows.csv", "text/csv"));
        assertInvalid(() -> reader.readDocument(
                new ByteArrayInputStream(zipBytes), "notes.txt", "text/plain"));

        DocumentContent disguised = document(pdfBytes, "text/plain", "notes.txt");
        assertInvalid(() -> policy.validate(disguised));
    }

    /** Verifies invalid UTF-8 and embedded NUL bytes are rejected for text and JSON. */
    @Test
    void rejectsInvalidUtf8AndNulBytes() {
        byte[] malformedUtf8 = new byte[] {(byte) 0xC3, 0x28, 0x41};
        byte[] invalidStart = new byte[] {(byte) 0xFF, (byte) 0xFE, 0x41, 0x42};
        byte[] nulBytes = new byte[] {'a', 'b', 0x00, 'c', 'd'};

        assertInvalid(() -> reader.readDocument(
                new ByteArrayInputStream(malformedUtf8), "notes.txt", "text/plain"));
        assertInvalid(() -> reader.readDocument(
                new ByteArrayInputStream(invalidStart), "notes.md", "text/markdown"));
        assertInvalid(() -> reader.readDocument(
                new ByteArrayInputStream(nulBytes), "rows.csv", "text/csv"));

        assertInvalid(() -> reader.readDocument(
                new ByteArrayInputStream(malformedUtf8), "data.json", "application/json"));
        assertInvalid(() -> reader.readDocument(
                new ByteArrayInputStream(nulBytes), "data.json", "application/json"));
    }

    /** Verifies JSON validation rejects trailing garbage, multiple documents, and malformed input. */
    @Test
    void rejectsTrailingGarbageAndMalformedJson() {
        byte[] trailing = "{\"a\":1} trailing".getBytes(StandardCharsets.UTF_8);
        byte[] twoDocuments = "{\"a\":1}{\"b\":2}".getBytes(StandardCharsets.UTF_8);
        byte[] trailingComma = "{\"a\":1,}".getBytes(StandardCharsets.UTF_8);
        byte[] truncated = "{\"a\":[1,2".getBytes(StandardCharsets.UTF_8);
        byte[] emptyObject = new byte[] {'{', '}', ' ', 0x00};

        assertInvalid(() -> reader.readDocument(
                new ByteArrayInputStream(trailing), "data.json", "application/json"));
        assertInvalid(() -> reader.readDocument(
                new ByteArrayInputStream(twoDocuments), "data.json", "application/json"));
        assertInvalid(() -> reader.readDocument(
                new ByteArrayInputStream(trailingComma), "data.json", "application/json"));
        assertInvalid(() -> reader.readDocument(
                new ByteArrayInputStream(truncated), "data.json", "application/json"));
        assertInvalid(() -> reader.readDocument(
                new ByteArrayInputStream(emptyObject), "data.json", "application/json"));
        assertInvalid(() -> reader.readDocument(
                new ByteArrayInputStream(new byte[0]), "data.json", "application/json"));

        DocumentContent disguisedJson = document(Arrays.copyOf(
                minimalPdf(), 20), "application/json", "data.json");
        assertInvalid(() -> policy.validate(disguisedJson));
    }

    /** Asserts the supplied action fails with INVALID_ATTACHMENT / A0701. */
    private static void assertInvalid(org.junit.jupiter.api.function.Executable action) {
        JaException error = assertThrows(JaException.class, action);
        assertEquals(JaErrorCode.INVALID_ATTACHMENT, error.errorCode());
        assertEquals("A0701", error.code());
        assertFalse(error.getMessage() == null || error.getMessage().isBlank());
    }
}
