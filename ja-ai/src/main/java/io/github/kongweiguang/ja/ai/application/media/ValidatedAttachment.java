/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.application.media;

import io.github.kongweiguang.ja.ai.domain.model.AttachmentContent;
import java.util.Objects;

/**
 * Immutable result of validating one attachment in a single decode pass.
 *
 * <p>The raw decoded bytes and their lowercase SHA-256 hex digest are produced together by
 * {@link AttachmentPolicy#validateAndDecode} so callers such as session persistence can reuse the
 * exact bytes that were already inspected without decoding base64 a second time or retaining a
 * long-lived byte cache. Both the constructor and array accessor copy the byte array to keep the
 * record deeply immutable.
 *
 * @author kongweiguang
 */
public record ValidatedAttachment(
        AttachmentContent content,
        byte[] decodedBytes,
        String sha256Hex) {
    /** Validates and defensively copies the decoded body and digest. */
    public ValidatedAttachment {
        Objects.requireNonNull(content, "content");
        Objects.requireNonNull(decodedBytes, "decodedBytes");
        if (decodedBytes.length == 0) {
            throw new IllegalArgumentException("decodedBytes must not be empty");
        }
        if (sha256Hex == null || !isLowercaseSha256Hex(sha256Hex)) {
            throw new IllegalArgumentException(
                    "sha256Hex must be a lowercase 64-character SHA-256 hex digest");
        }
        decodedBytes = decodedBytes.clone();
    }

    /** Returns a defensive copy of the validated decoded bytes. */
    @Override
    public byte[] decodedBytes() {
        return decodedBytes.clone();
    }

    /** Returns whether the digest is exactly 64 lowercase hexadecimal characters. */
    private static boolean isLowercaseSha256Hex(String value) {
        if (value.length() != 64) {
            return false;
        }
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            boolean digit = character >= '0' && character <= '9';
            boolean lowerHex = character >= 'a' && character <= 'f';
            if (!digit && !lowerHex) {
                return false;
            }
        }
        return true;
    }
}
