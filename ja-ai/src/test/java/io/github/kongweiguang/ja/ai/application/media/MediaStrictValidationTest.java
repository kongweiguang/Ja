/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.application.media;

import static io.github.kongweiguang.ja.ai.application.media.MediaTestFixtures.gif;
import static io.github.kongweiguang.ja.ai.application.media.MediaTestFixtures.jpeg;
import static io.github.kongweiguang.ja.ai.application.media.MediaTestFixtures.minimalPdf;
import static io.github.kongweiguang.ja.ai.application.media.MediaTestFixtures.pdfWithPages;
import static io.github.kongweiguang.ja.ai.application.media.MediaTestFixtures.pdfWithXrefStream;
import static io.github.kongweiguang.ja.ai.application.media.MediaTestFixtures.png;
import static io.github.kongweiguang.ja.ai.application.media.MediaTestFixtures.pngWithEmptyIdat;
import static io.github.kongweiguang.ja.ai.application.media.MediaTestFixtures.webpLossless;
import static io.github.kongweiguang.ja.ai.application.media.MediaTestFixtures.webpLossy;
import static io.github.kongweiguang.ja.ai.application.media.MediaTestFixtures.webpLossyNoise16;
import static io.github.kongweiguang.ja.ai.application.media.MediaTestFixtures.webpLossyPartitioned;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.zip.CRC32;
import org.junit.jupiter.api.Test;

/**
 * Regression tests for strict decodable media validation: PNG CRC/zlib, JPEG decode warnings,
 * GIF LZW sub-blocks, WebP bitstream structure, and PDF object/XRef/page-tree integrity.
 *
 * @author kongweiguang
 */
class MediaStrictValidationTest {
    private final AttachmentReader reader = AttachmentReader.withDefaults();

    /** Verifies PNG CRC-32 and zlib corruption are rejected while empty IDAT chunks remain valid. */
    @Test
    void validatesPngCrcZlibAndZeroLengthIdatChunks() {
        byte[] valid = png(2, 2);
        reader.readImage(new ByteArrayInputStream(valid), "image/png");
        reader.readImage(new ByteArrayInputStream(pngWithEmptyIdat(2, 2)), "image/png");

        byte[] badCrc = valid.clone();
        badCrc[32] ^= 0x01;
        assertInvalidImage(badCrc, "image/png");

        byte[] badZlib = replacePngIdat(
                valid, new byte[] {0x78, (byte) 0x9C, (byte) 0xFF, (byte) 0xFF, 0x00});
        assertInvalidImage(badZlib, "image/png");

        byte[] truncatedZlib = replacePngIdat(
                valid, new byte[] {0x78, (byte) 0x9C, 0x03, 0x00});
        assertInvalidImage(truncatedZlib, "image/png");
    }

    /** Verifies a corrupt JPEG entropy stream with a forged EOI marker is rejected by decoding. */
    @Test
    void rejectsCorruptJpegBitstreamWithFakeEoi() {
        byte[] valid = jpeg(8, 8);
        reader.readImage(new ByteArrayInputStream(valid), "image/jpeg");

        int sos = findMarker(valid, 0xDA);
        assertTrue(sos > 0);
        int segmentLength = ((valid[sos + 2] & 0xFF) << 8) | (valid[sos + 3] & 0xFF);
        int entropyStart = sos + 2 + segmentLength;
        byte[] fakeEoi = new byte[entropyStart + 4];
        System.arraycopy(valid, 0, fakeEoi, 0, entropyStart);
        fakeEoi[entropyStart] = 0x00;
        fakeEoi[entropyStart + 1] = 0x00;
        fakeEoi[entropyStart + 2] = (byte) 0xFF;
        fakeEoi[entropyStart + 3] = (byte) 0xD9;
        assertInvalidImage(fakeEoi, "image/jpeg");
    }

