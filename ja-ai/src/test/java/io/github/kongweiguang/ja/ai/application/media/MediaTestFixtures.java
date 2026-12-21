/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.application.media;

import io.github.kongweiguang.ja.ai.domain.model.AttachmentLimits;
import io.github.kongweiguang.ja.ai.domain.model.DocumentContent;
import io.github.kongweiguang.ja.ai.domain.model.ImageContent;
import io.github.kongweiguang.ja.ai.domain.model.MediaModality;
import io.github.kongweiguang.ja.ai.domain.model.ModelCapabilities;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import javax.imageio.ImageIO;

/**
 * Shared deterministic media fixtures and builders for attachment tests.
 *
 * @author kongweiguang
 */
public final class MediaTestFixtures {
    private static final int MAX_FIXTURE_DIMENSION = 16_384;
    private static final long MAX_FIXTURE_PIXELS = 64_000_000L;
    private static final Map<String, byte[]> IMAGE_CACHE = new ConcurrentHashMap<>();

    /**
     * Genuine 1x1 VP8 key-frame chunk payload produced by Pillow/libwebp and independently decoded.
     * The same compressed macroblock payload is valid for every canvas up to 16x16, so larger small
     * test images patch only the two dimension fields.
     */
    private static final byte[] VALID_VP8_KEYFRAME = new byte[] {
        (byte) 0xF0, 0x01, 0x00, (byte) 0x9D, 0x01, 0x2A, 0x01, 0x00,
        0x01, 0x00, 0x01, 0x40, 0x26, 0x25, (byte) 0xA0, 0x02,
        0x74, (byte) 0xBA, 0x01, (byte) 0xF8, 0x00, 0x04, 0x4C, 0x00,
        0x00, (byte) 0xFE, (byte) 0xE5, (byte) 0xFA, 0x3F, (byte) 0xF9,
        (byte) 0x9A, 0x26, 0x39, (byte) 0x8F, (byte) 0xDA, (byte) 0xBF,
        (byte) 0xFD, (byte) 0xF7, (byte) 0xA0, 0x37, (byte) 0x81, (byte) 0x80,
        0x00, 0x00
    };

    /** Genuine 16x16 noise image with B_PRED and a rich set of residual coefficient tokens. */
    private static final byte[] VALID_VP8_NOISE_16X16 = decodeFixture(
            "UklGRjABAABXRUJQVlA4ICQBAACwBgCdASoQABAAAUAmJbACdH8EwAc8B7AH60+jn//yzAeYD/AeQL2M9wD+H/zH/b+oB1Dv6QH1SY2esuXlIAD9AoVJ36JfNxeQ0eAp+c+PlRh8S7L6TrAENz9HWOrYLvxFVUDq1NGafzOoLUBtjHxiepKF/id7b/EFcE14+XquL2z7qiS0aayku348xehwRlSb/8vPObgbUDr1uG+845ur4vxczCkl7M8eD+71BMD6cv0zst4rQr2lVZmRRiaGzep6NVjZKf5qEtISPJH+PjCd8xblBKs6n6rGHzlGJx2EpdeMMVoUhHj3AGUy1+ZDVcaoTqnz79/6XEjPjMQXWv0RnLR3PA5udS17x/+cmGc4kSz+IDH9dpqDRFI78+kvtnM7AAAA");

    /**
     * Genuine 64x144 images encoded with 1, 2, 4, and 8 token partitions. Each has 36 macroblocks,
     * 35 skipped macroblocks, multiple segments, and a ninth row that reuses token partition zero.
     */
    private static final byte[][] VALID_VP8_PARTITIONED_64X144 = {
        decodeFixture("UklGRlQAAABXRUJQVlA4IEgAAAAQBQCdASpAAJAAPm02mUmkIqKhIOgAgA2JaQB2AANGUHiEwBT3pIPdmMAuGOkJgCigAP7hw3//43jwK8l2V///FtI6FJ4AAAA="),
        decodeFixture("UklGRlgAAABXRUJQVlA4IEwAAAAQBQCdASpAAJAAPm02mUmkIqKhIOgAgE2JaQB2AANGUHiEwBT3pIPdmMAuGOkJgCigABUAAP7hw3//43jwK8l2V///FtI6FJ4AAAAA"),
        decodeFixture("UklGRmIAAABXRUJQVlA4IFYAAAAQBQCdASpAAJAAPm02mUmkIqKhIOgAgI2JaQB2AANGUHiEwBT3pIPdmMAuGOkJgCigABUAAAIAAAIAAP7hw3//43jwK8l2V///FtI6FJ4AAAAAAAAAAA=="),
        decodeFixture("UklGRnYAAABXRUJQVlA4IGoAAAAQBQCdASpAAJAAPm02mUmkIqKhIOgAgM2JaQB2AANGUHiEwBT3pIPdmMAuGOkJgCigABUAAAIAAAIAAAIAAAIAAAIAAAIAAP7hw3//43jwK8l2V///FtI6FJ4AAAAAAAAAAAAAAAAAAAAA")
    };

