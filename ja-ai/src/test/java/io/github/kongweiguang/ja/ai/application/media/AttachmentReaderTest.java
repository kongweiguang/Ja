/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.application.media;

import static io.github.kongweiguang.ja.ai.application.media.MediaTestFixtures.base64;
import static io.github.kongweiguang.ja.ai.application.media.MediaTestFixtures.gif;
import static io.github.kongweiguang.ja.ai.application.media.MediaTestFixtures.jpeg;
import static io.github.kongweiguang.ja.ai.application.media.MediaTestFixtures.limits;
import static io.github.kongweiguang.ja.ai.application.media.MediaTestFixtures.minimalPdf;
import static io.github.kongweiguang.ja.ai.application.media.MediaTestFixtures.png;
import static io.github.kongweiguang.ja.ai.application.media.MediaTestFixtures.webpLossless;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.model.DocumentContent;
import io.github.kongweiguang.ja.ai.domain.model.ImageContent;
import io.github.kongweiguang.ja.ai.domain.model.MediaModality;
import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.Test;

/**
 * Tests bounded attachment reading, MIME normalization, safe file names, stream ownership, and
 * immediate limit-plus-one rejection for unknown or infinite streams.
 *
 * @author kongweiguang
 */
class AttachmentReaderTest {
    /** Verifies all supported image formats are read, validated, and normalized. */
    @Test
    void readsValidImagesAndNormalizesMimeType() {
        AttachmentReader reader = AttachmentReader.withDefaults();
        List<String> mimeTypes = List.of("image/png", "image/jpeg", "image/gif", "image/webp");
        List<byte[]> payloads = List.of(
                png(2, 3),
                jpeg(4, 5),
                gif(6, 7),
                webpLossless(8, 9));
        for (int index = 0; index < mimeTypes.size(); index++) {
            String mimeType = mimeTypes.get(index);
            byte[] bytes = payloads.get(index);
            ImageContent content = reader.readImage(
                    new ByteArrayInputStream(bytes),
                    "  " + mimeType.toUpperCase(Locale.ROOT) + " ; charset=binary ");
            assertEquals(mimeType, content.mimeType());
            assertEquals(MediaModality.IMAGE, content.modality());
            assertArrayEquals(bytes, Base64.getDecoder().decode(content.base64Data()));
        }
    }

    /** Verifies PDF, text, Markdown, CSV, and JSON documents are read with safe names. */
    @Test
    void readsValidDocuments() {
        AttachmentReader reader = AttachmentReader.withDefaults();
        List<String> mimeTypes = List.of(
                "application/pdf",
                "text/plain",
                "text/markdown",
                "text/csv",
                "application/json");
        List<String> names = List.of(
                "report.pdf", "notes.txt", "readme.md", "rows.csv", "data.json");
        List<byte[]> payloads = List.of(
                minimalPdf(),
                "Hello 世界\n".getBytes(StandardCharsets.UTF_8),
                "# Title\n\nBody\n".getBytes(StandardCharsets.UTF_8),
                "name,value\nalpha,1\n".getBytes(StandardCharsets.UTF_8),
                "{\"ok\":true,\"items\":[1,2,3]}".getBytes(StandardCharsets.UTF_8));
        for (int index = 0; index < mimeTypes.size(); index++) {
            String mimeType = mimeTypes.get(index);
            byte[] bytes = payloads.get(index);
            DocumentContent content = reader.readDocument(
                    new ByteArrayInputStream(bytes),
                    names.get(index),
                    " " + mimeType.toUpperCase(Locale.ROOT) + "; charset=utf-8 ");
            assertEquals(mimeType, content.mimeType());
            assertEquals(names.get(index), content.fileName());
            MediaModality expected = "application/pdf".equals(mimeType)
                    ? MediaModality.PDF
                    : MediaModality.TEXT_DOCUMENT;
            assertEquals(expected, content.modality());
            assertArrayEquals(bytes, Base64.getDecoder().decode(content.base64Data()));
        }
    }

