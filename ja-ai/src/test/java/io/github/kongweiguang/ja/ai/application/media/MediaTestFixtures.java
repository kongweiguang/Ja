/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.application.media;

import io.github.kongweiguang.ja.ai.domain.model.AttachmentLimits;
import io.github.kongweiguang.ja.ai.domain.model.DocumentContent;
import io.github.kongweiguang.ja.ai.domain.model.ImageContent;
import io.github.kongweiguang.ja.ai.domain.model.MediaModality;
import io.github.kongweiguang.ja.ai.domain.model.ModelCapabilities;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Set;

/**
 * Shared deterministic media fixtures and builders for attachment tests.
 *
 * @author kongweiguang
 */
final class MediaTestFixtures {
    private MediaTestFixtures() {
    }

    /** Builds a structurally valid 33-byte PNG header with the requested IHDR dimensions. */
    static byte[] png(int width, int height) {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        output.writeBytes(new byte[] {
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
        });
        writeUInt32BE(output, 13L);
        output.writeBytes("IHDR".getBytes(StandardCharsets.US_ASCII));
        writeUInt32BE(output, Integer.toUnsignedLong(width));
        writeUInt32BE(output, Integer.toUnsignedLong(height));
        output.write(8);
        output.write(6);
        output.write(0);
        output.write(0);
        output.write(0);
        writeUInt32BE(output, 0L);
        return output.toByteArray();
    }

    /** Builds a JPEG with SOI, a one-component SOF0 frame, an SOS scan, entropy data, and EOI. */
    static byte[] jpeg(int width, int height) {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        output.writeBytes(new byte[] {(byte) 0xFF, (byte) 0xD8});
        output.writeBytes(new byte[] {(byte) 0xFF, (byte) 0xC0});
        writeUInt16BE(output, 11);
        output.write(8);
        writeUInt16BE(output, height);
        writeUInt16BE(output, width);
        output.write(1);
        output.write(1);
        output.write(0x11);
        output.write(0);
        output.writeBytes(new byte[] {(byte) 0xFF, (byte) 0xDA});
        writeUInt16BE(output, 8);
        output.writeBytes(new byte[] {1, 1, 0, 0, 0x3F, 0});
        output.writeBytes(new byte[] {0x12, 0x34});
        output.writeBytes(new byte[] {(byte) 0xFF, (byte) 0xD9});
        return output.toByteArray();
    }

    /** Builds a GIF89a header and logical screen descriptor with the requested dimensions. */
    static byte[] gif(int width, int height) {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        output.writeBytes("GIF89a".getBytes(StandardCharsets.US_ASCII));
        writeUInt16LE(output, width);
        writeUInt16LE(output, height);
        output.write(0);
        output.write(0);
        output.write(0);
        output.write(0x3B);
        return output.toByteArray();
    }

    /** Builds a RIFF/WEBP file using a lossless VP8L chunk encoding the requested dimensions. */
    static byte[] webpLossless(int width, int height) {
        long bits = (long) (width - 1) | ((long) (height - 1) << 14);
        byte[] chunk = new byte[] {
            0x2F,
            (byte) bits,
            (byte) (bits >>> 8),
            (byte) (bits >>> 16),
            (byte) (bits >>> 24)
        };
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        output.writeBytes("RIFF".getBytes(StandardCharsets.US_ASCII));
        writeUInt32LE(output, 4L + 8L + chunk.length);
        output.writeBytes("WEBP".getBytes(StandardCharsets.US_ASCII));
        output.writeBytes("VP8L".getBytes(StandardCharsets.US_ASCII));
        writeUInt32LE(output, chunk.length);
        output.writeBytes(chunk);
        return output.toByteArray();
    }