    private MediaTestFixtures() {
    }

    /**
     * Builds a structurally complete PNG with real chunk CRCs, a valid IHDR, and zlib-compressed
     * scanlines for the requested dimensions.
     */
    public static byte[] png(int width, int height) {
        return buildPng(width, height, false);
    }

    /** Builds a valid PNG containing an allowed zero-length IDAT chunk before the real IDAT. */
    public static byte[] pngWithEmptyIdat(int width, int height) {
        return buildPng(width, height, true);
    }

    /** Builds a PNG whose real IDAT payload is decoded and checked against IHDR scanline sizes. */
    private static byte[] buildPng(int width, int height, boolean includeEmptyIdat) {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        output.writeBytes(new byte[] {
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
        });
        ByteArrayOutputStream header = new ByteArrayOutputStream(13);
        writeUInt32BE(header, Integer.toUnsignedLong(width));
        writeUInt32BE(header, Integer.toUnsignedLong(height));
        header.write(1);
        header.write(0);
        header.write(0);
        header.write(0);
        header.write(0);
        writePngChunk(output, "IHDR", header.toByteArray());
        byte[] compressed;
        if (isAcceptableFixtureDimensions(width, height)) {
            compressed = deflate(pngScanlines(width, height));
        } else {
            compressed = deflate(new byte[] {0});
        }
        if (includeEmptyIdat) {
            writePngChunk(output, "IDAT", new byte[0]);
        }
        writePngChunk(output, "IDAT", compressed);
        writePngChunk(output, "IEND", new byte[0]);
        return output.toByteArray();
    }

    /** Builds 1-bit grayscale filtered rows so the validator inflates a real scanline stream. */
    private static byte[] pngScanlines(int width, int height) {
        int rowBytes = (width + 7) / 8;
        int rowLength = 1 + rowBytes;
        byte[] raw = new byte[rowLength * height];
        return raw;
    }