    /** Verifies garbage GIF LZW sub-blocks are rejected even though the container is complete. */
    @Test
    void rejectsGifWithGarbageLzwSubBlocks() {
        byte[] valid = gif(4, 4);
        reader.readImage(new ByteArrayInputStream(valid), "image/gif");

        ByteArrayOutputStream output = new ByteArrayOutputStream();
        output.writeBytes("GIF89a".getBytes(StandardCharsets.US_ASCII));
        writeUInt16LE(output, 2);
        writeUInt16LE(output, 2);
        output.write(0);
        output.write(0);
        output.write(0);
        output.write(0x2C);
        writeUInt16LE(output, 0);
        writeUInt16LE(output, 0);
        writeUInt16LE(output, 2);
        writeUInt16LE(output, 2);
        output.write(0);
        output.write(2);
        output.write(2);
        output.write((byte) 0xFF);
        output.write((byte) 0xFF);
        output.write(0);
        output.write(0x3B);
        assertInvalidImage(output.toByteArray(), "image/gif");
    }

    /**
     * Verifies genuine minimal WebP images pass while header-only and zero-filled synthetic VP8L
     * and VP8 payloads (the old fake fixtures) are rejected by real bounded bitstream decoding.
     */
    @Test
    void rejectsTruncatedAndSyntheticWebpBitstreams() {
        reader.readImage(new ByteArrayInputStream(webpLossless(1, 1)), "image/webp");
        reader.readImage(new ByteArrayInputStream(webpLossless(4, 4)), "image/webp");
        reader.readImage(new ByteArrayInputStream(webpLossy(1, 1)), "image/webp");
        reader.readImage(new ByteArrayInputStream(webpLossy(2, 2)), "image/webp");
        reader.readImage(new ByteArrayInputStream(webpLossy(4, 4)), "image/webp");
        reader.readImage(new ByteArrayInputStream(webpLossy(16, 16)), "image/webp");

        byte[] headerOnly = new byte[] {0x2F, (byte) 3, 0, 0, 0};
        assertInvalidImage(webpContainer("VP8L", headerOnly), "image/webp");

        assertInvalidImage(syntheticZeroFilledVp8l(4, 4), "image/webp");
        assertInvalidImage(syntheticZeroFilledVp8(4, 4), "image/webp");

        byte[] badPartition = webpLossy(4, 4).clone();
        badPartition[20] = 0x10;
        badPartition[21] = (byte) 0xFF;
        badPartition[22] = (byte) 0xFF;
        assertInvalidImage(badPartition, "image/webp");
    }

    /**
     * Verifies real B_PRED residuals, segmentation, skipped-macroblock contexts, all four token
     * partition counts, exact partition prefixes, and row-to-partition reuse on genuine encodes.
     */
    @Test
    void validatesRealVp8ModesContextsAndTokenPartitions() {
        reader.readImage(new ByteArrayInputStream(webpLossyNoise16()), "image/webp");
        for (int partitionLog2 = 0; partitionLog2 < 4; partitionLog2++) {
            reader.readImage(
                    new ByteArrayInputStream(webpLossyPartitioned(partitionLog2)), "image/webp");
        }
    }

    /**
     * Proves that a valid VP8 header cannot launder arbitrary or truncated coefficient partitions:
     * the decoder must consume real macroblock headers and DCT tokens within the declared bounds.
     */
    @Test
    void rejectsCorruptedAndTruncatedVp8TokenPartitions() {
        byte[] chunk = vp8Chunk(webpLossy(1, 1));
        long frameTag = (chunk[0] & 0xFFL)
                | ((chunk[1] & 0xFFL) << 8)
                | ((chunk[2] & 0xFFL) << 16);
        int tokenStart = 10 + (int) (frameTag >>> 5);

        byte[] garbage = Arrays.copyOf(chunk, tokenStart + 4);
        garbage[tokenStart] = 0x01;
        garbage[tokenStart + 1] = 0x02;
        garbage[tokenStart + 2] = 0x03;
        garbage[tokenStart + 3] = 0x04;
        assertInvalidImage(webpContainer("VP8 ", garbage), "image/webp");

        byte[] truncated = Arrays.copyOf(chunk, chunk.length - 3);
        assertInvalidImage(webpContainer("VP8 ", truncated), "image/webp");
    }

