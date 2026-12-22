/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.workspace.file;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;

/**
 * Immutable binary or UTF-8 text payload transferred through {@code WorkspaceFiles}.
 *
 * <p>Both construction and {@link #content()} clone the backing array so callers cannot mutate an
 * instance after validation or share mutable byte buffers across workspace boundaries.
 *
 * @author kongweiguang
 * @param content raw payload bytes (defensively cloned on entry and exit)
 * @param mimeType media type hint; blanks default to {@link #DEFAULT_MIME_TYPE}
 */
public record FileContent(byte[] content, String mimeType) {
    public static final String DEFAULT_MIME_TYPE = "application/octet-stream";
    public static final String UTF8_TEXT_MIME_TYPE = "text/plain; charset=utf-8";

    /** Defensively clones payload bytes and normalizes missing media types. */
    public FileContent {
        Objects.requireNonNull(content, "content");
        content = content.clone();
        mimeType = mimeType == null || mimeType.isBlank() ? DEFAULT_MIME_TYPE : mimeType;
    }

    /** Creates UTF-8 text content with {@link #UTF8_TEXT_MIME_TYPE}. */
    public static FileContent ofUtf8(String text) {
        Objects.requireNonNull(text, "text");
        return new FileContent(text.getBytes(StandardCharsets.UTF_8), UTF8_TEXT_MIME_TYPE);
    }

    /** Creates binary content preserving the provided media type hint. */
    public static FileContent ofBytes(byte[] bytes, String mimeType) {
        return new FileContent(bytes, mimeType);
    }

    /** Returns a defensive copy of the underlying payload bytes. */
    @Override
    public byte[] content() {
        return content.clone();
    }

    /** Returns payload length in bytes without allocating a copy. */
    public int sizeBytes() {
        return content.length;
    }

    /** Decodes the payload bytes explicitly as UTF-8 text. */
    public String asUtf8String() {
        return new String(content, StandardCharsets.UTF_8);
    }

    /** Uses content-based equality rather than array reference identity. */
    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof FileContent that)) {
            return false;
        }
        return Arrays.equals(content, that.content) && mimeType.equals(that.mimeType);
    }

    /** Uses content-based hashing matching {@link #equals(Object)}. */
    @Override
    public int hashCode() {
        return 31 * Arrays.hashCode(content) + mimeType.hashCode();
    }

    /** Summarizes size and MIME type instead of dumping raw payload bytes into logs. */
    @Override
    public String toString() {
        return "FileContent[sizeBytes=" + content.length + ", mimeType=" + mimeType + "]";
    }
}
