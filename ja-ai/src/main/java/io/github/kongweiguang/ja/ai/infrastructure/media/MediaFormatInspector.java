/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.infrastructure.media;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.model.AttachmentLimits;
import io.github.kongweiguang.ja.ai.domain.model.MediaModality;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.MemoryCacheImageInputStream;

/**
 * Pure Java structural validator for supported image and document attachments.
 *
 * <p>Declared MIME types and file extensions are treated only as claims. Every validator inspects
 * the actual bytes first: container signatures, header structure, image dimensions, PDF trailer and
 * page markers, strict UTF-8 text, and complete JSON syntax. Error messages contain only safe format
 * metadata and never include attachment bytes or base64 payloads.
 *
 * @author kongweiguang
 */
public final class MediaFormatInspector {
    private static final byte[] PNG_SIGNATURE = {
        (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
    };
    private static final byte[] PDF_1_HEADER = "%PDF-1.".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] PDF_2_HEADER = "%PDF-2.".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] PDF_STARTXREF = "startxref".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] PDF_EOF = "%%EOF".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] PDF_ENCRYPT_TOKEN = "/Encrypt".getBytes(StandardCharsets.US_ASCII);

    private static final int MAX_IMAGE_DIMENSION = 16_384;
    private static final long MAX_IMAGE_PIXELS = 64_000_000L;
    private static final int MAX_PDF_PAGES = 500;
    private static final int MAX_PDF_XREF_ENTRIES = 1_000_000;
    private static final int MAX_PDF_PAGE_TREE_NODES = 10_000;
    private static final int MAX_PDF_PAGE_TREE_DEPTH = 256;
    private static final long MAX_PDF_XREF_STREAM_DECODED_BYTES = 32L * 1024 * 1024;
    private static final int MAX_LZW_DICTIONARY_SIZE = 4_096;
    private static final int MAX_FILE_NAME_LENGTH = 255;
    private static final Set<String> TEXT_DOCUMENT_MIME_TYPES =
            Set.of("text/plain", "text/markdown", "text/csv");

    private static final ObjectMapper JSON_VALIDATOR = createJsonValidator();

    /** Utility class; callers use the static validation helpers. */
    private MediaFormatInspector() {
    }

    /**
     * Normalizes a declared MIME type by trimming, removing optional parameters, and lowercasing.
     *
     * @param declaredMimeType raw declared MIME value
     * @return normalized MIME type
     */
    public static String normalizeMimeType(String declaredMimeType) {
        if (declaredMimeType == null) {
            throw JaException.invalidAttachment("attachment mimeType must not be blank");
        }
        String normalized = declaredMimeType.strip();
        int semicolon = normalized.indexOf(';');
        if (semicolon >= 0) {
            normalized = normalized.substring(0, semicolon).strip();
        }
        normalized = normalized.toLowerCase(Locale.ROOT);
        if (normalized.isEmpty()) {
            throw JaException.invalidAttachment("attachment mimeType must not be blank");
        }
        return normalized;
    }

    /**
     * Returns whether a normalized MIME type maps to one of the Phase 8 supported formats.
     *
     * @param normalizedMimeType normalized lowercase MIME type
     * @return true when structural validation is available
     */
    public static boolean isSupportedMimeType(String normalizedMimeType) {
        return modalityOf(normalizedMimeType) != null;
    }

    /**
     * Returns whether a normalized MIME type is a supported image format.
     *
     * @param normalizedMimeType normalized lowercase MIME type
     * @return true for PNG, JPEG, GIF, or WebP
     */
    public static boolean isImageMimeType(String normalizedMimeType) {
        return modalityOf(normalizedMimeType) == MediaModality.IMAGE;
    }

    /**
     * Returns whether a normalized MIME type is a supported document format.
     *
     * @param normalizedMimeType normalized lowercase MIME type
     * @return true for PDF, plain text, Markdown, CSV, or JSON
     */
    public static boolean isDocumentMimeType(String normalizedMimeType) {
        MediaModality modality = modalityOf(normalizedMimeType);
        return modality == MediaModality.PDF || modality == MediaModality.TEXT_DOCUMENT;
    }

    /**
     * Maps a normalized MIME type to its expected attachment modality.
     *
     * @param normalizedMimeType normalized lowercase MIME type
     * @return expected modality, or {@code null} when the MIME type is unsupported
     */
    public static MediaModality modalityOf(String normalizedMimeType) {
        if (normalizedMimeType == null) {
            return null;
        }
        if (AttachmentLimits.DEFAULT_IMAGE_MIME_TYPES.contains(normalizedMimeType)) {
            return MediaModality.IMAGE;
        }
        if ("application/pdf".equals(normalizedMimeType)) {
            return MediaModality.PDF;
        }
        if (TEXT_DOCUMENT_MIME_TYPES.contains(normalizedMimeType)
                || "application/json".equals(normalizedMimeType)) {
            return MediaModality.TEXT_DOCUMENT;
        }
        return null;
    }

    /**
     * Validates that a document file name is a safe single path segment.
     *
     * <p>Traversal sequences, path separators, control characters, and overlong names are rejected
     * before any stream is read or any provider request is built.
     *
     * @param fileName declared document file name
     */
    public static void validateFileName(String fileName) {
        if (fileName == null || fileName.isBlank()) {
            throw JaException.invalidAttachment("attachment fileName must not be blank");
        }
        if (fileName.length() > MAX_FILE_NAME_LENGTH) {
            throw JaException.invalidAttachment(
                    "attachment fileName must not exceed " + MAX_FILE_NAME_LENGTH + " characters");
        }
        if (".".equals(fileName) || "..".equals(fileName) || fileName.contains("..")) {
            throw JaException.invalidAttachment(
                    "attachment fileName must not contain path traversal");
        }
        for (int index = 0; index < fileName.length(); index++) {
            char character = fileName.charAt(index);
            if (character == '/' || character == '\\' || Character.isISOControl(character)) {
                throw JaException.invalidAttachment(
                        "attachment fileName must not contain path separators or control characters");
            }
        }
    }

    /**
     * Validates raw decoded attachment bytes against the claimed MIME type.
     *
     * @param normalizedMimeType normalized lowercase MIME type
     * @param data decoded attachment bytes
     */
    public static void validate(String normalizedMimeType, byte[] data) {
        if (data == null) {
            throw JaException.invalidAttachment("attachment bytes must not be null");
        }
        if (data.length == 0) {
            throw JaException.invalidAttachment("attachment must not be empty");
        }
        String mimeType = normalizeMimeType(normalizedMimeType);
        switch (mimeType) {
            case "image/png" -> validatePng(data);
            case "image/jpeg" -> validateJpeg(data);
            case "image/gif" -> validateGif(data);
            case "image/webp" -> validateWebp(data);
            case "application/pdf" -> validatePdf(data);
            case "text/plain", "text/markdown", "text/csv" ->
                    validateTextDocument(mimeType, data);
            case "application/json" -> validateJson(data);
            default -> throw JaException.unsupportedMedia(
                    "Unsupported attachment MIME type: " + mimeType);
        }
    }

    /**
     * Validates PNG signature, every chunk CRC-32, bounded IHDR fields, concatenated IDAT zlib
     * payload, exact scanline byte count, and trailing zero-length IEND.
     *
     * <p>Zero-length IDAT chunks are permitted because the PNG specification allows them as long as
     * the concatenated IDAT bytes form a complete zlib stream for the IHDR-derived scanline size.
     * Pixel and dimension limits are checked before any inflation starts.
     */
    private static void validatePng(byte[] data) {
        if (data.length < 8 || !matches(data, 0, PNG_SIGNATURE)) {
            throw JaException.invalidAttachment("Attachment is not a valid PNG image");
        }
        int position = 8;
        boolean firstChunk = true;
        boolean sawHeader = false;
        boolean sawIdat = false;
        boolean idatEnded = false;
        boolean sawEnd = false;
        long expectedScanlineBytes = 0;
        ByteArrayOutputStream idat = new ByteArrayOutputStream();
        while (position < data.length) {
            if (sawEnd) {
                throw JaException.invalidAttachment("PNG image has trailing data after IEND");
            }
            if (position + 12 > data.length) {
                throw JaException.invalidAttachment("PNG image is truncated");
            }
            long chunkLength = readUInt32BE(data, position);
            long chunkDataStart = (long) position + 8;
            long chunkCrcStart = chunkDataStart + chunkLength;
            long chunkEnd = chunkCrcStart + 4;
            if (chunkLength > Integer.MAX_VALUE
                    || chunkCrcStart > data.length
                    || chunkEnd > data.length) {
                throw JaException.invalidAttachment("PNG chunk is truncated");
            }
            int dataStart = (int) chunkDataStart;
            int dataEnd = (int) chunkCrcStart;
            int chunkEndInt = (int) chunkEnd;
            long storedCrc = readUInt32BE(data, dataEnd);
            long actualCrc = crc32(data, position + 4, dataEnd);
            if (storedCrc != actualCrc) {
                throw JaException.invalidAttachment("PNG chunk CRC-32 checksum is invalid");
            }
            if (firstChunk) {
                firstChunk = false;
                if (chunkLength != 13 || !matchesAscii(data, position + 4, "IHDR")) {
                    throw JaException.invalidAttachment(
                            "PNG image is missing a valid IHDR chunk");
                }
                sawHeader = true;
                long width = readUInt32BE(data, dataStart);
                long height = readUInt32BE(data, dataStart + 4);
                int bitDepth = data[dataStart + 8] & 0xFF;
                int colorType = data[dataStart + 9] & 0xFF;
                int compression = data[dataStart + 10] & 0xFF;
                int filter = data[dataStart + 11] & 0xFF;
                int interlace = data[dataStart + 12] & 0xFF;
                validateDimensions("PNG", width, height);
                validatePngHeaderFields(bitDepth, colorType, compression, filter, interlace);
                expectedScanlineBytes = pngExpectedScanlineBytes(
                        width, height, bitDepth, colorType, interlace);
            } else if (matchesAscii(data, position + 4, "IHDR")) {
                throw JaException.invalidAttachment("PNG image contains a duplicate IHDR chunk");
            } else if (matchesAscii(data, position + 4, "IDAT")) {
                if (idatEnded) {
                    throw JaException.invalidAttachment(
                            "PNG IDAT chunks must be consecutive");
                }
                sawIdat = true;
                if (chunkLength > 0) {
                    idat.write(data, dataStart, dataEnd - dataStart);
                }
            } else {
                if (sawIdat) {
                    idatEnded = true;
                }
                if (matchesAscii(data, position + 4, "IEND")) {
                    if (chunkLength != 0) {
                        throw JaException.invalidAttachment("PNG IEND chunk length must be zero");
                    }
                    if (!sawHeader || !sawIdat) {
                        throw JaException.invalidAttachment(
                                "PNG image is missing required IHDR or IDAT chunks");
                    }
                    if (chunkEndInt != data.length) {
                        throw JaException.invalidAttachment(
                                "PNG IEND chunk must appear at the end");
                    }
                    sawEnd = true;
                }
            }
            position = chunkEndInt;
        }
        if (!sawEnd) {
            throw JaException.invalidAttachment("PNG image is missing a complete IEND chunk");
        }
        if (idat.size() == 0) {
            throw JaException.invalidAttachment("PNG image is missing compressed image data");
        }
        validatePngImageData(idat.toByteArray(), expectedScanlineBytes);
    }

    /** Validates PNG IHDR bit-depth/color-type combinations and fixed method flags. */
    private static void validatePngHeaderFields(
            int bitDepth, int colorType, int compression, int filter, int interlace) {
        boolean depthAllowed = switch (colorType) {
            case 0 -> bitDepth == 1 || bitDepth == 2 || bitDepth == 4
                    || bitDepth == 8 || bitDepth == 16;
            case 2 -> bitDepth == 8 || bitDepth == 16;
            case 3 -> bitDepth == 1 || bitDepth == 2 || bitDepth == 4 || bitDepth == 8;
            case 4, 6 -> bitDepth == 8 || bitDepth == 16;
            default -> false;
        };
        if (!depthAllowed) {
            throw JaException.invalidAttachment(
                    "PNG IHDR bit depth or color type is invalid");
        }
        if (compression != 0 || filter != 0 || (interlace != 0 && interlace != 1)) {
            throw JaException.invalidAttachment(
                    "PNG IHDR compression, filter, or interlace method is invalid");
        }
    }

    /** Computes exact filtered scanline bytes for a non-interlaced or Adam7 PNG. */
    private static long pngExpectedScanlineBytes(
            long width, long height, int bitDepth, int colorType, int interlace) {
        int channels = switch (colorType) {
            case 0, 3 -> 1;
            case 2 -> 3;
            case 4 -> 2;
            case 6 -> 4;
            default -> throw JaException.invalidAttachment("PNG color type is invalid");
        };
        long bitsPerPixel = (long) channels * bitDepth;
        if (interlace == 0) {
            long rowBytes = (width * bitsPerPixel + 7L) / 8L;
            return height * (1L + rowBytes);
        }
        int[] xStart = {0, 4, 0, 2, 0, 1, 0};
        int[] yStart = {0, 0, 4, 0, 2, 0, 1};
        int[] xStep = {8, 8, 4, 4, 2, 2, 1};
        int[] yStep = {8, 8, 8, 4, 4, 2, 2};
        long total = 0;
        for (int pass = 0; pass < 7; pass++) {
            long passWidth = width > xStart[pass]
                    ? (width - xStart[pass] + xStep[pass] - 1L) / xStep[pass]
                    : 0;
            long passHeight = height > yStart[pass]
                    ? (height - yStart[pass] + yStep[pass] - 1L) / yStep[pass]
                    : 0;
            if (passWidth == 0 || passHeight == 0) {
                continue;
            }
            long rowBytes = (passWidth * bitsPerPixel + 7L) / 8L;
            total += passHeight * (1L + rowBytes);
        }
        return total;
    }

    /** Inflates concatenated IDAT bytes with a hard output cap and exact scanline count check. */
    private static void validatePngImageData(byte[] compressed, long expectedScanlineBytes) {
        Inflater inflater = new Inflater();
        try {
            inflater.setInput(compressed);
            byte[] buffer = new byte[64 * 1024];
            long total = 0;
            while (!inflater.finished()) {
                int request = (int) Math.min(
                        buffer.length, expectedScanlineBytes - total + 1L);
                if (request <= 0) {
                    request = 1;
                }
                int produced;
                try {
                    produced = inflater.inflate(buffer, 0, request);
                } catch (DataFormatException error) {
                    throw JaException.invalidAttachment("PNG image data zlib stream is corrupt");
                }
                if (produced > 0) {
                    total += produced;
                    if (total > expectedScanlineBytes) {
                        throw JaException.invalidAttachment(
                                "PNG image data exceeds its expected scanline size");
                    }
                    continue;
                }
                if (inflater.finished()) {
                    break;
                }
                if (inflater.needsInput()) {
                    throw JaException.invalidAttachment(
                            "PNG image data zlib stream is truncated");
                }
                if (inflater.needsDictionary()) {
                    throw JaException.invalidAttachment(
                            "PNG image data requires an unsupported zlib dictionary");
                }
                throw JaException.invalidAttachment("PNG image data could not be decoded");
            }
            if (inflater.getRemaining() != 0) {
                throw JaException.invalidAttachment(
                        "PNG image data has trailing bytes after its zlib stream");
            }
            if (total != expectedScanlineBytes) {
                throw JaException.invalidAttachment(
                        "PNG image data scanlines are truncated or incomplete");
            }
        } finally {
            inflater.end();
        }
    }

    /** Computes the unsigned CRC-32 over a half-open byte range. */
    private static long crc32(byte[] data, int start, int end) {
        CRC32 checksum = new CRC32();
        checksum.update(data, start, end - start);
        return checksum.getValue();
    }

    /**
     * Walks JPEG marker segments with strict bounds checks, validates a SOF0/SOF1/SOF2 frame, and
     * requires both a scan header, a bounded end-of-image marker, and a clean decoder pass.
     */
    private static void validateJpeg(byte[] data) {
        if (data.length < 4
                || (data[0] & 0xFF) != 0xFF
                || (data[1] & 0xFF) != 0xD8) {
            throw JaException.invalidAttachment("Attachment is not a valid JPEG image");
        }
        int position = 2;
        boolean foundFrame = false;
        long frameWidth = 0;
        long frameHeight = 0;
        while (position < data.length) {
            if ((data[position] & 0xFF) != 0xFF) {
                throw JaException.invalidAttachment("JPEG marker stream is malformed");
            }
            while (position < data.length && (data[position] & 0xFF) == 0xFF) {
                position++;
            }
            if (position >= data.length) {
                throw JaException.invalidAttachment("JPEG image is truncated");
            }
            int marker = data[position] & 0xFF;
            position++;
            if (marker == 0xD9) {
                throw JaException.invalidAttachment(
                        "JPEG image is missing a supported frame or scan header");
            }
            if (marker == 0xD8 || marker == 0x00) {
                throw JaException.invalidAttachment("JPEG marker stream is malformed");
            }
            if (marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)) {
                continue;
            }
            if (position + 2 > data.length) {
                throw JaException.invalidAttachment("JPEG segment length is truncated");
            }
            int segmentLength = ((data[position] & 0xFF) << 8)
                    | (data[position + 1] & 0xFF);
            if (segmentLength < 2) {
                throw JaException.invalidAttachment("JPEG segment length is invalid");
            }
            if (position + segmentLength > data.length) {
                throw JaException.invalidAttachment("JPEG segment is truncated");
            }
            if (isJpegSofMarker(marker)) {
                if (marker != 0xC0 && marker != 0xC1 && marker != 0xC2) {
                    throw JaException.invalidAttachment("JPEG frame type is not supported");
                }
                if (segmentLength < 8) {
                    throw JaException.invalidAttachment("JPEG frame header is truncated");
                }
                frameHeight = ((data[position + 3] & 0xFF) << 8)
                        | (data[position + 4] & 0xFF);
                frameWidth = ((data[position + 5] & 0xFF) << 8)
                        | (data[position + 6] & 0xFF);
                validateDimensions("JPEG", frameWidth, frameHeight);
                foundFrame = true;
            }
            if (marker == 0xDA) {
                if (!foundFrame) {
                    throw JaException.invalidAttachment(
                            "JPEG image is missing a supported frame header");
                }
                if (!containsJpegEoi(data, position + segmentLength)) {
                    throw JaException.invalidAttachment("JPEG image is truncated or missing EOI");
                }
                validateDecodedImage(
                        "JPEG", data, "jpeg", frameWidth, frameHeight, true);
                return;
            }
            position += segmentLength;
        }
        throw JaException.invalidAttachment(
                "JPEG image is truncated or missing a scan header and EOI");
    }

    /** Returns whether the marker is a JPEG SOF variant that carries frame dimensions. */
    private static boolean isJpegSofMarker(int marker) {
        return marker >= 0xC0
                && marker <= 0xCF
                && marker != 0xC4
                && marker != 0xC8
                && marker != 0xCC;
    }

    /** Searches the entropy-coded scan region for the JPEG end-of-image marker. */
    private static boolean containsJpegEoi(byte[] data, int start) {
        for (int index = Math.max(0, start); index + 1 < data.length; index++) {
            if ((data[index] & 0xFF) == 0xFF && (data[index + 1] & 0xFF) == 0xD9) {
                return true;
            }
        }
        return false;
    }

    /**
     * Validates a GIF logical screen descriptor, optional color tables, at least one complete image
     * frame with bounded LZW sub-blocks, and a trailing GIF trailer byte.
     */
    private static void validateGif(byte[] data) {
        if (data.length < 13
                || (!matchesAscii(data, 0, "GIF87a") && !matchesAscii(data, 0, "GIF89a"))) {
            throw JaException.invalidAttachment("Attachment is not a valid GIF image");
        }
        long width = readUInt16LE(data, 6);
        long height = readUInt16LE(data, 8);
        validateDimensions("GIF", width, height);
        int packed = data[10] & 0xFF;
        int position = 13;
        if ((packed & 0x80) != 0) {
            long globalColorTableBytes = 3L * (1L << ((packed & 0x07) + 1));
            position = advanceWithinGif(data, position, globalColorTableBytes);
        }
        boolean sawImage = false;
        boolean sawTrailer = false;
        while (position < data.length) {
            int block = data[position] & 0xFF;
            if (block == 0x3B) {
                if (!sawImage) {
                    throw JaException.invalidAttachment(
                            "GIF image is missing a complete image frame");
                }
                position++;
                if (position != data.length) {
                    throw JaException.invalidAttachment(
                            "GIF image has trailing data after its trailer");
                }
                sawTrailer = true;
                break;
            }
            if (block == 0x21) {
                if (position + 2 > data.length) {
                    throw JaException.invalidAttachment("GIF extension header is truncated");
                }
                position += 2;
                position = skipGifSubBlocks(data, position);
                continue;
            }
            if (block == 0x2C) {
                if (position + 10 > data.length) {
                    throw JaException.invalidAttachment("GIF image descriptor is truncated");
                }
                long left = readUInt16LE(data, position + 1);
                long top = readUInt16LE(data, position + 3);
                long frameWidth = readUInt16LE(data, position + 5);
                long frameHeight = readUInt16LE(data, position + 7);
                int imagePacked = data[position + 9] & 0xFF;
                validateDimensions("GIF", frameWidth, frameHeight);
                if (left + frameWidth > width || top + frameHeight > height) {
                    throw JaException.invalidAttachment(
                            "GIF image frame bounds exceed the logical screen");
                }
                position += 10;
                if ((imagePacked & 0x80) != 0) {
                    long localColorTableBytes = 3L * (1L << ((imagePacked & 0x07) + 1));
                    position = advanceWithinGif(data, position, localColorTableBytes);
                }
                if (position >= data.length) {
                    throw JaException.invalidAttachment("GIF image frame data is truncated");
                }
                int minimumCodeSize = data[position] & 0xFF;
                if (minimumCodeSize < 2 || minimumCodeSize > 8) {
                    throw JaException.invalidAttachment("GIF LZW minimum code size is invalid");
                }
                position++;
                if (position >= data.length || (data[position] & 0xFF) == 0) {
                    throw JaException.invalidAttachment("GIF image frame has no image data");
                }
                byte[] lzwData = collectGifSubBlocks(data, position);
                position = skipGifSubBlocks(data, position);
                validateGifLzw(lzwData, minimumCodeSize, frameWidth * frameHeight);
                sawImage = true;
                continue;
            }
            throw JaException.invalidAttachment("GIF image block structure is invalid");
        }
        if (!sawImage || !sawTrailer) {
            throw JaException.invalidAttachment(
                    "GIF image is missing a complete image frame or trailer");
        }
        validateDecodedImage("GIF", data, "gif", width, height, false);
    }

    /** Collects the concatenated payload bytes of a bounded GIF sub-block chain. */
    private static byte[] collectGifSubBlocks(byte[] data, int start) {
        ByteArrayOutputStream payload = new ByteArrayOutputStream();
        int position = start;
        while (true) {
            if (position >= data.length) {
                throw JaException.invalidAttachment("GIF data sub-block is truncated");
            }
            int size = data[position] & 0xFF;
            position++;
            if (size == 0) {
                return payload.toByteArray();
            }
            if (position + size > data.length) {
                throw JaException.invalidAttachment("GIF data sub-block is truncated");
            }
            payload.write(data, position, size);
            position += size;
        }
    }

    /**
     * Fully decodes one GIF LZW bitstream and requires valid codes, enough pixels, an exact pixel
     * count for the frame descriptor, and an explicit end code.
     *
     * <p>ImageIO readers can tolerate malformed LZW sub-blocks and still return a placeholder
     * image, so structural validation performs the table and bitstream checks before the decoder
     * pass confirms the frame is actually readable within the already-checked pixel budget.
     */
    private static void validateGifLzw(byte[] compressed, int minimumCodeSize, long expectedPixels) {
        int clearCode = 1 << minimumCodeSize;
        int endCode = clearCode + 1;
        int[] prefix = new int[MAX_LZW_DICTIONARY_SIZE];
        int[] suffix = new int[MAX_LZW_DICTIONARY_SIZE];
        int[] pixelCount = new int[MAX_LZW_DICTIONARY_SIZE];
        for (int index = 0; index < prefix.length; index++) {
            prefix[index] = -1;
        }
        for (int code = 0; code < clearCode; code++) {
            suffix[code] = code;
            pixelCount[code] = 1;
        }
        int nextCode = endCode + 1;
        int codeSize = minimumCodeSize + 1;
        int previousCode = -1;
        long decodedPixels = 0;
        int bitBuffer = 0;
        int bitCount = 0;
        int index = 0;
        boolean ended = false;
        while (true) {
            while (bitCount < codeSize) {
                if (index >= compressed.length) {
                    throw JaException.invalidAttachment("GIF LZW bitstream is truncated");
                }
                bitBuffer |= (compressed[index++] & 0xFF) << bitCount;
                bitCount += 8;
            }
            int code = bitBuffer & ((1 << codeSize) - 1);
            bitBuffer >>>= codeSize;
            bitCount -= codeSize;
            if (code == clearCode) {
                nextCode = endCode + 1;
                codeSize = minimumCodeSize + 1;
                previousCode = -1;
                continue;
            }
            if (code == endCode) {
                ended = true;
                break;
            }
            if (previousCode == -1) {
                if (code >= clearCode) {
                    throw JaException.invalidAttachment(
                            "GIF LZW stream starts with an invalid code");
                }
                decodedPixels += 1;
                if (decodedPixels > expectedPixels) {
                    throw JaException.invalidAttachment("GIF LZW stream exceeds frame pixel count");
                }
                previousCode = code;
                continue;
            }
            int emitted;
            int first;
            if (code < nextCode) {
                emitted = pixelCount[code];
                first = firstSymbol(prefix, suffix, code);
            } else if (code == nextCode && code < MAX_LZW_DICTIONARY_SIZE) {
                emitted = pixelCount[previousCode] + 1;
                first = firstSymbol(prefix, suffix, previousCode);
            } else {
                throw JaException.invalidAttachment("GIF LZW stream contains an invalid code");
            }
            decodedPixels += emitted;
            if (decodedPixels > expectedPixels) {
                throw JaException.invalidAttachment("GIF LZW stream exceeds frame pixel count");
            }
            if (nextCode < MAX_LZW_DICTIONARY_SIZE) {
                prefix[nextCode] = previousCode;
                suffix[nextCode] = first;
                pixelCount[nextCode] = pixelCount[previousCode] + 1;
                nextCode++;
                if (nextCode == (1 << codeSize) && codeSize < 12) {
                    codeSize++;
                }
            }
            previousCode = code;
        }
        if (!ended) {
            throw JaException.invalidAttachment("GIF LZW stream is missing its end code");
        }
        if (decodedPixels != expectedPixels) {
            throw JaException.invalidAttachment("GIF LZW stream does not decode the full frame");
        }
    }

    /** Returns the first symbol of an LZW dictionary entry by walking prefix links. */
    private static int firstSymbol(int[] prefix, int[] suffix, int code) {
        int current = code;
        while (prefix[current] >= 0) {
            current = prefix[current];
        }
        return suffix[current];
    }

    /**
     * Runs a bounded ImageIO decoder pass after structural and pixel preflight checks.
     *
     * <p>The decoded image dimensions are rechecked because decoder allocation must stay within the
     * same pixel budget, and any decoder warning is treated as corruption because tolerant readers
     * can otherwise return placeholder pixels for truncated JPEG or GIF bitstreams.
     */
    private static void validateDecodedImage(
            String format,
            byte[] data,
            String readerName,
            long declaredWidth,
            long declaredHeight,
            boolean requireExactDimensions) {
        try (ImageInputStream input =
                new MemoryCacheImageInputStream(new ByteArrayInputStream(data))) {
            Iterator<ImageReader> readers = ImageIO.getImageReadersByFormatName(readerName);
            if (!readers.hasNext()) {
                throw JaException.invalidAttachment(format + " image decoder is unavailable");
            }
            ImageReader reader = readers.next();
            List<String> warnings = new ArrayList<>();
            try {
                reader.addIIOReadWarningListener((source, warning) -> warnings.add(warning));
                reader.setInput(input, false, true);
                int decodedWidth = reader.getWidth(0);
                int decodedHeight = reader.getHeight(0);
                validateDimensions(format, decodedWidth, decodedHeight);
                if (requireExactDimensions
                        && (decodedWidth != declaredWidth || decodedHeight != declaredHeight)) {
                    throw JaException.invalidAttachment(
                            format + " image dimensions are inconsistent");
                }
                BufferedImage image = reader.read(0);
                if (image == null) {
                    throw JaException.invalidAttachment(format + " image frame cannot be decoded");
                }
                validateDimensions(format, image.getWidth(), image.getHeight());
                if (!warnings.isEmpty()) {
                    throw JaException.invalidAttachment(format + " image bitstream is corrupt");
                }
            } finally {
                reader.dispose();
            }
        } catch (JaException error) {
            throw error;
        } catch (IOException | RuntimeException error) {
            throw JaException.invalidAttachment(format + " image bitstream is corrupt");
        }
    }

    /** Advances a bounded GIF cursor after verifying the requested bytes remain in the image. */
    private static int advanceWithinGif(byte[] data, int position, long byteCount) {
        long next = (long) position + byteCount;
        if (next > data.length) {
            throw JaException.invalidAttachment("GIF image data is truncated");
        }
        return (int) next;
    }

    /** Walks a GIF zero-terminated data sub-block chain with strict bounds checks. */
    private static int skipGifSubBlocks(byte[] data, int start) {
        int position = start;
        while (true) {
            if (position >= data.length) {
                throw JaException.invalidAttachment("GIF data sub-block is truncated");
            }
            int size = data[position] & 0xFF;
            position++;
            if (size == 0) {
                return position;
            }
            if (position + size > data.length) {
                throw JaException.invalidAttachment("GIF data sub-block is truncated");
            }
            position += size;
        }
    }

    /**
     * Walks every RIFF/WEBP chunk within the declared container boundary and requires a complete
     * VP8/VP8L bitstream (or an ANMF animation frame carrying one), rejecting truncated partitions,
     * corrupted headers, and VP8X-only shells.
     */
    private static void validateWebp(byte[] data) {
        if (data.length < 20
                || !matchesAscii(data, 0, "RIFF")
                || !matchesAscii(data, 8, "WEBP")) {
            throw JaException.invalidAttachment("Attachment is not a valid WebP image");
        }
        long riffSize = readUInt32LE(data, 4);
        long expectedLength = riffSize + 8;
        if (riffSize < 4 || expectedLength > data.length || expectedLength != data.length) {
            throw JaException.invalidAttachment("WebP container size is invalid or truncated");
        }
        int limit = data.length;
        int position = 12;
        boolean sawExtended = false;
        boolean sawLossy = false;
        boolean sawLossless = false;
        boolean sawAnimation = false;
        boolean sawBitstream = false;
        long canvasWidth = 0;
        long canvasHeight = 0;
        long lossyWidth = 0;
        long lossyHeight = 0;
        long losslessWidth = 0;
        long losslessHeight = 0;
        while (position < limit) {
            if (position + 8 > limit) {
                throw JaException.invalidAttachment("WebP chunk header is truncated");
            }
            long chunkSize = readUInt32LE(data, position + 4);
            long chunkDataStart = (long) position + 8;
            long chunkDataEnd = chunkDataStart + chunkSize;
            if (chunkSize > Integer.MAX_VALUE || chunkDataEnd > limit) {
                throw JaException.invalidAttachment("WebP chunk is truncated");
            }
            int dataStart = (int) chunkDataStart;
            int dataEnd = (int) chunkDataEnd;
            if (matchesAscii(data, position, "VP8 ")) {
                long[] dimensions = validateWebpLossy(data, dataStart, chunkSize);
                lossyWidth = dimensions[0];
                lossyHeight = dimensions[1];
                sawLossy = true;
                sawBitstream = true;
            } else if (matchesAscii(data, position, "VP8L")) {
                long[] dimensions = validateWebpLossless(data, dataStart, chunkSize);
                losslessWidth = dimensions[0];
                losslessHeight = dimensions[1];
                sawLossless = true;
                sawBitstream = true;
            } else if (matchesAscii(data, position, "VP8X")) {
                long[] dimensions = validateWebpExtended(data, dataStart, chunkSize);
                canvasWidth = dimensions[0];
                canvasHeight = dimensions[1];
                sawExtended = true;
            } else if (matchesAscii(data, position, "ANMF")) {
                validateWebpAnimationFrame(
                        data, dataStart, chunkSize, canvasWidth, canvasHeight);
                sawAnimation = true;
                sawBitstream = true;
            }
            int next = dataEnd;
            if ((chunkSize & 1L) == 1L) {
                if (next >= limit || data[next] != 0) {
                    throw JaException.invalidAttachment(
                            "WebP chunk padding is missing or malformed");
                }
                next++;
            }
            position = next;
        }
        if (position != limit) {
            throw JaException.invalidAttachment("WebP chunk structure is malformed");
        }
        if (!sawBitstream) {
            throw JaException.invalidAttachment(
                    "WebP image is missing a decodable image bitstream chunk");
        }
        if (sawExtended && !sawAnimation) {
            if (sawLossy
                    && (lossyWidth != canvasWidth || lossyHeight != canvasHeight)) {
                throw JaException.invalidAttachment(
                        "WebP canvas dimensions do not match the VP8 bitstream");
            }
            if (sawLossless
                    && (losslessWidth != canvasWidth || losslessHeight != canvasHeight)) {
                throw JaException.invalidAttachment(
                        "WebP canvas dimensions do not match the VP8L bitstream");
            }
        }
    }

    /**
     * Validates a lossy VP8 key frame tag, start code, dimensions, every compressed header field,
     * all macroblock prediction records, and all residual coefficient tokens.
     *
     * <p>Each boolean decoder is confined to its exact partition. Plausible magic and dimensions are
     * therefore insufficient: truncated partitions, invalid macroblock modes, and forged token
     * streams are rejected before the image can be forwarded to a provider.
     *
     * @return two-element array containing width and height
     */
    private static long[] validateWebpLossy(byte[] data, int offset, long chunkSize) {
        if (chunkSize < 10) {
            throw JaException.invalidAttachment("WebP VP8 chunk is truncated");
        }
        long frameTag = (data[offset] & 0xFFL)
                | ((data[offset + 1] & 0xFFL) << 8)
                | ((data[offset + 2] & 0xFFL) << 16);
        int frameType = (int) (frameTag & 1L);
        if (frameType != 0) {
            throw JaException.invalidAttachment("WebP VP8 frame is not a key frame");
        }
        int version = (int) ((frameTag >>> 1) & 0x7L);
        if (version > 3) {
            throw JaException.invalidAttachment("WebP VP8 profile is invalid");
        }
        if (((frameTag >>> 4) & 0x1L) != 1L) {
            throw JaException.invalidAttachment("WebP VP8 key frame is not marked visible");
        }
        long firstPartitionSize = (frameTag >>> 5) & 0x7FFFFL;
        if (firstPartitionSize < 1 || 10L + firstPartitionSize >= chunkSize) {
            throw JaException.invalidAttachment("WebP VP8 partition sizes are truncated");
        }
        if ((data[offset + 3] & 0xFF) != 0x9D
                || (data[offset + 4] & 0xFF) != 0x01
                || (data[offset + 5] & 0xFF) != 0x2A) {
            throw JaException.invalidAttachment("WebP VP8 frame header is invalid");
        }
        long width = readUInt16LE(data, offset + 6) & 0x3FFFL;
        long height = readUInt16LE(data, offset + 8) & 0x3FFFL;
        validateDimensions("WebP", width, height);
        Vp8KeyframeDecoder.validate(
                data, offset + 10, (int) firstPartitionSize,
                (int) (chunkSize - 10L - firstPartitionSize),
                (int) width, (int) height);
        return new long[] {width, height};
    }

    /**
     * Decodes and validates a complete bounded VP8L lossless bitstream.
     *
     * <p>The header, transforms, color cache, Huffman groups (simple and code-length coded), and
     * LZ77/literal pixel stream are all decoded within the chunk boundary until exactly
     * {@code width * height} pixels are produced. Truncated prefixes, invalid prefix codes, and
     * zero-filled synthetic payloads fail before the image is accepted.
     *
     * @return two-element array containing width and height
     */
    private static long[] validateWebpLossless(byte[] data, int offset, long chunkSize) {
        if (chunkSize < 5) {
            throw JaException.invalidAttachment("WebP VP8L chunk is truncated");
        }
        if ((data[offset] & 0xFF) != 0x2F) {
            throw JaException.invalidAttachment("WebP VP8L signature is invalid");
        }
        long bits = readUInt32LE(data, offset + 1);
        long version = (bits >>> 29) & 0x7L;
        if (version != 0) {
            throw JaException.invalidAttachment("WebP VP8L version is invalid");
        }
        long width = (bits & 0x3FFFL) + 1;
        long height = ((bits >>> 14) & 0x3FFFL) + 1;
        validateDimensions("WebP", width, height);
        int payloadLength = (int) chunkSize - 5;
        if (payloadLength <= 0) {
            throw JaException.invalidAttachment("WebP VP8L bitstream is truncated");
        }
        Vp8lBitReader bitReader = new Vp8lBitReader(data, offset + 5, payloadLength);
        Vp8lDecoder decoder = new Vp8lDecoder(bitReader);
        decoder.decodeImageStream((int) width, (int) height, true, false);
        long remainingBits = bitReader.remainingBits();
        if (remainingBits >= 8) {
            throw JaException.invalidAttachment("WebP VP8L bitstream has trailing data");
        }
        if (remainingBits > 0 && bitReader.readBits((int) remainingBits) != 0) {
            throw JaException.invalidAttachment("WebP VP8L padding bits are not zero");
        }
        return new long[] {width, height};
    }

    /**
     * Validates a VP8X extended header and returns its canvas dimensions.
     *
     * @return two-element array containing canvas width and height
     */
    private static long[] validateWebpExtended(byte[] data, int offset, long chunkSize) {
        if (chunkSize < 10) {
            throw JaException.invalidAttachment("WebP VP8X chunk is truncated");
        }
        if ((data[offset + 1] & 0xFF) != 0
                || (data[offset + 2] & 0xFF) != 0
                || (data[offset + 3] & 0xFF) != 0) {
            throw JaException.invalidAttachment("WebP VP8X reserved bytes are not zero");
        }
        long width = readUInt24LE(data, offset + 4) + 1;
        long height = readUInt24LE(data, offset + 7) + 1;
        validateDimensions("WebP", width, height);
        return new long[] {width, height};
    }

    /** Validates one bounded ANMF frame header and requires its nested VP8/VP8L bitstream. */
    private static void validateWebpAnimationFrame(
            byte[] data,
            int offset,
            long chunkSize,
            long canvasWidth,
            long canvasHeight) {
        if (chunkSize < 16) {
            throw JaException.invalidAttachment("WebP ANMF chunk is truncated");
        }
        long frameX = readUInt24LE(data, offset) * 2;
        long frameY = readUInt24LE(data, offset + 3) * 2;
        long frameWidth = readUInt24LE(data, offset + 6) + 1;
        long frameHeight = readUInt24LE(data, offset + 9) + 1;
        validateDimensions("WebP", frameWidth, frameHeight);
        if (canvasWidth > 0
                && (frameX + frameWidth > canvasWidth || frameY + frameHeight > canvasHeight)) {
            throw JaException.invalidAttachment("WebP ANMF frame exceeds its canvas bounds");
        }
        int position = offset + 16;
        int end = offset + (int) chunkSize;
        boolean frameHasBitstream = false;
        while (position < end) {
            if (position + 8 > end) {
                throw JaException.invalidAttachment("WebP ANMF frame data is truncated");
            }
            long innerSize = readUInt32LE(data, position + 4);
            long innerDataStart = (long) position + 8;
            long innerDataEnd = innerDataStart + innerSize;
            if (innerSize > Integer.MAX_VALUE || innerDataEnd > end) {
                throw JaException.invalidAttachment("WebP ANMF frame data chunk is truncated");
            }
            int innerStart = (int) innerDataStart;
            int innerEnd = (int) innerDataEnd;
            if (matchesAscii(data, position, "VP8 ")) {
                long[] dimensions = validateWebpLossy(data, innerStart, innerSize);
                if (dimensions[0] != frameWidth || dimensions[1] != frameHeight) {
                    throw JaException.invalidAttachment(
                            "WebP ANMF frame dimensions do not match its VP8 bitstream");
                }
                frameHasBitstream = true;
            } else if (matchesAscii(data, position, "VP8L")) {
                long[] dimensions = validateWebpLossless(data, innerStart, innerSize);
                if (dimensions[0] != frameWidth || dimensions[1] != frameHeight) {
                    throw JaException.invalidAttachment(
                            "WebP ANMF frame dimensions do not match its VP8L bitstream");
                }
                frameHasBitstream = true;
            }
            int next = innerEnd;
            if ((innerSize & 1L) == 1L) {
                if (next >= end || data[next] != 0) {
                    throw JaException.invalidAttachment(
                            "WebP ANMF frame chunk padding is missing or malformed");
                }
                next++;
            }
            position = next;
        }
        if (!frameHasBitstream) {
            throw JaException.invalidAttachment("WebP ANMF frame is missing its image bitstream");
        }
    }

    /**
     * Validates a bounded PDF object graph: header, final startxref and %%EOF, xref table or xref
     * stream at the declared offset, trailer or xref dictionary /Root, catalog, pages tree count,
     * and encryption rejection.
     *
     * <p>Encrypted documents are rejected because provider-side PDF understanding requires readable
     * page content, and an excessive page count is refused before any provider upload.
     */
    private static void validatePdf(byte[] data) {
        if (!hasPdfHeader(data)) {
            throw JaException.invalidAttachment(
                    "Attachment is not a valid PDF document: missing PDF header");
        }
        if (containsPdfNameToken(data, PDF_ENCRYPT_TOKEN)) {
            throw JaException.invalidAttachment("Encrypted PDF attachments are not supported");
        }
        int startxrefPosition = lastIndexOfPdfKeyword(data, PDF_STARTXREF);
        if (startxrefPosition < 0) {
            throw JaException.invalidAttachment("PDF document is missing startxref");
        }
        int cursor = skipPdfWhitespaceAndComments(data, startxrefPosition + PDF_STARTXREF.length);
        int digitsStart = cursor;
        while (cursor < data.length && isPdfDigit(data[cursor])) {
            cursor++;
        }
        if (cursor == digitsStart) {
            throw JaException.invalidAttachment("PDF startxref is missing its byte offset");
        }
        PdfNumber offsetNumber = parsePdfUnsignedNumber(data, digitsStart, data.length);
        if (offsetNumber == null || offsetNumber.end() != cursor) {
            throw JaException.invalidAttachment("PDF startxref byte offset is malformed");
        }
        long xrefOffset = offsetNumber.value();
        if (xrefOffset <= 0 || xrefOffset >= data.length) {
            throw JaException.invalidAttachment("PDF startxref byte offset is out of bounds");
        }
        int afterOffset = skipPdfWhitespace(data, cursor);
        if (!matches(data, afterOffset, PDF_EOF)) {
            throw JaException.invalidAttachment("PDF document is missing %%EOF trailer");
        }
        int xrefPosition = (int) xrefOffset;
        Map<Long, Long> objectOffsets = new HashMap<>();
        PdfDictionary trailerDictionary;
        if (isPdfKeywordAt(data, xrefPosition, "xref")) {
            trailerDictionary = parseClassicXref(data, xrefPosition, objectOffsets);
        } else {
            PdfObjectHeader xrefHeader = parsePdfObjectHeaderAt(data, xrefPosition);
            if (xrefHeader == null) {
                throw JaException.invalidAttachment(
                        "PDF startxref does not reference a valid xref table or stream object");
            }
            int dictStart = skipPdfWhitespaceAndComments(data, xrefHeader.afterKeyword());
            if (!matchesAscii(data, dictStart, "<<")) {
                throw JaException.invalidAttachment(
                        "PDF xref stream object is missing its dictionary");
            }
            int dictEnd = findPdfDictionaryEnd(data, dictStart);
            trailerDictionary = new PdfDictionary(dictStart, dictEnd);
            if (!pdfDictionaryHasNameValue(data, trailerDictionary, "/Type", "/XRef")) {
                throw JaException.invalidAttachment(
                        "PDF startxref object is not a cross-reference stream");
            }
            validateXrefStream(data, trailerDictionary, objectOffsets);
        }
        PdfRef rootReference = findPdfNameReference(data, trailerDictionary, "/Root");
        if (rootReference == null) {
            throw JaException.invalidAttachment(
                    "PDF trailer or xref stream dictionary is missing a valid /Root reference");
        }
        PdfDictionary catalog = resolvePdfObject(
                data, rootReference, objectOffsets, true);
        if (!pdfDictionaryHasNameValue(data, catalog, "/Type", "/Catalog")) {
            throw JaException.invalidAttachment(
                    "PDF document is missing a valid /Type /Catalog object");
        }
        PdfRef pagesReference = findPdfNameReference(data, catalog, "/Pages");
        if (pagesReference == null) {
            throw JaException.invalidAttachment(
                    "PDF catalog is missing a valid /Pages reference");
        }
        validatePdfPageTree(data, pagesReference, objectOffsets);
    }

    /**
     * Validates an xref stream dictionary and its bounded decoded entries.
     *
     * <p>The required {@code /Size}, three {@code /W} entry widths, stream line ending, declared
     * {@code /Length}, filter, clean decompression, and exact decoded row count are checked before
     * any object offsets are trusted. This replaces the previous keyword-only check.
     */
    private static void validateXrefStream(
            byte[] data, PdfDictionary dictionary, Map<Long, Long> objectOffsets) {
        Long size = findPdfNameInteger(data, dictionary, "/Size");
        if (size == null || size <= 0 || size > MAX_PDF_XREF_ENTRIES) {
            throw JaException.invalidAttachment("PDF xref stream has an invalid /Size");
        }
        int[] widths = parseXrefWidths(data, dictionary);
        int entryWidth = widths[0] + widths[1] + widths[2];
        long expectedDecoded;
        try {
            expectedDecoded = Math.multiplyExact(size, (long) entryWidth);
        } catch (ArithmeticException error) {
            throw JaException.invalidAttachment("PDF xref stream size overflows");
        }
        if (expectedDecoded <= 0 || expectedDecoded > MAX_PDF_XREF_STREAM_DECODED_BYTES) {
            throw JaException.invalidAttachment(
                    "PDF xref stream decoded size exceeds its safe limit");
        }
        long streamLength = findPdfStreamLength(data, dictionary, objectOffsets);
        if (streamLength <= 0 || streamLength > data.length) {
            throw JaException.invalidAttachment("PDF xref stream length is invalid");
        }
        int streamPosition = skipPdfWhitespaceAndComments(data, dictionary.end());
        if (!isPdfKeywordAt(data, streamPosition, "stream")) {
            throw JaException.invalidAttachment(
                    "PDF xref stream object is missing its stream keyword");
        }
        int dataStart = pdfStreamDataStart(data, streamPosition + 6);
        long dataEndLong = (long) dataStart + streamLength;
        if (dataEndLong > data.length) {
            throw JaException.invalidAttachment("PDF xref stream is truncated");
        }
        int dataEnd = (int) dataEndLong;
        int afterData = skipPdfWhitespace(data, dataEnd);
        if (!isPdfKeywordAt(data, afterData, "endstream")) {
            throw JaException.invalidAttachment("PDF xref stream is missing its endstream marker");
        }
        String filter = findPdfFilterName(data, dictionary);
        byte[] decoded;
        if (filter == null) {
            decoded = Arrays.copyOfRange(data, dataStart, dataEnd);
        } else if ("FlateDecode".equals(filter) || "Fl".equals(filter)) {
            decoded = inflatePdfStream(data, dataStart, dataEnd, expectedDecoded);
        } else {
            throw JaException.invalidAttachment(
                    "PDF xref stream uses an unsupported filter");
        }
        if (decoded.length != expectedDecoded) {
            throw JaException.invalidAttachment(
                    "PDF xref stream decoded size does not match /Size and /W");
        }
        for (long objectNumber = 0; objectNumber < size; objectNumber++) {
            int rowOffset = (int) (objectNumber * entryWidth);
            long type = widths[0] == 0
                    ? 1
                    : readUIntBE(decoded, rowOffset, widths[0]);
            int fieldOffset = rowOffset + widths[0];
            long secondField = readUIntBE(decoded, fieldOffset, widths[1]);
            fieldOffset += widths[1];
            long thirdField = readUIntBE(decoded, fieldOffset, widths[2]);
            if (type == 1) {
                if (secondField <= 0 || secondField >= data.length) {
                    throw JaException.invalidAttachment(
                            "PDF xref stream entry offset is out of bounds");
                }
                objectOffsets.put(objectNumber, secondField);
            } else if (type != 0 && type != 2) {
                throw JaException.invalidAttachment("PDF xref stream entry type is invalid");
            } else if ((type == 0 && thirdField < 0) || (type == 2 && secondField < 0)) {
                throw JaException.invalidAttachment("PDF xref stream entry fields are invalid");
            }
        }
    }

    /** Parses and validates the three bounded entry widths from an xref stream /W array. */
    private static int[] parseXrefWidths(byte[] data, PdfDictionary dictionary) {
        int valuePosition = findPdfNameInRange(
                data, dictionary.start(), dictionary.end(), "/W");
        if (valuePosition < 0) {
            throw JaException.invalidAttachment("PDF xref stream is missing its /W array");
        }
        int position = skipPdfWhitespaceAndComments(data, valuePosition);
        if (position >= dictionary.end() || data[position] != '[') {
            PdfRefToken reference = parsePdfRefToken(data, position, dictionary.end());
            if (reference == null) {
                throw JaException.invalidAttachment("PDF xref stream /W value is invalid");
            }
            int objectStart = findPdfObjectStart(
                    data, reference.reference(), Map.of(), false);
            position = skipPdfWhitespaceAndComments(data, objectStart);
        }
        if (position >= data.length || data[position] != '[') {
            throw JaException.invalidAttachment("PDF xref stream /W value is not an array");
        }
        int arrayEnd = findPdfArrayEnd(data, position);
        int limit = arrayEnd - 1;
        int cursor = position + 1;
        int[] widths = new int[3];
        int count = 0;
        while (true) {
            cursor = skipPdfWhitespaceAndComments(data, cursor);
            if (cursor >= limit) {
                break;
            }
            if (count >= 3) {
                throw JaException.invalidAttachment(
                        "PDF xref stream /W must contain exactly three widths");
            }
            PdfNumber width = parsePdfUnsignedNumber(data, cursor, limit);
            if (width == null || width.value() > 8) {
                throw JaException.invalidAttachment(
                        "PDF xref stream /W entry width is invalid");
            }
            widths[count++] = (int) width.value();
            cursor = width.end();
        }
        if (count != 3 || widths[0] + widths[1] + widths[2] <= 0) {
            throw JaException.invalidAttachment(
                    "PDF xref stream /W must contain three valid widths");
        }
        return widths;
    }

    /** Resolves the declared xref stream /Length as a direct or indirect non-negative integer. */
    private static long findPdfStreamLength(
            byte[] data, PdfDictionary dictionary, Map<Long, Long> objectOffsets) {
        int valuePosition = findPdfNameInRange(
                data, dictionary.start(), dictionary.end(), "/Length");
        if (valuePosition < 0) {
            throw JaException.invalidAttachment("PDF xref stream is missing its /Length");
        }
        int position = skipPdfWhitespaceAndComments(data, valuePosition);
        PdfNumber direct = parsePdfUnsignedNumber(data, position, dictionary.end());
        if (direct != null) {
            return direct.value();
        }
        PdfRefToken reference = parsePdfRefToken(data, position, dictionary.end());
        if (reference == null) {
            throw JaException.invalidAttachment("PDF xref stream /Length value is invalid");
        }
        int objectStart = findPdfObjectStart(
                data, reference.reference(), objectOffsets, false);
        int valueStart = skipPdfWhitespaceAndComments(data, objectStart);
        PdfNumber number = parsePdfUnsignedNumber(data, valueStart, data.length);
        if (number == null) {
            throw JaException.invalidAttachment(
                    "PDF xref stream /Length object is not an integer");
        }
        int afterNumber = skipPdfWhitespaceAndComments(data, number.end());
        if (!isPdfKeywordAt(data, afterNumber, "endobj")) {
            throw JaException.invalidAttachment(
                    "PDF xref stream /Length object is malformed");
        }
        return number.value();
    }

    /** Requires the PDF stream keyword to be followed by a real line ending. */
    private static int pdfStreamDataStart(byte[] data, int afterKeyword) {
        int position = afterKeyword;
        if (position < data.length && data[position] == '\r') {
            position++;
            if (position < data.length && data[position] == '\n') {
                position++;
            }
            return position;
        }
        if (position < data.length && data[position] == '\n') {
            return position + 1;
        }
        throw JaException.invalidAttachment(
                "PDF stream keyword is not followed by a line ending");
    }

    /** Returns the single xref stream filter name, or null when the stream is unfiltered. */
    private static String findPdfFilterName(byte[] data, PdfDictionary dictionary) {
        int valuePosition = findPdfNameInRange(
                data, dictionary.start(), dictionary.end(), "/Filter");
        if (valuePosition < 0) {
            return null;
        }
        int position = skipPdfWhitespaceAndComments(data, valuePosition);
        if (position < dictionary.end() && data[position] == '/') {
            return readPdfNameToken(data, position, dictionary.end());
        }
        if (position < data.length && data[position] == '[') {
            int arrayEnd = findPdfArrayEnd(data, position);
            int cursor = position + 1;
            int limit = arrayEnd - 1;
            String name = null;
            while (true) {
                cursor = skipPdfWhitespaceAndComments(data, cursor);
                if (cursor >= limit) {
                    break;
                }
                if (data[cursor] != '/') {
                    throw JaException.invalidAttachment(
                            "PDF xref stream filter array is malformed");
                }
                String parsed = readPdfNameToken(data, cursor, limit);
                if (name != null) {
                    throw JaException.invalidAttachment(
                            "PDF xref stream uses an unsupported filter chain");
                }
                name = parsed;
                cursor += 1 + parsed.length();
            }
            return name;
        }
        throw JaException.invalidAttachment("PDF xref stream filter value is invalid");
    }

    /** Reads one PDF name token after its leading slash. */
    private static String readPdfNameToken(byte[] data, int slashPosition, int limit) {
        int cursor = slashPosition + 1;
        int start = cursor;
        while (cursor < limit && isPdfRegular(data[cursor])) {
            cursor++;
        }
        if (cursor == start) {
            throw JaException.invalidAttachment("PDF name token is empty");
        }
        return new String(data, start, cursor - start, StandardCharsets.US_ASCII);
    }

    /** Inflates a bounded PDF xref stream and rejects corrupt, truncated, or oversized data. */
    private static byte[] inflatePdfStream(
            byte[] data, int start, int end, long maxDecodedBytes) {
        Inflater inflater = new Inflater();
        try {
            inflater.setInput(data, start, end - start);
            ByteArrayOutputStream output =
                    new ByteArrayOutputStream((int) Math.min(maxDecodedBytes, 8_192L));
            byte[] buffer = new byte[8_192];
            long total = 0;
            while (!inflater.finished()) {
                int produced;
                try {
                    produced = inflater.inflate(buffer);
                } catch (DataFormatException error) {
                    throw JaException.invalidAttachment(
                            "PDF xref stream zlib data is corrupt");
                }
                if (produced > 0) {
                    total += produced;
                    if (total > maxDecodedBytes) {
                        throw JaException.invalidAttachment(
                                "PDF xref stream expands beyond its declared size");
                    }
                    output.write(buffer, 0, produced);
                    continue;
                }
                if (inflater.finished()) {
                    break;
                }
                if (inflater.needsInput()) {
                    throw JaException.invalidAttachment(
                            "PDF xref stream zlib data is truncated");
                }
                if (inflater.needsDictionary()) {
                    throw JaException.invalidAttachment(
                            "PDF xref stream requires an unsupported zlib dictionary");
                }
                throw JaException.invalidAttachment(
                        "PDF xref stream could not be decompressed");
            }
            if (inflater.getRemaining() != 0) {
                throw JaException.invalidAttachment(
                        "PDF xref stream has trailing zlib bytes");
            }
            return output.toByteArray();
        } finally {
            inflater.end();
        }
    }

    /** Reads a big-endian unsigned integer field of up to eight bytes from a decoded xref row. */
    private static long readUIntBE(byte[] data, int offset, int width) {
        if (width < 0 || width > 8 || offset < 0 || offset + width > data.length) {
            throw JaException.invalidAttachment("PDF xref stream integer field is invalid");
        }
        long value = 0;
        for (int index = 0; index < width; index++) {
            value = (value << 8) | (data[offset + index] & 0xFFL);
        }
        if (value < 0) {
            throw JaException.invalidAttachment("PDF xref stream integer field overflows");
        }
        return value;
    }

    /**
     * Walks the actual PDF page tree from the catalog /Pages target and validates every node.
     *
     * <p>Reachable /Page leaves are counted independently of the declared /Count values, so an
     * inflated or mismatched /Pages /Count cannot disguise a broken or forged page tree. Cycles,
     * duplicate nodes, missing kids, and non-page/non-pages targets are rejected under bounded
     * depth, node, and page limits.
     */
    private static int validatePdfPageTree(
            byte[] data, PdfRef pagesReference, Map<Long, Long> objectOffsets) {
        PdfPageTreeWalker walker = new PdfPageTreeWalker(data, objectOffsets);
        int total = walker.visit(pagesReference, 0);
        if (total < 1) {
            throw JaException.invalidAttachment("PDF page tree contains no pages");
        }
        return total;
    }

    /** Recursive bounded page-tree walker with cycle detection and actual leaf counting. */
    private static final class PdfPageTreeWalker {
        private final byte[] data;
        private final Map<Long, Long> objectOffsets;
        private final Set<Long> visited = new HashSet<>();
        private int visitedNodes;

        /** Creates a walker sharing the parsed xref offset map. */
        private PdfPageTreeWalker(byte[] data, Map<Long, Long> objectOffsets) {
            this.data = data;
            this.objectOffsets = objectOffsets;
        }

        /** Validates one page-tree node and returns its actual reachable leaf page count. */
        private int visit(PdfRef reference, int depth) {
            if (depth > MAX_PDF_PAGE_TREE_DEPTH) {
                throw JaException.invalidAttachment("PDF page tree depth exceeds its safe limit");
            }
            if (!visited.add(reference.number())) {
                throw JaException.invalidAttachment(
                        "PDF page tree contains a cycle or duplicate reference");
            }
            visitedNodes++;
            if (visitedNodes > MAX_PDF_PAGE_TREE_NODES) {
                throw JaException.invalidAttachment(
                        "PDF page tree exceeds its bounded node limit");
            }
            int objectStart = findPdfObjectStart(
                    data, reference, objectOffsets, true);
            int valueStart = skipPdfWhitespaceAndComments(data, objectStart);
            if (!matchesAscii(data, valueStart, "<<")) {
                throw JaException.invalidAttachment(
                        "PDF page tree object is missing a dictionary");
            }
            PdfDictionary dictionary =
                    new PdfDictionary(valueStart, findPdfDictionaryEnd(data, valueStart));
            if (pdfDictionaryHasNameValue(data, dictionary, "/Type", "/Pages")) {
                Long declaredCount = findPdfNameInteger(data, dictionary, "/Count");
                if (declaredCount == null || declaredCount < 0) {
                    throw JaException.invalidAttachment(
                            "PDF pages object is missing a valid /Count");
                }
                PdfRange kids = findPdfKidsRange(data, dictionary);
                int actual = 0;
                int cursor = kids.start() + 1;
                int limit = kids.end() - 1;
                while (true) {
                    cursor = skipPdfWhitespaceAndComments(data, cursor);
                    if (cursor >= limit) {
                        break;
                    }
                    PdfRefToken child = parsePdfRefToken(data, cursor, limit);
                    if (child == null) {
                        throw JaException.invalidAttachment(
                                "PDF pages /Kids contains an invalid reference");
                    }
                    actual += visit(child.reference(), depth + 1);
                    cursor = child.end();
                }
                if (actual > MAX_PDF_PAGES) {
                    throw JaException.attachmentTooLarge(
                            "PDF document exceeds the maximum supported page count of "
                                    + MAX_PDF_PAGES);
                }
                if (actual != declaredCount) {
                    throw JaException.invalidAttachment(
                            "PDF pages /Count does not match its reachable page tree");
                }
                return actual;
            }
            if (pdfDictionaryHasNameValue(data, dictionary, "/Type", "/Page")) {
                return 1;
            }
            throw JaException.invalidAttachment(
                    "PDF page tree node has an unsupported /Type");
        }

        /** Resolves an inline or indirect /Kids array for one /Pages node. */
        private PdfRange findPdfKidsRange(byte[] data, PdfDictionary dictionary) {
            int valuePosition = findPdfNameInRange(
                    data, dictionary.start(), dictionary.end(), "/Kids");
            if (valuePosition < 0) {
                throw JaException.invalidAttachment("PDF pages object is missing its /Kids array");
            }
            int position = skipPdfWhitespaceAndComments(data, valuePosition);
            if (position < data.length && data[position] == '[') {
                return new PdfRange(position, findPdfArrayEnd(data, position));
            }
            PdfRefToken reference = parsePdfRefToken(data, position, dictionary.end());
            if (reference == null) {
                throw JaException.invalidAttachment("PDF pages /Kids reference is malformed");
            }
            int objectStart = findPdfObjectStart(
                    data, reference.reference(), objectOffsets, true);
            int arrayStart = skipPdfWhitespaceAndComments(data, objectStart);
            if (arrayStart >= data.length || data[arrayStart] != '[') {
                throw JaException.invalidAttachment(
                        "PDF pages /Kids target is not an array");
            }
            return new PdfRange(arrayStart, findPdfArrayEnd(data, arrayStart));
        }
    }

    /** Parses a classic xref table into object offsets and returns its bounded trailer dictionary. */
    private static PdfDictionary parseClassicXref(
            byte[] data, int xrefPosition, Map<Long, Long> objectOffsets) {
        int position = xrefPosition + 4;
        while (true) {
            position = skipPdfWhitespaceAndComments(data, position);
            if (position >= data.length) {
                throw JaException.invalidAttachment("PDF xref table is missing its trailer");
            }
            if (isPdfKeywordAt(data, position, "trailer")) {
                int dictStart = skipPdfWhitespaceAndComments(data, position + 7);
                if (!matchesAscii(data, dictStart, "<<")) {
                    throw JaException.invalidAttachment(
                            "PDF trailer is missing its dictionary");
                }
                int dictEnd = findPdfDictionaryEnd(data, dictStart);
                return new PdfDictionary(dictStart, dictEnd);
            }
            PdfNumber firstObject = parsePdfUnsignedNumber(data, position, data.length);
            if (firstObject == null || firstObject.value() > Integer.MAX_VALUE) {
                throw JaException.invalidAttachment("PDF xref table is malformed");
            }
            position = skipPdfWhitespaceAndComments(data, firstObject.end());
            PdfNumber count = parsePdfUnsignedNumber(data, position, data.length);
            if (count == null
                    || count.value() > MAX_PDF_XREF_ENTRIES
                    || count.value() > data.length / 4L + 1L) {
                throw JaException.invalidAttachment("PDF xref subsection is malformed");
            }
            position = count.end();
            if (firstObject.value() > Long.MAX_VALUE - count.value()) {
                throw JaException.invalidAttachment("PDF xref object numbers overflow");
            }
            for (long index = 0; index < count.value(); index++) {
                position = skipPdfWhitespaceAndComments(data, position);
                PdfNumber entryOffset = parsePdfUnsignedNumber(data, position, data.length);
                if (entryOffset == null) {
                    throw JaException.invalidAttachment(
                            "PDF xref entry offset is malformed");
                }
                position = skipPdfWhitespaceAndComments(data, entryOffset.end());
                PdfNumber entryGeneration = parsePdfUnsignedNumber(data, position, data.length);
                if (entryGeneration == null) {
                    throw JaException.invalidAttachment(
                            "PDF xref entry generation is malformed");
                }
                position = skipPdfWhitespaceAndComments(data, entryGeneration.end());
                if (position >= data.length) {
                    throw JaException.invalidAttachment("PDF xref entry is truncated");
                }
                int flag = data[position] & 0xFF;
                if (flag != 'n' && flag != 'f') {
                    throw JaException.invalidAttachment("PDF xref entry state is invalid");
                }
                position++;
                if (position < data.length && isPdfRegular(data[position])) {
                    throw JaException.invalidAttachment("PDF xref entry state is malformed");
                }
                if (flag == 'n') {
                    if (entryOffset.value() <= 0 || entryOffset.value() >= data.length) {
                        throw JaException.invalidAttachment(
                                "PDF xref entry offset is out of bounds");
                    }
                    objectOffsets.put(firstObject.value() + index, entryOffset.value());
                }
            }
        }
    }

    /** Parses an exact `<number> <generation> obj` header at the supplied offset. */
    private static PdfObjectHeader parsePdfObjectHeaderAt(byte[] data, int offset) {
        if (offset < 0 || offset >= data.length) {
            return null;
        }
        PdfNumber number = parsePdfUnsignedNumber(data, offset, data.length);
        if (number == null) {
            return null;
        }
        int position = skipPdfWhitespaceAndComments(data, number.end());
        PdfNumber generation = parsePdfUnsignedNumber(data, position, data.length);
        if (generation == null) {
            return null;
        }
        position = skipPdfWhitespaceAndComments(data, generation.end());
        if (!isPdfKeywordAt(data, position, "obj")) {
            return null;
        }
        return new PdfObjectHeader(number.value(), generation.value(), position + 3);
    }

    /** Resolves an indirect object dictionary through xref offsets or a bounded object-header scan. */
    private static PdfDictionary resolvePdfObject(
            byte[] data, PdfRef reference, Map<Long, Long> objectOffsets, boolean hasOffsets) {
        int objectStart = findPdfObjectStart(data, reference, objectOffsets, hasOffsets);
        return parsePdfObjectDictionary(data, objectStart);
    }

    /** Finds the byte offset immediately after a referenced object's `obj` keyword. */
    private static int findPdfObjectStart(
            byte[] data, PdfRef reference, Map<Long, Long> objectOffsets, boolean hasOffsets) {
        if (hasOffsets) {
            Long offset = objectOffsets.get(reference.number());
            if (offset == null) {
                throw JaException.invalidAttachment(
                        "PDF object reference is missing from the xref table");
            }
            if (offset <= 0 || offset >= data.length) {
                throw JaException.invalidAttachment("PDF object offset is out of bounds");
            }
            PdfObjectHeader header = parsePdfObjectHeaderAt(data, offset.intValue());
            if (header == null
                    || header.number() != reference.number()
                    || header.generation() != reference.generation()) {
                throw JaException.invalidAttachment(
                        "PDF xref entry does not match its object header");
            }
            return header.afterKeyword();
        }
        for (int position = 0; position < data.length; position++) {
            int value = data[position] & 0xFF;
            if (!isPdfDigit(value)) {
                continue;
            }
            if (position > 0 && isPdfRegular(data[position - 1])) {
                continue;
            }
            PdfNumber number = parsePdfUnsignedNumber(data, position, data.length);
            if (number == null) {
                continue;
            }
            int afterNumber = skipPdfWhitespaceAndComments(data, number.end());
            PdfNumber generation = parsePdfUnsignedNumber(data, afterNumber, data.length);
            if (generation == null) {
                position = number.end() - 1;
                continue;
            }
            int afterGeneration = skipPdfWhitespaceAndComments(data, generation.end());
            if (isPdfKeywordAt(data, afterGeneration, "obj")) {
                if (number.value() == reference.number()
                        && generation.value() == reference.generation()) {
                    return afterGeneration + 3;
                }
                position = afterGeneration + 2;
            } else {
                position = number.end() - 1;
            }
        }
        throw JaException.invalidAttachment("PDF object reference cannot be resolved");
    }

    /** Parses one indirect reference token and returns its exclusive end offset. */
    private static PdfRefToken parsePdfRefToken(byte[] data, int position, int limit) {
        int cursor = skipPdfWhitespaceAndComments(data, position);
        PdfNumber number = parsePdfUnsignedNumber(data, cursor, limit);
        if (number == null) {
            return null;
        }
        cursor = skipPdfWhitespaceAndComments(data, number.end());
        PdfNumber generation = parsePdfUnsignedNumber(data, cursor, limit);
        if (generation == null) {
            return null;
        }
        cursor = skipPdfWhitespaceAndComments(data, generation.end());
        if (cursor >= limit || (data[cursor] & 0xFF) != 'R') {
            return null;
        }
        int after = cursor + 1;
        if (after < limit && isPdfRegular(data[after])) {
            return null;
        }
        return new PdfRefToken(
                new PdfRef(number.value(), generation.value()), after);
    }

    /** Finds the matching end of a PDF array while skipping strings, comments, and nested values. */
    private static int findPdfArrayEnd(byte[] data, int arrayPosition) {
        if (arrayPosition < 0 || arrayPosition >= data.length || data[arrayPosition] != '[') {
            throw JaException.invalidAttachment("PDF array is missing its opening delimiter");
        }
        int depth = 0;
        int position = arrayPosition;
        while (position < data.length) {
            int value = data[position] & 0xFF;
            if (value == '%') {
                position = skipPdfComment(data, position, data.length);
                continue;
            }
            if (value == '(') {
                position = skipPdfLiteralString(data, position, data.length);
                continue;
            }
            if (value == '<') {
                if (position + 1 < data.length && data[position + 1] == '<') {
                    position = findPdfDictionaryEnd(data, position);
                    continue;
                }
                position = skipPdfHexString(data, position, data.length);
                continue;
            }
            if (value == '[') {
                depth++;
            } else if (value == ']') {
                depth--;
                if (depth == 0) {
                    return position + 1;
                }
            }
            position++;
        }
        throw JaException.invalidAttachment("PDF array is unterminated");
    }

    /** Parses one object's bounded dictionary after its `obj` keyword. */
    private static PdfDictionary parsePdfObjectDictionary(byte[] data, int afterKeyword) {
        int dictStart = skipPdfWhitespaceAndComments(data, afterKeyword);
        if (!matchesAscii(data, dictStart, "<<")) {
            throw JaException.invalidAttachment("PDF object is missing a dictionary");
        }
        return new PdfDictionary(dictStart, findPdfDictionaryEnd(data, dictStart));
    }

    /** Finds the matching end of a PDF dictionary while skipping strings, hex strings, and comments. */
    private static int findPdfDictionaryEnd(byte[] data, int dictionaryPosition) {
        if (!matchesAscii(data, dictionaryPosition, "<<")) {
            throw JaException.invalidAttachment(
                    "PDF dictionary is missing its opening delimiter");
        }
        int depth = 0;
        int position = dictionaryPosition;
        while (position < data.length) {
            int value = data[position] & 0xFF;
            if (value == '%') {
                position = skipPdfComment(data, position, data.length);
                continue;
            }
            if (value == '(') {
                position = skipPdfLiteralString(data, position, data.length);
                continue;
            }
            if (value == '<') {
                if (position + 1 < data.length && data[position + 1] == '<') {
                    depth++;
                    position += 2;
                    continue;
                }
                position = skipPdfHexString(data, position, data.length);
                continue;
            }
            if (value == '>') {
                if (position + 1 < data.length && data[position + 1] == '>') {
                    depth--;
                    position += 2;
                    if (depth == 0) {
                        return position;
                    }
                    continue;
                }
                throw JaException.invalidAttachment(
                        "PDF dictionary contains a malformed closing delimiter");
            }
            position++;
        }
        throw JaException.invalidAttachment("PDF dictionary is unterminated");
    }

    /** Finds a PDF name token inside a dictionary range while skipping strings and comments. */
    private static int findPdfNameInRange(byte[] data, int from, int to, String name) {
        byte[] token = name.getBytes(StandardCharsets.US_ASCII);
        int position = from;
        while (position < to) {
            int value = data[position] & 0xFF;
            if (value == '%') {
                position = skipPdfComment(data, position, to);
                continue;
            }
            if (value == '(') {
                position = skipPdfLiteralString(data, position, to);
                continue;
            }
            if (value == '<') {
                if (position + 1 < to && data[position + 1] == '<') {
                    position += 2;
                    continue;
                }
                position = skipPdfHexString(data, position, to);
                continue;
            }
            if (position + token.length <= to
                    && matches(data, position, token)
                    && (position + token.length >= to
                            || !isPdfRegular(data[position + token.length]))) {
                return position + token.length;
            }
            position++;
        }
        return -1;
    }

    /** Parses an indirect object reference value following the named dictionary key. */
    private static PdfRef findPdfNameReference(
            byte[] data, PdfDictionary dictionary, String name) {
        int valuePosition = findPdfNameInRange(data, dictionary.start(), dictionary.end(), name);
        if (valuePosition < 0) {
            return null;
        }
        int position = skipPdfWhitespaceAndComments(data, valuePosition);
        PdfNumber number = parsePdfUnsignedNumber(data, position, dictionary.end());
        if (number == null) {
            return null;
        }
        position = skipPdfWhitespaceAndComments(data, number.end());
        PdfNumber generation = parsePdfUnsignedNumber(data, position, dictionary.end());
        if (generation == null) {
            return null;
        }
        position = skipPdfWhitespaceAndComments(data, generation.end());
        if (position >= dictionary.end() || (data[position] & 0xFF) != 'R') {
            return null;
        }
        if (position + 1 < dictionary.end() && isPdfRegular(data[position + 1])) {
            return null;
        }
        return new PdfRef(number.value(), generation.value());
    }

    /** Parses a non-negative integer value following the named dictionary key. */
    private static Long findPdfNameInteger(byte[] data, PdfDictionary dictionary, String name) {
        int valuePosition = findPdfNameInRange(data, dictionary.start(), dictionary.end(), name);
        if (valuePosition < 0) {
            return null;
        }
        int position = skipPdfWhitespaceAndComments(data, valuePosition);
        if (position < dictionary.end() && (data[position] & 0xFF) == '-') {
            return null;
        }
        PdfNumber number = parsePdfUnsignedNumber(data, position, dictionary.end());
        return number == null ? null : number.value();
    }

    /** Returns whether a dictionary contains the exact named value `/Name /Expected`. */
    private static boolean pdfDictionaryHasNameValue(
            byte[] data, PdfDictionary dictionary, String name, String expectedValue) {
        int valuePosition = findPdfNameInRange(data, dictionary.start(), dictionary.end(), name);
        if (valuePosition < 0) {
            return false;
        }
        int position = skipPdfWhitespaceAndComments(data, valuePosition);
        int end = position + expectedValue.length();
        return end <= dictionary.end()
                && matchesAscii(data, position, expectedValue)
                && (end >= dictionary.end() || !isPdfRegular(data[end]));
    }

    /** Parses a bounded unsigned decimal token and verifies its following token boundary. */
    private static PdfNumber parsePdfUnsignedNumber(byte[] data, int position, int limit) {
        int start = position;
        long value = 0;
        while (position < limit) {
            int valueByte = data[position] & 0xFF;
            if (!isPdfDigit(valueByte)) {
                break;
            }
            int digit = valueByte - '0';
            if (value > (Long.MAX_VALUE - digit) / 10L) {
                return null;
            }
            value = value * 10L + digit;
            position++;
        }
        if (position == start) {
            return null;
        }
        if (position < limit && isPdfRegular(data[position])) {
            return null;
        }
        return new PdfNumber(value, position);
    }

    /** Returns whether a byte is an ASCII decimal digit. */
    private static boolean isPdfDigit(int value) {
        return value >= '0' && value <= '9';
    }

    /** Finds the final PDF keyword token whose boundaries are not part of a larger regular token. */
    private static int lastIndexOfPdfKeyword(byte[] data, byte[] token) {
        int limit = data.length - token.length;
        for (int index = limit; index >= 0; index--) {
            if (!matches(data, index, token)) {
                continue;
            }
            if (index > 0 && isPdfRegular(data[index - 1])) {
                continue;
            }
            int after = index + token.length;
            if (after < data.length && isPdfRegular(data[after])) {
                continue;
            }
            return index;
        }
        return -1;
    }

    /** Returns whether a complete PDF keyword token begins at the supplied offset. */
    private static boolean isPdfKeywordAt(byte[] data, int offset, String keyword) {
        if (offset < 0 || offset + keyword.length() > data.length) {
            return false;
        }
        if (!matchesAscii(data, offset, keyword)) {
            return false;
        }
        if (offset > 0 && isPdfRegular(data[offset - 1])) {
            return false;
        }
        int after = offset + keyword.length();
        return after >= data.length || !isPdfRegular(data[after]);
    }

    /** Skips a PDF comment through its terminating line ending within the supplied limit. */
    private static int skipPdfComment(byte[] data, int position, int limit) {
        int cursor = position + 1;
        while (cursor < limit) {
            int value = data[cursor] & 0xFF;
            cursor++;
            if (value == '\n' || value == '\r') {
                break;
            }
        }
        return cursor;
    }

    /** Skips a balanced PDF literal string while honoring escapes within the supplied limit. */
    private static int skipPdfLiteralString(byte[] data, int position, int limit) {
        int depth = 0;
        int cursor = position;
        while (cursor < limit) {
            int value = data[cursor] & 0xFF;
            if (value == '\\') {
                cursor += 2;
                continue;
            }
            if (value == '(') {
                depth++;
            }
            cursor++;
            if (value == ')') {
                depth--;
                if (depth == 0) {
                    return cursor;
                }
            }
        }
        throw JaException.invalidAttachment("PDF literal string is unterminated");
    }

    /** Skips a PDF hexadecimal string through its closing delimiter within the supplied limit. */
    private static int skipPdfHexString(byte[] data, int position, int limit) {
        int cursor = position + 1;
        while (cursor < limit) {
            int value = data[cursor] & 0xFF;
            cursor++;
            if (value == '>') {
                return cursor;
            }
        }
        throw JaException.invalidAttachment("PDF hex string is unterminated");
    }

    /** Checks that a PDF header begins within the first eight bytes of the file. */
    private static boolean hasPdfHeader(byte[] data) {
        int maxOffset = Math.min(7, data.length - PDF_1_HEADER.length);
        for (int offset = 0; offset <= maxOffset; offset++) {
            if (matches(data, offset, PDF_1_HEADER)
                    || matches(data, offset, PDF_2_HEADER)) {
                return true;
            }
        }
        return false;
    }

    /** Scans PDF name tokens for a complete name such as /Encrypt. */
    private static boolean containsPdfNameToken(byte[] data, byte[] token) {
        for (int index = 0; index + token.length <= data.length; index++) {
            if (!matches(data, index, token)) {
                continue;
            }
            if (index > 0 && isPdfRegular(data[index - 1])) {
                continue;
            }
            int after = index + token.length;
            if (after < data.length && isPdfRegular(data[after])) {
                continue;
            }
            return true;
        }
        return false;
    }

    /** Skips PDF whitespace without treating the %%EOF marker as a comment. */
    private static int skipPdfWhitespace(byte[] data, int start) {
        int cursor = start;
        while (cursor < data.length && isPdfWhitespace(data[cursor] & 0xFF)) {
            cursor++;
        }
        return cursor;
    }

    /** Skips PDF whitespace and percent comments between dictionary tokens. */
    private static int skipPdfWhitespaceAndComments(byte[] data, int start) {
        int cursor = start;
        while (cursor < data.length) {
            int value = data[cursor] & 0xFF;
            if (isPdfWhitespace(value)) {
                cursor++;
                continue;
            }
            if (value == '%') {
                cursor++;
                while (cursor < data.length) {
                    int commentByte = data[cursor] & 0xFF;
                    cursor++;
                    if (commentByte == '\n' || commentByte == '\r') {
                        break;
                    }
                }
                continue;
            }
            break;
        }
        return cursor;
    }

    /** Returns whether a byte is a PDF whitespace character. */
    private static boolean isPdfWhitespace(int value) {
        return value == 0
                || value == 9
                || value == 10
                || value == 12
                || value == 13
                || value == 32;
    }

    /** Returns whether a byte is a PDF regular character rather than a delimiter or whitespace. */
    private static boolean isPdfRegular(int value) {
        return !(isPdfWhitespace(value)
                || value == '('
                || value == ')'
                || value == '<'
                || value == '>'
                || value == '['
                || value == ']'
                || value == '{'
                || value == '}'
                || value == '/'
                || value == '%');
    }

    /** Validates a text document with strict UTF-8, NUL rejection, and binary-magic rejection. */
    private static void validateTextDocument(String mimeType, byte[] data) {
        if (hasDisguisedBinaryHeader(data)) {
            throw JaException.invalidAttachment(
                    "Attachment content is binary data masquerading as " + mimeType);
        }
        decodeStrictUtf8(data, mimeType);
    }

    /** Validates complete JSON syntax using strict UTF-8 and Jackson trailing-token rejection. */
    private static void validateJson(byte[] data) {
        if (hasDisguisedBinaryHeader(data)) {
            throw JaException.invalidAttachment(
                    "Attachment content is binary data masquerading as application/json");
        }
        String text = decodeStrictUtf8(data, "application/json");
        try (JsonParser parser = JSON_VALIDATOR.getFactory().createParser(text)) {
            JsonNode node = JSON_VALIDATOR.readTree(parser);
            if (node == null || node.isMissingNode()) {
                throw JaException.invalidAttachment("Attachment is not valid JSON");
            }
            if (parser.nextToken() != null) {
                throw JaException.invalidAttachment(
                        "Attachment JSON contains trailing content");
            }
        } catch (JaException error) {
            throw error;
        } catch (IOException | RuntimeException error) {
            throw JaException.invalidAttachment("Attachment is not valid JSON");
        }
    }

    /** Strictly decodes UTF-8 while rejecting malformed sequences and NUL bytes. */
    private static String decodeStrictUtf8(byte[] data, String mimeType) {
        for (byte value : data) {
            if (value == 0) {
                throw JaException.invalidAttachment(
                        "Attachment contains a NUL byte for MIME type " + mimeType);
            }
        }
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            CharBuffer decoded = decoder.decode(ByteBuffer.wrap(data));
            String text = decoded.toString();
            if (text.indexOf('\u0000') >= 0) {
                throw JaException.invalidAttachment(
                        "Attachment contains a NUL byte for MIME type " + mimeType);
            }
            return text;
        } catch (CharacterCodingException error) {
            throw JaException.invalidAttachment(
                    "Attachment is not valid UTF-8 for MIME type " + mimeType);
        }
    }

    /** Detects known binary file signatures that must never masquerade as text or JSON. */
    private static boolean hasDisguisedBinaryHeader(byte[] data) {
        if (data.length >= 2
                && (data[0] & 0xFF) == 0xFF
                && (data[1] & 0xFF) == 0xD8) {
            return true;
        }
        if (data.length >= 4
                && data[0] == 'P'
                && data[1] == 'K'
                && ((data[2] == 3 && data[3] == 4)
                        || (data[2] == 5 && data[3] == 6)
                        || (data[2] == 7 && data[3] == 8))) {
            return true;
        }
        if (data.length >= 4
                && data[0] == 0x7F
                && data[1] == 'E'
                && data[2] == 'L'
                && data[3] == 'F') {
            return true;
        }
        return matches(data, 0, PNG_SIGNATURE)
                || matchesAscii(data, 0, "GIF87a")
                || matchesAscii(data, 0, "GIF89a")
                || (matchesAscii(data, 0, "RIFF") && matchesAscii(data, 8, "WEBP"))
                || hasPdfHeader(data);
    }

    /** Enforces positive, bounded image dimensions and the decoded pixel safety cap. */
    private static void validateDimensions(String format, long width, long height) {
        if (width <= 0 || height <= 0) {
            throw JaException.invalidAttachment(
                    format + " image dimensions must be positive");
        }
        if (width > MAX_IMAGE_DIMENSION || height > MAX_IMAGE_DIMENSION) {
            throw JaException.invalidAttachment(
                    format + " image dimensions exceed the supported maximum of "
                            + MAX_IMAGE_DIMENSION);
        }
        long pixels = width * height;
        if (pixels > MAX_IMAGE_PIXELS) {
            throw JaException.invalidAttachment(
                    format + " image pixel count exceeds the safe limit of " + MAX_IMAGE_PIXELS);
        }
    }

    /** Builds the Jackson validator with explicit stream constraints and trailing-token rejection. */
    private static ObjectMapper createJsonValidator() {
        ObjectMapper mapper = new ObjectMapper();
        mapper.enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        mapper.getFactory().setStreamReadConstraints(StreamReadConstraints.builder()
                .maxNestingDepth(256)
                .maxNumberLength(1_000)
                .maxStringLength(16 * 1024 * 1024)
                .build());
        return mapper;
    }

    /** Reads a big-endian unsigned 32-bit integer as a long. */
    private static long readUInt32BE(byte[] data, int offset) {
        return ((long) (data[offset] & 0xFF) << 24)
                | ((long) (data[offset + 1] & 0xFF) << 16)
                | ((long) (data[offset + 2] & 0xFF) << 8)
                | (long) (data[offset + 3] & 0xFF);
    }

    /** Reads a little-endian unsigned 16-bit integer as a long. */
    private static long readUInt16LE(byte[] data, int offset) {
        return (long) (data[offset] & 0xFF)
                | ((long) (data[offset + 1] & 0xFF) << 8);
    }

    /** Reads a little-endian unsigned 32-bit integer as a long. */
    private static long readUInt32LE(byte[] data, int offset) {
        return (long) (data[offset] & 0xFF)
                | ((long) (data[offset + 1] & 0xFF) << 8)
                | ((long) (data[offset + 2] & 0xFF) << 16)
                | ((long) (data[offset + 3] & 0xFF) << 24);
    }

    /** Reads a little-endian unsigned 24-bit integer as a long. */
    private static long readUInt24LE(byte[] data, int offset) {
        return (long) (data[offset] & 0xFF)
                | ((long) (data[offset + 1] & 0xFF) << 8)
                | ((long) (data[offset + 2] & 0xFF) << 16);
    }

    /** Returns whether data contains the exact byte token at the given offset. */
    private static boolean matches(byte[] data, int offset, byte[] token) {
        if (offset < 0 || offset + token.length > data.length) {
            return false;
        }
        for (int index = 0; index < token.length; index++) {
            if (data[offset + index] != token[index]) {
                return false;
            }
        }
        return true;
    }

    /** Returns whether data contains the exact ASCII token at the given offset. */
    private static boolean matchesAscii(byte[] data, int offset, String token) {
        if (offset < 0 || offset + token.length() > data.length) {
            return false;
        }
        for (int index = 0; index < token.length(); index++) {
            char expected = token.charAt(index);
            if (expected > 0x7F || data[offset + index] != (byte) expected) {
                return false;
            }
        }
        return true;
    }

    /** Bounded unsigned PDF number token and its exclusive end offset. */
    private record PdfNumber(long value, int end) {
    }

    /** Parsed `<number> <generation> obj` header and the offset after its keyword. */
    private record PdfObjectHeader(long number, long generation, int afterKeyword) {
    }

    /** LSB-first bounded bit reader used by every VP8L image stream. */
    private static final class Vp8lBitReader {
        private final byte[] data;
        private final int start;
        private final int end;
        private long bitPosition;

        /** Creates a reader over a bounded chunk payload range. */
        private Vp8lBitReader(byte[] data, int start, int length) {
            if (length <= 0 || start < 0 || (long) start + length > data.length) {
                throw JaException.invalidAttachment("WebP VP8L bitstream is truncated");
            }
            this.data = data;
            this.start = start;
            this.end = start + length;
        }

        /** Reads up to 24 LSB-first bits or rejects a truncated bitstream. */
        private int readBits(int count) {
            if (count < 0 || count > 24) {
                throw new IllegalArgumentException("VP8L bit count is outside the supported range");
            }
            if (count > remainingBits()) {
                throw JaException.invalidAttachment("WebP VP8L bitstream is truncated");
            }
            int value = 0;
            int produced = 0;
            while (produced < count) {
                int byteIndex = start + (int) (bitPosition >>> 3);
                int bitOffset = (int) (bitPosition & 7L);
                int take = Math.min(count - produced, 8 - bitOffset);
                int bits = (data[byteIndex] & 0xFF) >>> bitOffset;
                if (take < 8) {
                    bits &= (1 << take) - 1;
                }
                value |= bits << produced;
                bitPosition += take;
                produced += take;
            }
            return value;
        }

        /** Returns how many unread bits remain in the bounded chunk payload. */
        private long remainingBits() {
            return (long) (end - start) * 8L - bitPosition;
        }
    }

    /**
     * Bounded VP8L image-stream decoder used only for validation, never for rendering.
     *
     * <p>It mirrors the WebP lossless bitstream grammar closely enough to prove that transforms,
     * prefix codes, color cache entries, literals, and LZ77 copies are complete and consistent.
     * Pixel storage is capped to the maximum representable backward distance unless the caller
     * needs the full image (only meta-Huffman group selection does), so validation cannot be
     * turned into an unbounded allocation attack.
     */
    private static final class Vp8lDecoder {
        private static final int GREEN_LITERALS = 256;
        private static final int LENGTH_CODES = 24;
        private static final int GREEN_BASE_ALPHABET = GREEN_LITERALS + LENGTH_CODES;
        private static final int DISTANCE_CODES = 40;
        private static final int CODE_LENGTH_CODES = 19;
        private static final int MAX_CACHE_BITS = 11;
        private static final int MAX_HUFFMAN_GROUPS = 1 << 16;
        private static final int DEFAULT_CODE_LENGTH = 8;
        private static final int MAX_BACKWARD_DISTANCE = 1 << 20;
        private static final int[] CODE_LENGTH_ORDER = {
            17, 18, 0, 1, 2, 3, 4, 5, 16, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15
        };

        private final Vp8lBitReader reader;

        /** Creates a decoder over one bounded VP8L chunk payload. */
        private Vp8lDecoder(Vp8lBitReader reader) {
            this.reader = reader;
        }

        /**
         * Decodes one VP8L image stream and optionally returns its packed ARGB pixels.
         *
         * <p>Only level-zero streams read transform and meta-Huffman headers, matching the format
         * recursion rule: transform, palette, and meta-Huffman sub-images are single-group image
         * streams while still carrying their own color-cache flag and five prefix-code trees.
         */
        private int[] decodeImageStream(
                int xsize, int ysize, boolean level0, boolean collectPixels) {
            int width = xsize;
            int height = ysize;
            if (level0) {
                int seenTransforms = 0;
                while (reader.readBits(1) == 1) {
                    int type = reader.readBits(2);
                    int mask = 1 << type;
                    if ((seenTransforms & mask) != 0) {
                        throw JaException.invalidAttachment(
                                "WebP VP8L transform is duplicated");
                    }
                    seenTransforms |= mask;
                    switch (type) {
                        case 0, 1 -> {
                            int bits = reader.readBits(3) + 2;
                            decodeImageStream(
                                    subSampleSize(width, bits),
                                    subSampleSize(height, bits),
                                    false,
                                    false);
                        }
                        case 2 -> {
                            // Subtract-green carries no payload of its own.
                        }
                        case 3 -> {
                            int numColors = reader.readBits(8) + 1;
                            int bits = colorIndexingBits(numColors);
                            width = subSampleSize(width, bits);
                            decodeImageStream(numColors, 1, false, false);
                        }
                        default -> throw JaException.invalidAttachment(
                                "WebP VP8L transform type is invalid");
                    }
                }
            }

            int colorCacheBits = 0;
            if (reader.readBits(1) == 1) {
                colorCacheBits = reader.readBits(4);
                if (colorCacheBits < 1 || colorCacheBits > MAX_CACHE_BITS) {
                    throw JaException.invalidAttachment("WebP VP8L color cache size is invalid");
                }
            }

            int numGroups = 1;
            int metaXSize = 0;
            int metaPrecision = 0;
            int[] metaPixels = null;
            if (level0 && reader.readBits(1) == 1) {
                metaPrecision = reader.readBits(3) + 2;
                metaXSize = subSampleSize(width, metaPrecision);
                int metaYSize = subSampleSize(height, metaPrecision);
                metaPixels = decodeImageStream(metaXSize, metaYSize, false, true);
                int maxGroup = -1;
                for (int index = 0; index < metaPixels.length; index++) {
                    int group = (metaPixels[index] >>> 8) & 0xFFFF;
                    metaPixels[index] = group;
                    if (group > maxGroup) {
                        maxGroup = group;
                    }
                }
                numGroups = maxGroup + 1;
                if (numGroups <= 0 || numGroups > MAX_HUFFMAN_GROUPS) {
                    throw JaException.invalidAttachment(
                            "WebP VP8L Huffman group count is invalid");
                }
            }

            int colorCacheSize = colorCacheBits == 0 ? 0 : 1 << colorCacheBits;
            Vp8lHuffmanTree[] trees = new Vp8lHuffmanTree[numGroups * 5];
            for (int group = 0; group < numGroups; group++) {
                int base = group * 5;
                trees[base] = readHuffmanCode(GREEN_BASE_ALPHABET + colorCacheSize);
                trees[base + 1] = readHuffmanCode(GREEN_LITERALS);
                trees[base + 2] = readHuffmanCode(GREEN_LITERALS);
                trees[base + 3] = readHuffmanCode(GREEN_LITERALS);
                trees[base + 4] = readHuffmanCode(DISTANCE_CODES);
            }

            int totalPixels = width * height;
            int[] pixels = collectPixels ? new int[totalPixels] : null;
            int ringCapacity = Math.min(totalPixels, MAX_BACKWARD_DISTANCE);
            int ringSize = 1;
            while (ringSize < ringCapacity) {
                ringSize <<= 1;
            }
            int[] ring = new int[ringSize];
            int ringMask = ringSize - 1;
            int[] colorCache = colorCacheBits == 0 ? null : new int[1 << colorCacheBits];
            int position = 0;
            while (position < totalPixels) {
                int base = 0;
                if (metaPixels != null) {
                    int x = position % width;
                    int y = position / width;
                    int groupX = x >> metaPrecision;
                    int groupY = y >> metaPrecision;
                    int group = metaPixels[groupY * metaXSize + groupX];
                    if (group < 0 || group >= numGroups) {
                        throw JaException.invalidAttachment(
                                "WebP VP8L Huffman group reference is invalid");
                    }
                    base = group * 5;
                }
                int green = trees[base].readSymbol(reader);
                if (green < GREEN_LITERALS) {
                    int red = trees[base + 1].readSymbol(reader);
                    int blue = trees[base + 2].readSymbol(reader);
                    int alpha = trees[base + 3].readSymbol(reader);
                    int pixel = (alpha << 24) | (red << 16) | (green << 8) | blue;
                    position = emitPixel(
                            pixel, position, totalPixels, ring, ringMask,
                            colorCache, colorCacheBits, pixels);
                } else if (green < GREEN_BASE_ALPHABET) {
                    int length = readPrefixValue(green - GREEN_LITERALS);
                    int distanceSymbol = trees[base + 4].readSymbol(reader);
                    int distance = readPrefixValue(distanceSymbol);
                    if (distance <= 0 || distance > position) {
                        throw JaException.invalidAttachment(
                                "WebP VP8L backward distance is invalid");
                    }
                    if ((long) position + length > totalPixels) {
                        throw JaException.invalidAttachment(
                                "WebP VP8L pixel stream exceeds the image dimensions");
                    }
                    for (int copied = 0; copied < length; copied++) {
                        int pixel = ring[(position - distance) & ringMask];
                        position = emitPixel(
                                pixel, position, totalPixels, ring, ringMask,
                                colorCache, colorCacheBits, pixels);
                    }
                } else {
                    int cacheIndex = green - GREEN_BASE_ALPHABET;
                    if (colorCache == null || cacheIndex >= colorCache.length) {
                        throw JaException.invalidAttachment(
                                "WebP VP8L color cache reference is invalid");
                    }
                    position = emitPixel(
                            colorCache[cacheIndex], position, totalPixels, ring, ringMask,
                            colorCache, colorCacheBits, pixels);
                }
            }
            return pixels;
        }

        /** Reads one of the five prefix-code trees for the next Huffman group. */
        private Vp8lHuffmanTree readHuffmanCode(int alphabetSize) {
            int[] codeLengths = new int[alphabetSize];
            if (reader.readBits(1) == 1) {
                int numSymbols = reader.readBits(1) + 1;
                int firstSymbolLengthCode = reader.readBits(1);
                int first = reader.readBits(firstSymbolLengthCode == 0 ? 1 : 8);
                if (first >= alphabetSize) {
                    throw JaException.invalidAttachment(
                            "WebP VP8L simple Huffman symbol is out of range");
                }
                codeLengths[first] = 1;
                if (numSymbols == 2) {
                    int second = reader.readBits(8);
                    if (second >= alphabetSize || second == first) {
                        throw JaException.invalidAttachment(
                                "WebP VP8L simple Huffman symbol is invalid");
                    }
                    codeLengths[second] = 1;
                }
            } else {
                int[] codeLengthCodeLengths = new int[CODE_LENGTH_CODES];
                int numCodes = reader.readBits(4) + 4;
                for (int index = 0; index < numCodes; index++) {
                    codeLengthCodeLengths[CODE_LENGTH_ORDER[index]] = reader.readBits(3);
                }
                Vp8lHuffmanTree codeLengthTree =
                        Vp8lHuffmanTree.build(codeLengthCodeLengths, CODE_LENGTH_CODES);
                int maxSymbol = alphabetSize;
                if (reader.readBits(1) == 1) {
                    int lengthNBits = 2 + 2 * reader.readBits(3);
                    maxSymbol = 2 + reader.readBits(lengthNBits);
                    if (maxSymbol > alphabetSize) {
                        throw JaException.invalidAttachment(
                                "WebP VP8L code-length limit is invalid");
                    }
                }
                int previousLength = DEFAULT_CODE_LENGTH;
                int symbol = 0;
                while (symbol < alphabetSize && maxSymbol-- > 0) {
                    int codeLength = codeLengthTree.readSymbol(reader);
                    if (codeLength < 16) {
                        codeLengths[symbol++] = codeLength;
                        if (codeLength != 0) {
                            previousLength = codeLength;
                        }
                    } else {
                        int repeat;
                        int value;
                        if (codeLength == 16) {
                            repeat = 3 + reader.readBits(2);
                            value = previousLength;
                        } else if (codeLength == 17) {
                            repeat = 3 + reader.readBits(3);
                            value = 0;
                        } else if (codeLength == 18) {
                            repeat = 11 + reader.readBits(7);
                            value = 0;
                        } else {
                            throw JaException.invalidAttachment(
                                    "WebP VP8L code-length repeat symbol is invalid");
                        }
                        if (repeat > alphabetSize - symbol) {
                            throw JaException.invalidAttachment(
                                    "WebP VP8L code-length repeat exceeds the alphabet");
                        }
                        Arrays.fill(codeLengths, symbol, symbol + repeat, value);
                        symbol += repeat;
                    }
                }
            }
            return Vp8lHuffmanTree.build(codeLengths, alphabetSize);
        }

        /** Decodes a VP8L length/distance prefix value with its bounded extra bits. */
        private int readPrefixValue(int code) {
            if (code < 4) {
                return code + 1;
            }
            int extraBits = (code - 2) >> 1;
            int offset = (2 + (code & 1)) << extraBits;
            return offset + reader.readBits(extraBits) + 1;
        }

        /** Stores one emitted pixel and returns the next stream position. */
        private static int emitPixel(
                int pixel,
                int position,
                int totalPixels,
                int[] ring,
                int ringMask,
                int[] colorCache,
                int colorCacheBits,
                int[] pixels) {
            if (position >= totalPixels) {
                throw JaException.invalidAttachment(
                        "WebP VP8L pixel stream exceeds the image dimensions");
            }
            ring[position & ringMask] = pixel;
            if (pixels != null) {
                pixels[position] = pixel;
            }
            if (colorCache != null) {
                int hash = (0x1E35A7BD * pixel) >>> (32 - colorCacheBits);
                colorCache[hash] = pixel;
            }
            return position + 1;
        }

        /** Returns the ceil-division subsampling used by VP8L transform and meta-image sizes. */
        private static int subSampleSize(int size, int bits) {
            return (size + (1 << bits) - 1) >> bits;
        }

        /** Returns the VP8L color-indexing subsampling bits for a palette size. */
        private static int colorIndexingBits(int numColors) {
            if (numColors > 16) {
                return 0;
            }
            if (numColors > 4) {
                return 1;
            }
            if (numColors > 2) {
                return 2;
            }
            if (numColors > 1) {
                return 3;
            }
            return 4;
        }
    }

    /** Canonical VP8L prefix-code tree with bounded depth and explicit invalid branches. */
    private static final class Vp8lHuffmanTree {
        private static final int MAX_CODE_LENGTH = 15;
        private int[] zero = new int[16];
        private int[] one = new int[16];
        private int[] symbols = new int[16];
        private int nodeCount = 1;

        /** Creates an empty tree whose root is internal. */
        private Vp8lHuffmanTree() {
            Arrays.fill(zero, -1);
            Arrays.fill(one, -1);
            Arrays.fill(symbols, -1);
        }

        /**
         * Builds a canonical tree from code lengths.
         *
         * <p>Kraft oversubscription and duplicate/leaf collisions are rejected up front. Incomplete
         * trees are allowed by the format, but any bit path that reaches an absent branch fails
         * during symbol decoding, so forged sparse codes cannot silently produce pixels.
         */
        private static Vp8lHuffmanTree build(int[] codeLengths, int alphabetSize) {
            int[] counts = new int[MAX_CODE_LENGTH + 1];
            int totalSymbols = 0;
            for (int symbol = 0; symbol < alphabetSize; symbol++) {
                int length = codeLengths[symbol];
                if (length < 0 || length > MAX_CODE_LENGTH) {
                    throw JaException.invalidAttachment(
                            "WebP VP8L Huffman code length is invalid");
                }
                if (length > 0) {
                    counts[length]++;
                    totalSymbols++;
                }
            }
            if (totalSymbols == 0) {
                throw JaException.invalidAttachment(
                        "WebP VP8L Huffman tree has no symbols");
            }
            if (totalSymbols == 1) {
                // VP8L gives a lone symbol an implicit zero-bit code; consuming a bit here would
                // desynchronize every following tree and pixel in otherwise valid streams.
                Vp8lHuffmanTree tree = new Vp8lHuffmanTree();
                for (int symbol = 0; symbol < alphabetSize; symbol++) {
                    if (codeLengths[symbol] > 0) {
                        tree.symbols[0] = symbol;
                        break;
                    }
                }
                return tree;
            }
            long kraftSpace = 0;
            for (int length = 1; length <= MAX_CODE_LENGTH; length++) {
                kraftSpace += (long) counts[length] << (MAX_CODE_LENGTH - length);
            }
            if (kraftSpace > (1L << MAX_CODE_LENGTH)) {
                throw JaException.invalidAttachment(
                        "WebP VP8L Huffman tree is oversubscribed");
            }
            int[] nextCode = new int[MAX_CODE_LENGTH + 1];
            int code = 0;
            for (int length = 1; length <= MAX_CODE_LENGTH; length++) {
                code = (code + counts[length - 1]) << 1;
                nextCode[length] = code;
            }
            Vp8lHuffmanTree tree = new Vp8lHuffmanTree();
            for (int symbol = 0; symbol < alphabetSize; symbol++) {
                int length = codeLengths[symbol];
                if (length == 0) {
                    continue;
                }
                int canonicalCode = nextCode[length]++;
                int node = 0;
                for (int depth = 0; depth < length; depth++) {
                    if (tree.symbols[node] >= 0) {
                        throw JaException.invalidAttachment(
                                "WebP VP8L Huffman tree has a prefix collision");
                    }
                    int bit = (canonicalCode >>> (length - 1 - depth)) & 1;
                    int next = bit == 0 ? tree.zero[node] : tree.one[node];
                    if (next < 0) {
                        next = tree.newNode();
                        if (bit == 0) {
                            tree.zero[node] = next;
                        } else {
                            tree.one[node] = next;
                        }
                    }
                    node = next;
                }
                if (tree.symbols[node] >= 0
                        || tree.zero[node] >= 0
                        || tree.one[node] >= 0) {
                    throw JaException.invalidAttachment(
                            "WebP VP8L Huffman tree has a duplicate code");
                }
                tree.symbols[node] = symbol;
            }
            return tree;
        }

        /** Decodes one symbol by walking at most 15 canonical-code bits. */
        private int readSymbol(Vp8lBitReader reader) {
            int node = 0;
            while (true) {
                if (symbols[node] >= 0) {
                    return symbols[node];
                }
                int bit = reader.readBits(1);
                int next = bit == 0 ? zero[node] : one[node];
                if (next < 0) {
                    throw JaException.invalidAttachment(
                            "WebP VP8L Huffman code is invalid");
                }
                node = next;
            }
        }

        /** Allocates one trie node, growing the bounded arrays geometrically. */
        private int newNode() {
            if (nodeCount == zero.length) {
                int newCapacity = zero.length * 2;
                int oldCapacity = zero.length;
                zero = Arrays.copyOf(zero, newCapacity);
                one = Arrays.copyOf(one, newCapacity);
                symbols = Arrays.copyOf(symbols, newCapacity);
                Arrays.fill(zero, oldCapacity, newCapacity, -1);
                Arrays.fill(one, oldCapacity, newCapacity, -1);
                Arrays.fill(symbols, oldCapacity, newCapacity, -1);
            }
            return nodeCount++;
        }
    }

    /** Bounded half-open byte range of a PDF dictionary or array. */
    private record PdfRange(int start, int end) {
    }

    /** Bounded half-open byte range of a PDF dictionary. */
    private record PdfDictionary(int start, int end) {
    }

    /** Parsed indirect PDF object reference. */
    private record PdfRef(long number, long generation) {
    }

    /** Parsed indirect PDF object reference and its exclusive end offset. */
    private record PdfRefToken(PdfRef reference, int end) {
    }
}