    /** Verifies that multi-partition size prefixes cannot point outside the actual VP8 chunk. */
    @Test
    void rejectsOutOfBoundsVp8PartitionPrefixes() {
        byte[] chunk = vp8Chunk(webpLossyPartitioned(3));
        long frameTag = (chunk[0] & 0xFFL)
                | ((chunk[1] & 0xFFL) << 8)
                | ((chunk[2] & 0xFFL) << 16);
        int prefixStart = 10 + (int) (frameTag >>> 5);

        byte[] oversized = chunk.clone();
        oversized[prefixStart] = (byte) 0xFF;
        oversized[prefixStart + 1] = (byte) 0xFF;
        oversized[prefixStart + 2] = 0x7F;
        assertInvalidImage(webpContainer("VP8 ", oversized), "image/webp");

        byte[] truncatedPrefixes = Arrays.copyOf(chunk, prefixStart + 2);
        assertInvalidImage(webpContainer("VP8 ", truncatedPrefixes), "image/webp");
    }

    /** Extracts the single VP8 chunk payload from a fixture produced by {@link #webpContainer}. */
    private static byte[] vp8Chunk(byte[] webp) {
        int size = (webp[16] & 0xFF)
                | ((webp[17] & 0xFF) << 8)
                | ((webp[18] & 0xFF) << 16)
                | ((webp[19] & 0xFF) << 24);
        return Arrays.copyOfRange(webp, 20, 20 + size);
    }

    /** Builds the old synthetic VP8L fixture: a valid header followed by zero-filled payload. */
    private static byte[] syntheticZeroFilledVp8l(int width, int height) {
        long bits = (long) (width - 1) | ((long) (height - 1) << 14);
        byte[] chunk = new byte[] {
            0x2F,
            (byte) bits,
            (byte) (bits >>> 8),
            (byte) (bits >>> 16),
            (byte) (bits >>> 24),
            0x00,
            0x00
        };
        return webpContainer("VP8L", chunk);
    }

    /** Builds the old synthetic VP8 fixture: a plausible key-frame header and zero partitions. */
    private static byte[] syntheticZeroFilledVp8(int width, int height) {
        byte[] chunk = new byte[18];
        long frameTag = (1L << 4) | (4L << 5);
        chunk[0] = (byte) frameTag;
        chunk[1] = (byte) (frameTag >>> 8);
        chunk[2] = (byte) (frameTag >>> 16);
        chunk[3] = (byte) 0x9D;
        chunk[4] = 0x01;
        chunk[5] = 0x2A;
        chunk[6] = (byte) width;
        chunk[7] = (byte) (width >>> 8);
        chunk[8] = (byte) height;
        chunk[9] = (byte) (height >>> 8);
        return webpContainer("VP8 ", chunk);
    }

    /** Wraps one chunk in a RIFF/WEBP container with correct size and padding. */
    private static byte[] webpContainer(String chunkType, byte[] payload) {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        output.writeBytes("RIFF".getBytes(StandardCharsets.US_ASCII));
        writeUInt32LE(output, 4L + 8L + payload.length + (payload.length & 1));
        output.writeBytes("WEBP".getBytes(StandardCharsets.US_ASCII));
        output.writeBytes(chunkType.getBytes(StandardCharsets.US_ASCII));
        writeUInt32LE(output, payload.length);
        output.writeBytes(payload);
        if ((payload.length & 1) != 0) {
            output.write(0);
        }
        return output.toByteArray();
    }

