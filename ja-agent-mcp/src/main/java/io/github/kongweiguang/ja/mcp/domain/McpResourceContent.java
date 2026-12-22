/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.mcp.domain;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import java.util.Objects;

/**
 * Immutable resource payload returned by an MCP {@code resources/read} call.
 *
 * @author kongweiguang
 * @param uri canonical URI of the read resource
 * @param mimeType optional MIME type reported by the server
 * @param text UTF-8 text payload when the resource is textual; {@code null} for binary-only entries
 * @param blobBase64 Base64-encoded binary payload when non-textual; {@code null} for text-only entries
 */
public record McpResourceContent(
        String uri,
        String mimeType,
        String text,
        String blobBase64) {
    /** Validates the URI and ensures at least one payload representation is present. */
    public McpResourceContent {
        Objects.requireNonNull(uri, "uri");
        if (uri.isBlank()) {
            throw JaException.invalidArgument("MCP resource uri cannot be blank");
        }
        mimeType = mimeType == null || mimeType.isBlank() ? null : mimeType;
        if (text == null && blobBase64 == null) {
            throw JaException.invalidArgument(
                    "MCP resource content must contain either text or blobBase64");
        }
    }

    /** Returns {@code true} when this entry carries text content. */
    public boolean isText() {
        return text != null;
    }

    /** Returns {@code true} when this entry carries Base64-encoded binary content. */
    public boolean isBinary() {
        return blobBase64 != null;
    }
}