    /** Verifies streams with unknown length and zero available() are read to EOF. */
    @Test
    void readsUnknownLengthStreamToEof() throws IOException {
        byte[] bytes = png(3, 4);
        InputStream unknownLength = new FilterInputStream(new ByteArrayInputStream(bytes)) {
            @Override
            public int available() {
                return 0;
            }
        };
        ImageContent content = AttachmentReader.withDefaults()
                .readImage(unknownLength, "image/png");
        assertArrayEquals(bytes, Base64.getDecoder().decode(content.base64Data()));
    }

    /** Verifies an input stream exactly at the byte limit is accepted. */
    @Test
    void acceptsExactFileLimit() {
        byte[] bytes = png(1, 1);
        AttachmentReader reader = new AttachmentReader(
                limits(bytes.length, bytes.length, 8, 16, "image/png"));
        ImageContent content = reader.readImage(new ByteArrayInputStream(bytes), "image/png");
        assertArrayEquals(bytes, Base64.getDecoder().decode(content.base64Data()));
    }

    /** Verifies limit-plus-one bytes are rejected without draining an infinite stream. */
    @Test
    void rejectsLimitPlusOneWithoutReadingRemainingInfiniteStream() {
        long maxFileBytes = 32;
        AttachmentReader reader = new AttachmentReader(
                limits(maxFileBytes, maxFileBytes, 8, 16, "image/png"));
        InfiniteInputStream infinite = new InfiniteInputStream(maxFileBytes + 1);
        JaException error = assertThrows(
                JaException.class,
                () -> reader.readImage(infinite, "image/png"));
        assertEquals(JaErrorCode.ATTACHMENT_TOO_LARGE, error.errorCode());
        assertEquals("A0702", error.code());
        assertEquals(413, error.httpStatus());
        assertEquals(maxFileBytes + 1, infinite.bytesRead);
    }

    /** Verifies the caller-owned stream is never closed on success or failure. */
    @Test
    void doesNotCloseCallerStream() {
        byte[] bytes = png(1, 1);
        TrackingStream successStream = new TrackingStream(bytes);
        AttachmentReader.withDefaults().readImage(successStream, "image/png");
        assertFalse(successStream.closed);

        TrackingStream failingStream = new TrackingStream(bytes);
        AttachmentReader tooSmall = new AttachmentReader(
                limits(10, 10, 8, 16, "image/png"));
        assertThrows(
                JaException.class,
                () -> tooSmall.readImage(failingStream, "image/png"));
        assertFalse(failingStream.closed);
    }

    /** Verifies empty streams are rejected for both images and documents. */
    @Test
    void rejectsEmptyStreams() {
        AttachmentReader reader = AttachmentReader.withDefaults();
        JaException imageError = assertThrows(
                JaException.class,
                () -> reader.readImage(new ByteArrayInputStream(new byte[0]), "image/png"));
        assertEquals(JaErrorCode.INVALID_ATTACHMENT, imageError.errorCode());

        JaException documentError = assertThrows(
                JaException.class,
                () -> reader.readDocument(
                        new ByteArrayInputStream(new byte[0]), "notes.txt", "text/plain"));
        assertEquals(JaErrorCode.INVALID_ATTACHMENT, documentError.errorCode());
    }

    /** Verifies path traversal, separators, control characters, and overlong names are rejected. */
    @Test
    void rejectsUnsafeFileNames() {
        AttachmentReader reader = AttachmentReader.withDefaults();
        byte[] text = "safe text".getBytes(StandardCharsets.UTF_8);
        List<String> unsafeNames = List.of(
                "",
                "   ",
                ".",
                "..",
                "../secret.txt",
                "..\\secret.txt",
                "dir/notes.txt",
                "dir\\notes.txt",
                "notes..txt",
                "bad\nname.txt",
                "bad\rname.txt",
                "bad\u0000name.txt",
                "bad\u007fname.txt",
                "a".repeat(256));
        for (String fileName : unsafeNames) {
            TrackingStream stream = new TrackingStream(text);
            JaException error = assertThrows(
                    JaException.class,
                    () -> reader.readDocument(stream, fileName, "text/plain"));
            assertEquals(JaErrorCode.INVALID_ATTACHMENT, error.errorCode());
            assertFalse(stream.closed);
        }
        DocumentContent valid = reader.readDocument(
                new ByteArrayInputStream(text), "report_2024-final.txt", "text/plain");
        assertEquals("report_2024-final.txt", valid.fileName());
    }

