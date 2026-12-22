/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.mcp.domain;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Versioned immutable snapshot of the tools discovered from one MCP server.
 *
 * <p>Published atomically so concurrent refreshes never expose partially replaced tool catalogs.
 *
 * @author kongweiguang
 * @param serverId stable configured MCP server identifier
 * @param version monotonically non-decreasing catalog version ({@code >= 0})
 * @param tools immutable list of discovered tool descriptors
 * @param refreshedAt UTC timestamp at which this snapshot was committed
 */
public record McpCatalogSnapshot(
        String serverId,
        long version,
        List<McpToolDescriptor> tools,
        Instant refreshedAt) {
    /** Validates invariants and copies the descriptor list defensively. */
    public McpCatalogSnapshot {
        Objects.requireNonNull(serverId, "serverId");
        if (serverId.isBlank()) {
            throw JaException.invalidArgument("MCP serverId cannot be blank");
        }
        if (version < 0L) {
            throw JaException.invalidArgument("MCP catalog version cannot be negative");
        }
        Objects.requireNonNull(tools, "tools");
        Objects.requireNonNull(refreshedAt, "refreshedAt");
        tools = List.copyOf(tools);
    }
}
