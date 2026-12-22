/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.mcp.domain;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import java.util.Objects;

/**
 * Immutable description of a resource advertised by an MCP server via {@code resources/list}.
 *
 * @author kongweiguang
 * @param uri canonical resource URI used for {@code resources/read}
 * @param name human-readable resource name; falls back to {@code uri} when omitted
 * @param description optional resource description; normalized to empty string when absent
 * @param mimeType optional MIME type declared by the server
 */
public record McpResourceDescriptor(
        String uri,
        String name,
        String description,
        String mimeType) {
    /** Validates the URI identity and normalizes optional descriptive fields. */
    public McpResourceDescriptor {
        Objects.requireNonNull(uri, "uri");
        if (uri.isBlank()) {
            throw JaException.invalidArgument("MCP resource uri cannot be blank");
        }
        name = name == null || name.isBlank() ? uri : name;
        description = description == null ? "" : description;
        mimeType = mimeType == null || mimeType.isBlank() ? null : mimeType;
    }
}
