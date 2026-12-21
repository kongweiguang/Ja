/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.mcp.domain;

import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import io.github.kongweiguang.ja.ai.domain.model.ContentBlock;
import java.util.List;
import java.util.Objects;

/**
 * Immutable result of an MCP tools/call operation.
 *
 * @author kongweiguang
 * @param content model-compatible text and image content extracted from MCP content blocks
 * @param isError tool-level failure reported by the MCP server
 * @param rawPayload raw tools/call result object, retained for structured output and audit
 */
public record McpCallResult(List<ContentBlock> content, boolean isError, JsonValue rawPayload) {
    /** Takes a defensive content snapshot while allowing an absent raw payload for synthetic results. */
    public McpCallResult {
        Objects.requireNonNull(content, "content");
        content = List.copyOf(content);
    }
}
