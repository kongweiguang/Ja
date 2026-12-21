/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.model;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import java.util.Locale;
import java.util.Set;

/**
 * Inline PDF or text-document attachment with a normalized MIME type and safe display file name.
 *
 * <p>Only MIME types with an explicit Phase 8 mapping are accepted at construction so unsupported
 * formats fail before any provider request is built. The base64 payload is never included in
 * {@link #toString()} to keep logs and public diagnostics free of attachment bodies.
 *
 * @author kongweiguang
 * @param base64Data base64 payload without a data-URL prefix
 * @param mimeType normalized lowercase MIME type
 * @param fileName safe file name without path separators or control characters
 */
public record DocumentContent(String base64Data, String mimeType, String fileName)
        implements AttachmentContent {
    private static final Set<String> SUPPORTED_MIME_TYPES = Set.of(
            "application/pdf",
            "text/plain",
            "text/markdown",
            "text/csv",
            "application/json");

    /** Validates and normalizes the MIME type while rejecting unsafe file names eagerly. */
    public DocumentContent {
        if (base64Data == null || base64Data.isBlank()) {
            throw JaException.invalidAttachment("attachment base64Data must not be blank");
        }
        if (mimeType == null || mimeType.isBlank()) {
            throw JaException.invalidAttachment("attachment mimeType must not be blank");
        }
        mimeType = mimeType.strip().toLowerCase(Locale.ROOT);
        if (!SUPPORTED_MIME_TYPES.contains(mimeType)) {
            throw JaException.invalidAttachment("Unsupported document MIME type: " + mimeType);
        }
        validateFileName(fileName);
    }

    /** Maps the accepted document MIME types to PDF or TEXT_DOCUMENT capability categories. */
    @Override
    public MediaModality modality() {
        if ("application/pdf".equals(mimeType)) {
            return MediaModality.PDF;
        }
        return switch (mimeType) {
            case "text/plain", "text/markdown", "text/csv", "application/json" ->
                    MediaModality.TEXT_DOCUMENT;
            default -> throw JaException.invalidAttachment(
                    "Unsupported document MIME type: " + mimeType);
        };
    }

    /** Redacts the base64 payload while retaining the safe file name and MIME type for diagnostics. */
    @Override
    public String toString() {
        return "DocumentContent[base64Data=<redacted>, mimeType=" + mimeType
                + ", fileName=" + fileName + "]";
    }

    /**
     * Rejects blank names, path traversal separators, and control characters so attachment names
     * cannot be reinterpreted as filesystem paths or corrupt logs.
     */
    private static void validateFileName(String fileName) {
        if (fileName == null || fileName.isBlank()) {
            throw JaException.invalidAttachment("attachment fileName must not be blank");
        }
        if (".".equals(fileName) || "..".equals(fileName)) {
            throw JaException.invalidAttachment("attachment fileName must be a file name");
        }
        for (int index = 0; index < fileName.length(); index++) {
            char character = fileName.charAt(index);
            if (character == '/' || character == '\\' || Character.isISOControl(character)) {
                throw JaException.invalidAttachment(
                        "attachment fileName must not contain path separators or control characters");
            }
        }
    }
}