    /** Verifies unsupported MIME types and disallowed policy limits fail with A0415. */
    @Test
    void rejectsUnsupportedMimeAndDisallowedLimits() {
        AttachmentReader pngOnly = new AttachmentReader(
                limits(1024, 1024, 8, 16, "image/png"));
        assertNotNull(pngOnly.readImage(
                new ByteArrayInputStream(png(1, 1)), "image/png; charset=utf-8"));

        assertUnsupported(() -> pngOnly.readImage(
                new ByteArrayInputStream(jpeg(1, 1)), "image/jpeg"));
        assertUnsupported(() -> pngOnly.readImage(
                new ByteArrayInputStream(png(1, 1)), "image/svg+xml"));
        assertUnsupported(() -> pngOnly.readImage(
                new ByteArrayInputStream(minimalPdf()), "application/pdf"));
        assertUnsupported(() -> pngOnly.readDocument(
                new ByteArrayInputStream("text".getBytes(StandardCharsets.UTF_8)),
                "notes.txt",
                "text/plain"));
        assertUnsupported(() -> pngOnly.readDocument(
                new ByteArrayInputStream(minimalPdf()), "report.pdf", "image/png"));

        JaException blankMime = assertThrows(
                JaException.class,
                () -> pngOnly.readImage(new ByteArrayInputStream(png(1, 1)), "   "));
        assertEquals(JaErrorCode.INVALID_ATTACHMENT, blankMime.errorCode());
    }

    /** Verifies declared MIME mismatches against real bytes fail with A0701 without leaking bytes. */
    @Test
    void rejectsDeclaredMimeMismatchWithoutLeakingPayload() {
        AttachmentReader reader = AttachmentReader.withDefaults();
        byte[] pdfBytes = minimalPdf();
        String pdfBase64 = base64(pdfBytes);
        JaException imageError = assertThrows(
                JaException.class,
                () -> reader.readImage(new ByteArrayInputStream(pdfBytes), "image/png"));
        assertEquals(JaErrorCode.INVALID_ATTACHMENT, imageError.errorCode());
        assertFalse(imageError.getMessage().contains(pdfBase64));

        byte[] pngBytes = png(1, 1);
        String pngBase64 = base64(pngBytes);
        JaException documentError = assertThrows(
                JaException.class,
                () -> reader.readDocument(
                        new ByteArrayInputStream(pngBytes), "notes.txt", "text/plain"));
        assertEquals(JaErrorCode.INVALID_ATTACHMENT, documentError.errorCode());
        assertFalse(documentError.getMessage().contains(pngBase64));
    }

    /** Asserts the supplied action fails with UNSUPPORTED_MEDIA / A0415. */
    private static void assertUnsupported(org.junit.jupiter.api.function.Executable action) {
        JaException error = assertThrows(JaException.class, action);
        assertEquals(JaErrorCode.UNSUPPORTED_MEDIA, error.errorCode());
        assertEquals("A0415", error.code());
    }

    /** Infinite stream that fails loudly if the reader requests more than the allowed probe bytes. */
    private static final class InfiniteInputStream extends InputStream {
        private final long maximumBytes;
        private long bytesRead;

        private InfiniteInputStream(long maximumBytes) {
            this.maximumBytes = maximumBytes;
        }

        @Override
        public int read() {
            if (bytesRead + 1 > maximumBytes) {
                throw new AssertionError("reader consumed beyond the bounded probe limit");
            }
            bytesRead++;
            return 0;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) {
            if (bytesRead + length > maximumBytes) {
                throw new AssertionError("reader consumed beyond the bounded probe limit");
            }
            for (int index = 0; index < length; index++) {
                buffer[offset + index] = 0;
            }
            bytesRead += length;
            return length;
        }
    }

    /** Byte-array stream that records whether the reader closed it. */
    private static final class TrackingStream extends ByteArrayInputStream {
        private boolean closed;

        private TrackingStream(byte[] bytes) {
            super(bytes);
        }

        @Override
        public void close() throws IOException {
            closed = true;
            super.close();
        }
    }
}
