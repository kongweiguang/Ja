/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.session;

import java.util.Arrays;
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
    /** Defensively clones the binary payload at construction time. */
    public StoredAttachment {
        reference = Objects.requireNonNull(reference, "reference");
        content = Objects.requireNonNull(content, "content").clone();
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
