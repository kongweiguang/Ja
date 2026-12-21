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
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;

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
    private static final byte[] PDF_TYPE_TOKEN = "/Type".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] PDF_PAGE_TOKEN = "/Page".getBytes(StandardCharsets.US_ASCII);

    private static final int MAX_IMAGE_DIMENSION = 16_384;
    private static final long MAX_IMAGE_PIXELS = 64_000_000L;
    private static final int MAX_PDF_PAGES = 500;
    private static final int PDF_TRAILER_WINDOW = 1024;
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

    /** Validates PNG signature, IHDR chunk identity, and safe decoded pixel dimensions. */
    private static void validatePng(byte[] data) {
        if (data.length < 29 || !matches(data, 0, PNG_SIGNATURE)) {
            throw JaException.invalidAttachment("Attachment is not a valid PNG image");
        }
        long chunkLength = readUInt32BE(data, 8);
        if (chunkLength != 13 || !matchesAscii(data, 12, "IHDR")) {
            throw JaException.invalidAttachment("PNG image is missing a valid IHDR chunk");
        }
        long width = readUInt32BE(data, 16);
        long height = readUInt32BE(data, 20);
        validateDimensions("PNG", width, height);
    }

    /**
     * Walks JPEG marker segments with strict bounds checks and extracts frame dimensions from SOF.
     *
     * <p>The scan stops cleanly at EOI or after a complete SOS entropy section. A minimal synthetic
     * SOI + SOF frame that ends exactly at a segment boundary is accepted, while any truncated
     * length field or missing EOI after scan data is rejected.
     */
    private static void validateJpeg(byte[] data) {
        if (data.length < 4
                || (data[0] & 0xFF) != 0xFF
                || (data[1] & 0xFF) != 0xD8) {
            throw JaException.invalidAttachment("Attachment is not a valid JPEG image");
        }
        int position = 2;
        boolean foundFrame = false;
        int segmentsAfterFrame = 0;
        while (true) {
            if (position == data.length) {
                if (foundFrame && segmentsAfterFrame == 0) {
                    return;
                }
                throw JaException.invalidAttachment("JPEG image is truncated");
            }
            boolean frameWasFoundBefore = foundFrame;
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
                if (!foundFrame) {
                    throw JaException.invalidAttachment(
                            "JPEG image is missing a supported frame header");
                }
                return;
            }
            if (marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)) {
                continue;
            }
            if (marker == 0xD8 || marker == 0x00) {
                throw JaException.invalidAttachment("JPEG marker stream is malformed");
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
                if (segmentLength < 8) {
                    throw JaException.invalidAttachment("JPEG frame header is truncated");
                }
                int height = ((data[position + 3] & 0xFF) << 8)
                        | (data[position + 4] & 0xFF);
                int width = ((data[position + 5] & 0xFF) << 8)
                        | (data[position + 6] & 0xFF);
                validateDimensions("JPEG", width, height);
                foundFrame = true;
            }
            if (marker == 0xDA) {
                if (!foundFrame) {
                    throw JaException.invalidAttachment(
                            "JPEG image is missing a supported frame header");
                }
                if (!containsJpegEoi(data, position + segmentLength)) {
                    throw JaException.invalidAttachment("JPEG image is truncated");
                }
                return;
            }
            position += segmentLength;
            if (frameWasFoundBefore) {
                segmentsAfterFrame++;
            }
        }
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

    /** Validates the GIF header and logical screen dimensions. */
    private static void validateGif(byte[] data) {
        if (data.length < 10
                || (!matchesAscii(data, 0, "GIF87a") && !matchesAscii(data, 0, "GIF89a"))) {
            throw JaException.invalidAttachment("Attachment is not a valid GIF image");
        }
        long width = readUInt16LE(data, 6);
        long height = readUInt16LE(data, 8);
        validateDimensions("GIF", width, height);
    }

    /** Validates the RIFF/WEBP container and extracts dimensions from VP8, VP8L, or VP8X. */
    private static void validateWebp(byte[] data) {
        if (data.length < 20
                || !matchesAscii(data, 0, "RIFF")
                || !matchesAscii(data, 8, "WEBP")) {
            throw JaException.invalidAttachment("Attachment is not a valid WebP image");
        }
        long riffSize = readUInt32LE(data, 4);
        long expectedLength = riffSize + 8;
        if (riffSize < 4 || expectedLength != data.length) {
            throw JaException.invalidAttachment("WebP container size is invalid or truncated");
        }
        long chunkSize = readUInt32LE(data, 16);
        if (20L + chunkSize > data.length) {
            throw JaException.invalidAttachment("WebP chunk is truncated");
        }
        if (matchesAscii(data, 12, "VP8 ")) {
            validateWebpLossy(data, chunkSize);
        } else if (matchesAscii(data, 12, "VP8L")) {
            validateWebpLossless(data, chunkSize);
        } else if (matchesAscii(data, 12, "VP8X")) {
            validateWebpExtended(data, chunkSize);
        } else {
            throw JaException.invalidAttachment(
                    "WebP image is missing a supported chunk header");
        }
    }

    /** Extracts dimensions from a lossy VP8 key frame header. */
    private static void validateWebpLossy(byte[] data, long chunkSize) {
        if (chunkSize < 10 || data.length < 30) {
            throw JaException.invalidAttachment("WebP VP8 chunk is truncated");
        }
        if ((data[23] & 0xFF) != 0x9D
                || (data[24] & 0xFF) != 0x01
                || (data[25] & 0xFF) != 0x2A) {
            throw JaException.invalidAttachment("WebP VP8 frame header is invalid");
        }
        long width = readUInt16LE(data, 26) & 0x3FFFL;
        long height = readUInt16LE(data, 28) & 0x3FFFL;
        validateDimensions("WebP", width, height);
    }

    /** Extracts dimensions and version from a lossless VP8L header. */
    private static void validateWebpLossless(byte[] data, long chunkSize) {
        if (chunkSize < 5 || data.length < 25) {
            throw JaException.invalidAttachment("WebP VP8L chunk is truncated");
        }
        if ((data[20] & 0xFF) != 0x2F) {
            throw JaException.invalidAttachment("WebP VP8L signature is invalid");
        }
        long bits = (data[21] & 0xFFL)
                | ((data[22] & 0xFFL) << 8)
                | ((data[23] & 0xFFL) << 16)
                | ((data[24] & 0xFFL) << 24);
        long version = (bits >>> 29) & 0x7L;
        if (version != 0) {
            throw JaException.invalidAttachment("WebP VP8L version is invalid");
        }
        long width = (bits & 0x3FFFL) + 1;
        long height = ((bits >>> 14) & 0x3FFFL) + 1;
        validateDimensions("WebP", width, height);
    }

    /** Extracts canvas dimensions from a VP8X extended header. */
    private static void validateWebpExtended(byte[] data, long chunkSize) {
        if (chunkSize < 10 || data.length < 30) {
            throw JaException.invalidAttachment("WebP VP8X chunk is truncated");
        }
        long width = readUInt24LE(data, 24) + 1;
        long height = readUInt24LE(data, 27) + 1;
        validateDimensions("WebP", width, height);
    }

    /**
     * Validates PDF header, trailer markers, encryption policy, and page count with pure byte scans.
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
        if (!containsAscii(data, 0, data.length, PDF_STARTXREF)) {
            throw JaException.invalidAttachment("PDF document is missing startxref");
        }
        if (!hasPdfEofTrailer(data)) {
            throw JaException.invalidAttachment("PDF document is missing %%EOF trailer");
        }
        int pages = countPdfPages(data);
        if (pages > MAX_PDF_PAGES) {
            throw JaException.attachmentTooLarge(
                    "PDF document exceeds the maximum supported page count of "
                            + MAX_PDF_PAGES);
        }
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

    /** Checks that the %%EOF trailer appears inside the trailing trailer window. */
    private static boolean hasPdfEofTrailer(byte[] data) {
        int start = Math.max(0, data.length - PDF_TRAILER_WINDOW);
        return containsAscii(data, start, data.length, PDF_EOF);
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

    /** Counts /Type /Page dictionary tokens while excluding the /Pages container token. */
    private static int countPdfPages(byte[] data) {
        int count = 0;
        int index = 0;
        while (index < data.length) {
            int typePosition = indexOfAscii(data, index, PDF_TYPE_TOKEN);
            if (typePosition < 0) {
                break;
            }
            int afterType = typePosition + PDF_TYPE_TOKEN.length;
            if (afterType < data.length && isPdfRegular(data[afterType])) {
                index = afterType;
                continue;
            }
            int cursor = skipPdfWhitespaceAndComments(data, afterType);
            if (cursor < data.length && matches(data, cursor, PDF_PAGE_TOKEN)) {
                int afterPage = cursor + PDF_PAGE_TOKEN.length;
                if (afterPage >= data.length || !isPdfRegular(data[afterPage])) {
                    count++;
                    if (count > MAX_PDF_PAGES) {
                        return count;
                    }
                }
            }
            index = afterType;
        }
        return count;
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

    /** Searches for an ASCII token within the half-open byte range. */
    private static boolean containsAscii(byte[] data, int fromInclusive, int toExclusive, byte[] token) {
        if (token.length == 0) {
            return true;
        }
        int limit = Math.min(toExclusive, data.length) - token.length;
        for (int index = Math.max(0, fromInclusive); index <= limit; index++) {
            if (matches(data, index, token)) {
                return true;
            }
        }
        return false;
    }

    /** Returns the first offset of an ASCII token at or after the given start offset. */
    private static int indexOfAscii(byte[] data, int start, byte[] token) {
        int limit = data.length - token.length;
        for (int index = Math.max(0, start); index <= limit; index++) {
            if (matches(data, index, token)) {
                return index;
            }
        }
        return -1;
    }
}
