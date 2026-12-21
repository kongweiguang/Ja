/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.session;

import io.github.kongweiguang.ja.ai.domain.model.MediaModality;
import java.util.Objects;

/**
 * Durable metadata reference for one stored attachment, embedded in message history instead of
 * repeating large binary payloads in every log record.
 *
 * @author kongweiguang
 * @param attachmentId session-scoped attachment identity
 * @param modality input modality classification
 * @param mimeType normalized MIME type
 * @param fileName safe display file name, nullable when the modality has no meaningful name
 * @param sizeBytes non-negative decoded payload size in bytes
 * @param sha256 64-character hexadecimal SHA-256 digest of the decoded payload
 */
public record AttachmentRef(
        String attachmentId,
        MediaModality modality,
        String mimeType,
        String fileName,
        long sizeBytes,
        String sha256) {
    /** Validates identity, modality, MIME type, size, and digest format. */
    public AttachmentRef {
        attachmentId = requireText(attachmentId, "attachmentId");
        modality = Objects.requireNonNull(modality, "modality");
        mimeType = requireText(mimeType, "mimeType");
        if (fileName != null) {
            fileName = requireText(fileName, "fileName");
        }
        if (sizeBytes < 0) {
            throw new IllegalArgumentException("sizeBytes cannot be negative");
        }
        sha256 = requireSha256(sha256);
    }

    /** Rejects missing or blank text fields. */
    private static String requireText(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isBlank()) {
            throw new IllegalArgumentException(name + " cannot be blank");
        }
        return value;
    }

    /** Rejects digests which are not exactly 64 hexadecimal characters. */
    private static String requireSha256(String value) {
        Objects.requireNonNull(value, "sha256");
        if (value.length() != 64) {
            throw new IllegalArgumentException("sha256 must contain exactly 64 hexadecimal characters");
        }
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            boolean hex = (character >= '0' && character <= '9')
                    || (character >= 'a' && character <= 'f')
                    || (character >= 'A' && character <= 'F');
            if (!hex) {
                throw new IllegalArgumentException("sha256 must contain only hexadecimal characters");
            }
        }
        return value;
    }
}
