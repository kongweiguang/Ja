/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.session;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;

/**
 * Durable attachment payload with defensive binary copies and redacted diagnostics.
 *
 * <p>Both construction and access clone the byte array so callers cannot mutate stored content.
 * Equality and hashing use array value semantics while {@link #toString()} exposes only metadata.
 *
 * @author kongweiguang
 * @param reference durable attachment metadata
 * @param content raw binary payload
 */
public record StoredAttachment(AttachmentRef reference, byte[] content) {
    /**
     * Defensively clones the binary payload and verifies its declared length and SHA-256 digest so
     * a corrupted or forged attachment cannot enter any store or be materialized from disk.
     */
    public StoredAttachment {
        reference = Objects.requireNonNull(reference, "reference");
        byte[] copy = Objects.requireNonNull(content, "content").clone();
        if (copy.length != reference.sizeBytes()) {
            throw JaException.invalidAttachment(
                    "Attachment '" + reference.attachmentId() + "' declares "
                            + reference.sizeBytes() + " bytes but supplied " + copy.length);
        }
        String actualSha256 = sha256Hex(copy);
        if (!actualSha256.equalsIgnoreCase(reference.sha256())) {
            throw JaException.invalidAttachment(
                    "Attachment '" + reference.attachmentId()
                            + "' SHA-256 digest does not match its declared metadata");
        }
        content = copy;
    }

    /** Computes the lowercase hexadecimal SHA-256 digest of one binary payload. */
    private static String sha256Hex(byte[] payload) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is required by the Java platform", error);
        }
    }

    /** Returns a defensive copy of the binary payload. */
    @Override
    public byte[] content() {
        return content.clone();
    }

    /** Compares reference metadata and binary payload by value. */
    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof StoredAttachment that)) {
            return false;
        }
        return reference.equals(that.reference) && Arrays.equals(content, that.content);
    }

    /** Hashes reference metadata together with the binary payload value. */
    @Override
    public int hashCode() {
        return 31 * reference.hashCode() + Arrays.hashCode(content);
    }

    /** Redacts binary content while retaining attachment metadata and byte length. */
    @Override
    public String toString() {
        return "StoredAttachment[reference=" + reference + ", contentLength=" + content.length + "]";
    }
}