    /** Builds a JPEG with SOI, a one-component SOF0 frame, an SOS scan, entropy data, and EOI. */
    public static byte[] jpeg(int width, int height) {
        if (isAcceptableFixtureDimensions(width, height)) {
            return IMAGE_CACHE.computeIfAbsent("jpeg:" + width + "x" + height, key -> {
                BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_BYTE_GRAY);
                ByteArrayOutputStream output = new ByteArrayOutputStream();
                try {
                    if (!ImageIO.write(image, "jpeg", output)) {
                        throw new IllegalStateException("No JPEG writer available");
                    }
                } catch (java.io.IOException error) {
                    throw new IllegalStateException(error);
                }
                return output.toByteArray();
            });
        }
        return malformedJpegHeader(width, height);
    }

    /** Builds a minimal structural JPEG header for dimension rejection preflight tests. */
    private static byte[] malformedJpegHeader(int width, int height) {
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

    /** Builds a GIF89a with screen descriptor, one complete image frame, LZW data, and trailer. */
    public static byte[] gif(int width, int height) {
        if (isAcceptableFixtureDimensions(width, height)) {
            return IMAGE_CACHE.computeIfAbsent("gif:" + width + "x" + height, key -> {
                BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_BYTE_INDEXED);
                ByteArrayOutputStream output = new ByteArrayOutputStream();
                try {
                    if (!ImageIO.write(image, "gif", output)) {
                        throw new IllegalStateException("No GIF writer available");
                    }
                } catch (java.io.IOException error) {
                    throw new IllegalStateException(error);
                }
                return output.toByteArray();
            });
        }
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        output.writeBytes("GIF89a".getBytes(StandardCharsets.US_ASCII));
        writeUInt16LE(output, width);
        writeUInt16LE(output, height);
        output.write(0);
        output.write(0);
        output.write(0);
        output.write(0x2C);
        writeUInt16LE(output, 0);
        writeUInt16LE(output, 0);
        writeUInt16LE(output, width);
        writeUInt16LE(output, height);
        output.write(0);
        output.write(2);
        output.write(2);
        output.write(0x44);
        output.write(0x01);
        output.write(0);
        output.write(0x3B);
        return output.toByteArray();
    }

    /**
     * Builds a RIFF/WEBP file carrying a genuinely decodable solid-color VP8L image.
     *
     * <p>The payload uses real simple prefix codes and one literal ARGB pixel per position; it is
     * accepted by libwebp/Pillow, not merely by the project validator. Requests outside the safe
     * fixture envelope return a deliberately incomplete container for rejection-path tests.
     */
    public static byte[] webpLossless(int width, int height) {
        if (!isAcceptableFixtureDimensions(width, height)) {
            return invalidLosslessWebp(width, height);
        }
        return webpContainer("VP8L", buildSolidVp8lPayload(width, height));
    }

    /**
     * Builds a RIFF/WEBP file carrying a genuine VP8 key frame for one-macroblock canvases.
     *
     * <p>The embedded compressed payload comes from a real 1x1 Pillow/libwebp encode. Canvases
     * through 16x16 share that single macroblock, so only width and height are patched. Larger or
     * non-positive requests return an invalid container for dimension-rejection tests.
     */
    public static byte[] webpLossy(int width, int height) {
        if (width <= 0 || height <= 0 || width > 16 || height > 16) {
            return webpContainer("VP8 ", new byte[18]);
        }
        byte[] chunk = VALID_VP8_KEYFRAME.clone();
        chunk[6] = (byte) width;
        chunk[7] = (byte) (width >>> 8);
        chunk[8] = (byte) height;
        chunk[9] = (byte) (height >>> 8);
        return webpContainer("VP8 ", chunk);
    }

    /** Returns the genuine B_PRED/noise fixture as a defensive copy. */
    public static byte[] webpLossyNoise16() {
        return VALID_VP8_NOISE_16X16.clone();
    }

    /** Returns a genuine 64x144 fixture with 1 &lt;&lt; partitionLog2 token partitions. */
    public static byte[] webpLossyPartitioned(int partitionLog2) {
        if (partitionLog2 < 0 || partitionLog2 >= VALID_VP8_PARTITIONED_64X144.length) {
            throw new IllegalArgumentException("VP8 partition log2 must be between 0 and 3");
        }
        return VALID_VP8_PARTITIONED_64X144[partitionLog2].clone();
    }

    /** Decodes an embedded real-encoder fixture without adding a runtime production dependency. */
    private static byte[] decodeFixture(String base64) {
        return Base64.getDecoder().decode(base64);
    }

    /** Returns a minimal structurally complete PDF with one page object and a real xref table. */
    public static byte[] minimalPdf() {
        return buildPdf(1);
    }

    /** Returns a valid PDF whose Pages tree declares exactly the requested page count. */
    public static byte[] pdfWithPages(int pages) {
        return buildPdf(pages);
    }

    /** Builds a catalog, pages tree, page objects, classic xref table, trailer, and startxref. */
    private static byte[] buildPdf(int pages) {
        StringBuilder builder = new StringBuilder();
        builder.append("%PDF-1.7\n");
        int objectCount = pages + 2;
        int[] offsets = new int[objectCount + 1];
        offsets[1] = builder.length();
        builder.append("1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n");
        offsets[2] = builder.length();
        builder.append("2 0 obj\n<< /Type /Pages /Kids [");
        for (int index = 0; index < pages; index++) {
            if (index > 0) {
                builder.append(' ');
            }
            builder.append(index + 3).append(" 0 R");
        }
        builder.append("] /Count ").append(pages).append(" >>\nendobj\n");
        for (int index = 0; index < pages; index++) {
            offsets[index + 3] = builder.length();
            builder.append(index + 3)
                    .append(" 0 obj\n<< /Type /Page /Parent 2 0 R >>\nendobj\n");
        }
        int xrefOffset = builder.length();
        builder.append("xref\n0 ").append(objectCount + 1).append('\n');
        builder.append("0000000000 65535 f \n");
        for (int index = 1; index <= objectCount; index++) {
            builder.append(String.format(Locale.ROOT, "%010d 00000 n \n", offsets[index]));
        }
        builder.append("trailer\n<< /Size ").append(objectCount + 1)
                .append(" /Root 1 0 R >>\nstartxref\n")
                .append(xrefOffset).append("\n%%EOF\n");
        return builder.toString().getBytes(StandardCharsets.US_ASCII);
    }

    /** Builds a valid PDF using a Flate-compressed xref stream instead of a classic xref table. */
    public static byte[] pdfWithXrefStream() {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        writeAscii(output, "%PDF-1.7\n");
        int[] offsets = new int[5];
        offsets[1] = output.size();
        writeAscii(output, "1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n");
        offsets[2] = output.size();
        writeAscii(output, "2 0 obj\n<< /Type /Pages /Kids [3 0 R] /Count 1 >>\nendobj\n");
        offsets[3] = output.size();
        writeAscii(output, "3 0 obj\n<< /Type /Page /Parent 2 0 R >>\nendobj\n");
        offsets[4] = output.size();
        byte[] entries = new byte[5 * 7];
        for (int object = 0; object < 5; object++) {
            int row = object * 7;
            if (object == 0) {
                entries[row] = 0;
                entries[row + 5] = (byte) 0xFF;
                entries[row + 6] = (byte) 0xFF;
            } else {
                entries[row] = 1;
                int offset = offsets[object];
                entries[row + 1] = (byte) (offset >>> 24);
                entries[row + 2] = (byte) (offset >>> 16);
                entries[row + 3] = (byte) (offset >>> 8);
                entries[row + 4] = (byte) offset;
            }
        }
        byte[] compressed = deflate(entries);
        writeAscii(output, "4 0 obj\n<< /Type /XRef /Size 5 /W [1 4 2] /Root 1 0 R /Length "
                + compressed.length + " /Filter /FlateDecode >>\nstream\n");
        output.writeBytes(compressed);
        writeAscii(output, "\nendstream\nendobj\nstartxref\n" + offsets[4] + "\n%%EOF\n");
        return output.toByteArray();
    }

    /** Encodes bytes using the standard padded base64 alphabet. */
    static String base64(byte[] bytes) {
        return Base64.getEncoder().encodeToString(bytes);
    }

    /** Builds a VP8X extended container carrying a genuinely decodable VP8L bitstream. */
    public static byte[] webpExtended(int width, int height) {
        if (!isAcceptableFixtureDimensions(width, height)) {
            return webpContainer("VP8X", new byte[10]);
        }
        byte[] extended = new byte[10];
        int widthMinusOne = width - 1;
        int heightMinusOne = height - 1;
        extended[4] = (byte) widthMinusOne;
        extended[5] = (byte) (widthMinusOne >>> 8);
        extended[6] = (byte) (widthMinusOne >>> 16);
        extended[7] = (byte) heightMinusOne;
        extended[8] = (byte) (heightMinusOne >>> 8);
        extended[9] = (byte) (heightMinusOne >>> 16);
        return webpContainer(
                new String[] {"VP8X", "VP8L"},
                new byte[][] {extended, buildSolidVp8lPayload(width, height)});
    }

    /** Builds a complete solid-color VP8L payload with real prefix codes and literal pixels. */
    private static byte[] buildSolidVp8lPayload(int width, int height) {
        BitWriter writer = new BitWriter();
        writer.writeBits(0x2F, 8);
        long header = (long) (width - 1) | ((long) (height - 1) << 14);
        writer.writeBits(header, 32);
        writer.writeBits(0, 1); // no transforms
        writer.writeBits(0, 1); // no color cache
        writer.writeBits(0, 1); // no meta-Huffman image
        for (int tree = 0; tree < 5; tree++) {
            writeSimpleTwoSymbolTree(writer, 0, 1);
        }
        int pixels = width * height;
        for (int pixel = 0; pixel < pixels; pixel++) {
            // Green, red, blue, and alpha all select symbol zero from their two-symbol trees.
            writer.writeBits(0, 4);
        }
        return writer.toByteArray();
    }

    /** Writes a two-symbol simple VP8L prefix tree whose zero symbol has canonical code zero. */
    private static void writeSimpleTwoSymbolTree(BitWriter writer, int first, int second) {
        writer.writeBits(1, 1); // simple code
        writer.writeBits(1, 1); // two symbols
        writer.writeBits(0, 1); // first symbol uses a one-bit literal
        writer.writeBits(first & 1, 1);
        writer.writeBits(second & 0xFF, 8);
    }

    /** Builds an incomplete VP8L container for dimension and truncation rejection tests. */
    private static byte[] invalidLosslessWebp(int width, int height) {
        if (width > 0
                && height > 0
                && width <= MAX_FIXTURE_DIMENSION
                && height <= MAX_FIXTURE_DIMENSION) {
            BitWriter writer = new BitWriter();
            writer.writeBits(0x2F, 8);
            long header = (long) (width - 1) | ((long) (height - 1) << 14);
            writer.writeBits(header, 32);
            return webpContainer("VP8L", writer.toByteArray());
        }
        return webpContainer("VP8L", new byte[] {0x2F, 0, 0, 0, 0});
    }

    /** Wraps one chunk in a RIFF/WEBP container with correct size and padding. */
    private static byte[] webpContainer(String chunkType, byte[] payload) {
        return webpContainer(new String[] {chunkType}, new byte[][] {payload});
    }

    /** Wraps ordered chunks in a RIFF/WEBP container with correct size and padding. */
    private static byte[] webpContainer(String[] chunkTypes, byte[][] payloads) {
        int riffSize = 4;
        for (byte[] payload : payloads) {
            riffSize += 8 + payload.length + (payload.length & 1);
        }
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        writeAscii(output, "RIFF");
        writeUInt32LE(output, riffSize);
        writeAscii(output, "WEBP");
        for (int index = 0; index < chunkTypes.length; index++) {
            byte[] payload = payloads[index];
            writeAscii(output, chunkTypes[index]);
            writeUInt32LE(output, payload.length);
            output.writeBytes(payload);
            if ((payload.length & 1) != 0) {
                output.write(0);
            }
        }
        return output.toByteArray();
    }

    /** LSB-first bit writer used to emit genuine minimal VP8L fixture payloads. */
    private static final class BitWriter {
        private final ByteArrayOutputStream output = new ByteArrayOutputStream();
        private int currentByte;
        private int bitCount;

        /** Appends the low {@code count} bits of {@code value}, least-significant bit first. */
        private void writeBits(long value, int count) {
            for (int index = 0; index < count; index++) {
                currentByte |= (int) ((value >>> index) & 1L) << bitCount;
                bitCount++;
                if (bitCount == 8) {
                    output.write(currentByte);
                    currentByte = 0;
                    bitCount = 0;
                }
            }
        }

        /** Flushes the final partial byte and returns the completed payload. */
        private byte[] toByteArray() {
            if (bitCount > 0) {
                output.write(currentByte);
                currentByte = 0;
                bitCount = 0;
            }
            return output.toByteArray();
        }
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

    /** Returns whether fixture generation should produce a real decodable payload. */
    private static boolean isAcceptableFixtureDimensions(int width, int height) {
        return width > 0
                && height > 0
                && width <= MAX_FIXTURE_DIMENSION
                && height <= MAX_FIXTURE_DIMENSION
                && (long) width * height <= MAX_FIXTURE_PIXELS;
    }

    /** Writes one CRC-protected PNG chunk. */
    private static void writePngChunk(ByteArrayOutputStream output, String type, byte[] data) {
        writeUInt32BE(output, data.length);
        byte[] typeBytes = type.getBytes(StandardCharsets.US_ASCII);
        output.writeBytes(typeBytes);
        output.writeBytes(data);
        CRC32 crc = new CRC32();
        crc.update(typeBytes);
        crc.update(data);
        writeUInt32BE(output, crc.getValue());
    }

    /** Compresses bytes into a complete zlib stream. */
    private static byte[] deflate(byte[] input) {
        Deflater deflater = new Deflater(Deflater.BEST_SPEED);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8_192];
        try {
            deflater.setInput(input);
            deflater.finish();
            while (!deflater.finished()) {
                int produced = deflater.deflate(buffer);
                if (produced > 0) {
                    output.write(buffer, 0, produced);
                }
            }
        } finally {
            deflater.end();
        }
        return output.toByteArray();
    }

    /** Writes ASCII text into a byte stream. */
    private static void writeAscii(ByteArrayOutputStream output, String text) {
        output.writeBytes(text.getBytes(StandardCharsets.US_ASCII));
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
