/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.model;

import java.util.Objects;

/**
 * Base64 image payload and its MIME type, independent of any vendor image schema.
 *
 * @author kongweiguang
 * @param base64Data base64 payload without a data-URL prefix
 * @param mimeType MIME type such as image/png
 */
public record ImageContent(String base64Data, String mimeType) implements ContentBlock {
    /** Rejects incomplete image values at construction. */
    public ImageContent {
        Objects.requireNonNull(base64Data, "base64Data");
        Objects.requireNonNull(mimeType, "mimeType");
    }
}