    /** Builds a RIFF/WEBP file using a lossy VP8 key-frame header with raw dimensions. */
    static byte[] webpLossy(int width, int height) {
        byte[] chunk = new byte[10];
        chunk[3] = (byte) 0x9D;
        chunk[4] = 0x01;
        chunk[5] = 0x2A;
        chunk[6] = (byte) width;
        chunk[7] = (byte) (width >>> 8);
        chunk[8] = (byte) height;
        chunk[9] = (byte) (height >>> 8);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        output.writeBytes("RIFF".getBytes(StandardCharsets.US_ASCII));
        writeUInt32LE(output, 4L + 8L + chunk.length);
        output.writeBytes("WEBP".getBytes(StandardCharsets.US_ASCII));
        output.writeBytes("VP8 ".getBytes(StandardCharsets.US_ASCII));
        writeUInt32LE(output, chunk.length);
        output.writeBytes(chunk);
        return output.toByteArray();
    }

    /** Returns a minimal structurally complete PDF with one page object. */
    static byte[] minimalPdf() {
        String pdf = "%PDF-1.7\n"
                + "1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n"
                + "2 0 obj\n<< /Type /Pages /Kids [3 0 R] /Count 1 >>\nendobj\n"
                + "3 0 obj\n<< /Type /Page /Parent 2 0 R >>\nendobj\n"
                + "startxref\n0\n%%EOF\n";
        return pdf.getBytes(StandardCharsets.UTF_8);
    }

    /** Returns a valid PDF containing exactly the requested number of page dictionary tokens. */
    static byte[] pdfWithPages(int pages) {
        StringBuilder builder = new StringBuilder();
        builder.append("%PDF-1.7\n");
        builder.append("1 0 obj\n<< /Type /Pages /Count ").append(pages).append(" >>\nendobj\n");
        for (int index = 0; index < pages; index++) {
            builder.append(index + 2)
                    .append(" 0 obj\n<< /Type /Page /Parent 1 0 R >>\nendobj\n");
        }
        builder.append("startxref\n0\n%%EOF\n");
        return builder.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** Encodes bytes using the standard padded base64 alphabet. */
    static String base64(byte[] bytes) {
        return Base64.getEncoder().encodeToString(bytes);
    }

    /** Builds an image content block from raw bytes and a declared MIME type. */
    static ImageContent image(byte[] bytes, String mimeType) {
        return new ImageContent(base64(bytes), mimeType);
    }

    /** Builds a document content block from raw bytes, MIME type, and file name. */
    static DocumentContent document(byte[] bytes, String mimeType, String fileName) {
        return new DocumentContent(base64(bytes), mimeType, fileName);
    }

    /** Builds attachment limits from explicit values and MIME allow-list. */
    static AttachmentLimits limits(
            long maxFileBytes,
            long maxRequestBytes,
            int maxPerMessage,
            int maxPerRequest,
            String... mimeTypes) {
        return new AttachmentLimits(
                maxFileBytes,
                maxRequestBytes,
                maxPerMessage,
                maxPerRequest,
                Set.of(mimeTypes));
    }

    /** Builds model capabilities with all protocol flags enabled and explicit media support. */
    static ModelCapabilities capabilities(
            Set<MediaModality> modalities,
            Set<String> mimeTypes,
            AttachmentLimits limits) {
        return new ModelCapabilities(
                true,
                true,
                true,
                true,
                modalities,
                mimeTypes,
                limits);
    }

    /** Writes a big-endian 32-bit value. */
    private static void writeUInt32BE(ByteArrayOutputStream output, long value) {
        output.write((int) ((value >>> 24) & 0xFF));
        output.write((int) ((value >>> 16) & 0xFF));
        output.write((int) ((value >>> 8) & 0xFF));
        output.write((int) (value & 0xFF));
    }

    /** Writes a big-endian 16-bit value. */
    private static void writeUInt16BE(ByteArrayOutputStream output, int value) {
        output.write((value >>> 8) & 0xFF);
        output.write(value & 0xFF);
    }

    /** Writes a little-endian 16-bit value. */
    private static void writeUInt16LE(ByteArrayOutputStream output, int value) {
        output.write(value & 0xFF);
        output.write((value >>> 8) & 0xFF);
    }

    /** Writes a little-endian 32-bit value. */
    private static void writeUInt32LE(ByteArrayOutputStream output, long value) {
        output.write((int) (value & 0xFF));
        output.write((int) ((value >>> 8) & 0xFF));
        output.write((int) ((value >>> 16) & 0xFF));
        output.write((int) ((value >>> 24) & 0xFF));
    }
}
