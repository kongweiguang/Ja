/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.mcp.domain;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import java.util.Objects;

/**
 * Immutable model-facing description of a tool advertised by an MCP server.
 *
 * @author kongweiguang
 * @param name remote MCP tool name, retained unchanged for tools/call
 * @param description model-facing description; an omitted server description becomes empty text
 * @param inputSchema JSON Schema accepted by the remote tool
 */
public record McpToolDescriptor(String name, String description, JsonObject inputSchema) {
    /** Rejects incomplete descriptors before they enter the agent tool catalog. */
    public McpToolDescriptor {
        Objects.requireNonNull(name, "name");
        if (name.isBlank()) {
            throw JaException.invalidArgument("MCP tool name cannot be blank");
        }
        description = description == null ? "" : description;
        Objects.requireNonNull(inputSchema, "inputSchema");
    }
}
