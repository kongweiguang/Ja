/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.model;

import java.util.Objects;

/**
 * Base64 image payload and its MIME type, independent of any vendor image schema.
 *
 * <p>The record keeps the raw payload out of {@link #toString()} because diagnostic logs must never
 * expose attachment bodies.
 *
 * @author kongweiguang
 * @param base64Data base64 payload without a data-URL prefix
 * @param mimeType MIME type such as image/png
 */
public record ImageContent(String base64Data, String mimeType) implements AttachmentContent {
    /** Rejects incomplete image values at construction. */
    public ImageContent {
        Objects.requireNonNull(base64Data, "base64Data");
        Objects.requireNonNull(mimeType, "mimeType");
    }

    /** Images always negotiate through the IMAGE modality regardless of their concrete MIME type. */
    @Override
    public MediaModality modality() {
        return MediaModality.IMAGE;
    }

    /** Redacts the base64 payload so errors, logs, and SSE diagnostics cannot leak image bodies. */
    @Override
    public String toString() {
        return "ImageContent[base64Data=<redacted>, mimeType=" + mimeType + "]";
    }
}