    /** Verifies PDF page-tree counts, catalog references, and xref streams are structurally checked. */
    @Test
    void validatesPdfPageTreeAndXrefStreams() {
        byte[] validXrefStream = pdfWithXrefStream();
        reader.readDocument(
                new ByteArrayInputStream(validXrefStream), "xref.pdf", "application/pdf");

        byte[] inflatedCount = replaceAscii(
                pdfWithPages(2), "/Count 2", "/Count 5");
        assertInvalidPdf(inflatedCount);

        byte[] missingCatalog = replaceAscii(
                minimalPdf(), "/Type /Catalog", "/Type /NotCat!");
        assertInvalidPdf(missingCatalog);

        byte[] missingSize = replaceAscii(validXrefStream, "/Size 5", "/Size X");
        assertInvalidPdf(missingSize);

        byte[] missingWidths = replaceAscii(validXrefStream, "/W [1 4 2]", "/V [1 4 2]");
        assertInvalidPdf(missingWidths);

        byte[] brokenStream = validXrefStream.clone();
        byte[] streamMarker = "stream\n".getBytes(StandardCharsets.US_ASCII);
        int streamStart = indexOf(brokenStream, streamMarker) + streamMarker.length;
        brokenStream[streamStart] ^= 0x5A;
        assertInvalidPdf(brokenStream);
    }

    /** Replaces the IDAT payload of a fixture PNG and recomputes that chunk's CRC. */
    private static byte[] replacePngIdat(byte[] png, byte[] idatData) {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        output.write(png, 0, 33);
        writeUInt32BE(output, idatData.length);
        byte[] type = "IDAT".getBytes(StandardCharsets.US_ASCII);
        output.writeBytes(type);
        output.writeBytes(idatData);
        CRC32 crc = new CRC32();
        crc.update(type);
        crc.update(idatData);
        writeUInt32BE(output, crc.getValue());
        output.write(png, png.length - 12, 12);
        return output.toByteArray();
    }

    /** Replaces same-length ASCII text without shifting PDF xref offsets. */
    private static byte[] replaceAscii(byte[] source, String from, String to) {
        assertEquals(from.length(), to.length());
        String text = new String(source, StandardCharsets.US_ASCII);
        assertTrue(text.contains(from));
        return text.replace(from, to).getBytes(StandardCharsets.US_ASCII);
    }

    /** Finds the first offset of a JPEG marker value. */
    private static int findMarker(byte[] data, int marker) {
        for (int index = 0; index + 1 < data.length; index++) {
            if ((data[index] & 0xFF) == 0xFF && (data[index + 1] & 0xFF) == marker) {
                return index;
            }
        }
        return -1;
    }

    /** Finds a byte sequence offset for helpers. */
    private static int indexOf(byte[] data, byte[] token) {
        for (int index = 0; index + token.length <= data.length; index++) {
            if (Arrays.equals(
                    Arrays.copyOfRange(data, index, index + token.length), token)) {
                return index;
            }
        }
        return -1;
    }

    /** Asserts an image payload fails with INVALID_ATTACHMENT / A0701. */
    private void assertInvalidImage(byte[] bytes, String mimeType) {
        JaException error = assertThrows(
                JaException.class,
                () -> reader.readImage(new ByteArrayInputStream(bytes), mimeType));
        assertEquals(JaErrorCode.INVALID_ATTACHMENT, error.errorCode());
        assertEquals("A0701", error.code());
    }

    /** Asserts a PDF payload fails with INVALID_ATTACHMENT / A0701. */
    private void assertInvalidPdf(byte[] bytes) {
        JaException error = assertThrows(
                JaException.class,
                () -> reader.readDocument(
                        new ByteArrayInputStream(bytes), "report.pdf", "application/pdf"));
        assertEquals(JaErrorCode.INVALID_ATTACHMENT, error.errorCode());
        assertEquals("A0701", error.code());
    }

    /** Writes a big-endian 32-bit value. */
    private static void writeUInt32BE(ByteArrayOutputStream output, long value) {
        output.write((int) ((value >>> 24) & 0xFF));
        output.write((int) ((value >>> 16) & 0xFF));
        output.write((int) ((value >>> 8) & 0xFF));
        output.write((int) (value & 0xFF));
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
