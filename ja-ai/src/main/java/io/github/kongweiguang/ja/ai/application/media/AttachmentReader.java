/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.application.media;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.model.AttachmentLimits;
import io.github.kongweiguang.ja.ai.domain.model.DocumentContent;
import io.github.kongweiguang.ja.ai.domain.model.ImageContent;
import io.github.kongweiguang.ja.ai.infrastructure.media.MediaFormatInspector;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Base64;
import java.util.Objects;

/**
 * Bounded attachment reader that validates real bytes before base64 encoding.
 *
 * <p>The reader never trusts a declared MIME type or file extension, never reads an unbounded stream
 * into memory, and never closes the caller-owned {@link InputStream}. Every stream read is capped at
 * {@code limits.maxFileBytes() + 1} bytes so an oversized or infinite stream fails immediately with
 * {@code ATTACHMENT_TOO_LARGE}.
 *
 * @author kongweiguang
 */
public final class AttachmentReader {
    private static final int READ_CHUNK_SIZE = 8_192;

    private final AttachmentLimits limits;

    /**
     * Creates a reader enforcing the supplied attachment limits.
     *
     * @param limits non-null attachment limits
     */
    public AttachmentReader(AttachmentLimits limits) {
        this.limits = Objects.requireNonNull(limits, "limits");
    }

    /** Creates a reader using the framework default attachment limits. */
    public static AttachmentReader withDefaults() {
        return new AttachmentReader(AttachmentLimits.defaults());
    }

    /**
     * Reads and validates one image stream without closing the caller-owned stream.
     *
     * @param source caller-owned image stream
     * @param declaredMimeType declared image MIME type, possibly with parameters
     * @return validated image content carrying strict base64 data
     */
    public ImageContent readImage(InputStream source, String declaredMimeType) {
        Objects.requireNonNull(source, "source");
        String mimeType = MediaFormatInspector.normalizeMimeType(declaredMimeType);
        if (!MediaFormatInspector.isImageMimeType(mimeType)) {
            throw JaException.unsupportedMedia(
                    "Attachment MIME type is not a supported image type: " + mimeType);
        }
        if (!limits.allowedMimeTypes().contains(mimeType)) {
            throw JaException.unsupportedMedia(
                    "Attachment MIME type is not allowed by policy: " + mimeType);
        }
        byte[] bytes = readBounded(source);
        MediaFormatInspector.validate(mimeType, bytes);
        return new ImageContent(Base64.getEncoder().encodeToString(bytes), mimeType);
    }

    /**
     * Reads and validates one document stream without closing the caller-owned stream.
     *
     * @param source caller-owned document stream
     * @param fileName safe single-segment display file name
     * @param declaredMimeType declared document MIME type, possibly with parameters
     * @return validated document content carrying strict base64 data
     */
    public DocumentContent readDocument(
            InputStream source, String fileName, String declaredMimeType) {
        Objects.requireNonNull(source, "source");
        MediaFormatInspector.validateFileName(fileName);
        String mimeType = MediaFormatInspector.normalizeMimeType(declaredMimeType);
        if (!MediaFormatInspector.isDocumentMimeType(mimeType)) {
            throw JaException.unsupportedMedia(
                    "Attachment MIME type is not a supported document type: " + mimeType);
        }
        if (!limits.allowedMimeTypes().contains(mimeType)) {
            throw JaException.unsupportedMedia(
                    "Attachment MIME type is not allowed by policy: " + mimeType);
        }
        byte[] bytes = readBounded(source);
        MediaFormatInspector.validate(mimeType, bytes);
        return new DocumentContent(
                Base64.getEncoder().encodeToString(bytes), mimeType, fileName);
    }

    /**
     * Reads a stream in bounded chunks, requesting at most the remaining budget plus one byte.
     *
     * <p>Requesting at most {@code maxFileBytes - total + 1} bytes guarantees that an oversized or
     * infinite stream is rejected without reading beyond {@code maxFileBytes + 1} bytes. The stream
     * is deliberately not closed.
     */
    private byte[] readBounded(InputStream source) {
        long maxBytes = limits.maxFileBytes();
        int initialCapacity = (int) Math.min(maxBytes, READ_CHUNK_SIZE);
        ByteArrayOutputStream output = new ByteArrayOutputStream(initialCapacity);
        byte[] buffer = new byte[READ_CHUNK_SIZE];
        long total = 0;
        try {
            while (true) {
                long remaining = maxBytes - total;
                int requestSize = remaining >= buffer.length
                        ? buffer.length
                        : (int) remaining + 1;
                int read = source.read(buffer, 0, requestSize);
                if (read == -1) {
                    break;
                }
                if (read == 0) {
                    int singleByte = source.read();
                    if (singleByte == -1) {
                        break;
                    }
                    total++;
                    if (total > maxBytes) {
                        throw JaException.attachmentTooLarge(
                                "Attachment exceeds the maximum allowed size of " + maxBytes
                                        + " bytes");
                    }
                    output.write(singleByte);
                    continue;
                }
                total += read;
                if (total > maxBytes) {
                    throw JaException.attachmentTooLarge(
                            "Attachment exceeds the maximum allowed size of " + maxBytes
                                    + " bytes");
                }
                output.write(buffer, 0, read);
            }
        } catch (IOException error) {
            throw JaException.invalidAttachment("Failed to read attachment stream");
        }
        if (total == 0) {
            throw JaException.invalidAttachment("Attachment must not be empty");
        }
        return output.toByteArray();
    }
}
