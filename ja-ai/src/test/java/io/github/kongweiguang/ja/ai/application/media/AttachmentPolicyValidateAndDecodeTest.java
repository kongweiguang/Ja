/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.application.media;

import static io.github.kongweiguang.ja.ai.application.media.MediaTestFixtures.base64;
import static io.github.kongweiguang.ja.ai.application.media.MediaTestFixtures.document;
import static io.github.kongweiguang.ja.ai.application.media.MediaTestFixtures.image;
import static io.github.kongweiguang.ja.ai.application.media.MediaTestFixtures.minimalPdf;
import static io.github.kongweiguang.ja.ai.application.media.MediaTestFixtures.png;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.model.AttachmentContent;
import io.github.kongweiguang.ja.ai.domain.model.DocumentContent;
import io.github.kongweiguang.ja.ai.domain.model.ImageContent;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Verifies single-pass attachment validation returns reusable decoded bytes and SHA-256 digests.
 *
 * @author kongweiguang
 */
class AttachmentPolicyValidateAndDecodeTest {
    /** Verifies valid PNG, PDF, and text attachments return exact bytes and digests by identity. */
    @Test
    void returnsDecodedBytesAndSha256ForValidAttachments() throws Exception {
        byte[] pngBytes = png(2, 2);
        byte[] pdfBytes = minimalPdf();
        byte[] textBytes = "hello validated attachment".getBytes(StandardCharsets.UTF_8);
        ImageContent image = image(pngBytes, "image/png");
        DocumentContent pdf = document(pdfBytes, "application/pdf", "report.pdf");
        DocumentContent text = document(textBytes, "text/plain", "notes.txt");
        List<Message> messages =
                List.of(new UserMessage(List.of(image, pdf, text)));

        Map<AttachmentContent, ValidatedAttachment> validated =
                AttachmentPolicy.withDefaults()
                        .validateAndDecode(
                                messages, ModelCapabilities.anthropicOfficialDefaults());

        assertTrue(validated instanceof IdentityHashMap);
        assertEquals(3, validated.size());
        assertValidated(validated.get(image), image, pngBytes);
        assertValidated(validated.get(pdf), pdf, pdfBytes);
        assertValidated(validated.get(text), text, textBytes);

        ImageContent equalButDistinct =
                new ImageContent(image.base64Data(), image.mimeType());
        assertFalse(validated.containsKey(equalButDistinct));
    }

    /** Verifies malformed media fails during the same pass instead of returning partial results. */
    @Test
    void rejectsInvalidAttachmentsBeforeReturning() {
        ImageContent invalid =
                new ImageContent(base64(new byte[] {1, 2, 3, 4}), "image/png");
        List<Message> messages = List.of(new UserMessage(List.of(invalid)));

        JaException error =
                assertThrows(
                        JaException.class,
                        () -> AttachmentPolicy.withDefaults()
                                .validateAndDecode(
                                        messages,
                                        ModelCapabilities.anthropicOfficialDefaults()));
        assertEquals(JaErrorCode.INVALID_ATTACHMENT, error.errorCode());
        assertEquals("A0701", error.code());
    }

    /** Asserts one result carries the same content, exact bytes, digest, and defensive copies. */
    private static void assertValidated(
            ValidatedAttachment validated,
            AttachmentContent content,
            byte[] expectedBytes)
            throws Exception {
        assertSame(content, validated.content());
        assertArrayEquals(expectedBytes, validated.decodedBytes());
        assertEquals(sha256Hex(expectedBytes), validated.sha256Hex());

        byte[] mutatedCopy = validated.decodedBytes();
        mutatedCopy[0] ^= 0xFF;
        assertArrayEquals(expectedBytes, validated.decodedBytes());
    }

    /** Computes the expected lowercase SHA-256 hex digest independently of the production code. */
    private static String sha256Hex(byte[] bytes) throws Exception {
        return HexFormat.of()
                .formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
