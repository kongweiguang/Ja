/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.mcp.domain;

import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.trace.TraceContext;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import java.util.Objects;

/**
 * Explicit per-request correlation context passed through MCP credential resolution, session
 * scoping, trace propagation, and transport execution without relying on thread-local state.
 *
 * @author kongweiguang
 * @param serverId stable configured MCP server identifier
 * @param sessionKey optional tenant/user/session identity; {@code null} denotes a system or
 *     background discovery call
 * @param traceContext optional captured W3C trace context; {@code null} denotes no caller trace
 */
public record McpRequestContext(
        String serverId,
        SessionKey sessionKey,
        TraceContext traceContext) {
    /** Rejects missing or blank server identifiers while leaving session and trace optional. */
    public McpRequestContext {
        Objects.requireNonNull(serverId, "serverId");
        if (serverId.isBlank()) {
            throw JaException.invalidArgument("MCP serverId cannot be blank");
        }
    }

    /** Creates a system-scoped request context carrying neither session nor trace metadata. */
    public static McpRequestContext of(String serverId) {
        return new McpRequestContext(serverId, null, null);
    }

    /** Creates a request context scoped to {@code sessionKey} without an explicit trace carrier. */
    public static McpRequestContext of(String serverId, SessionKey sessionKey) {
        return new McpRequestContext(serverId, sessionKey, null);
    }

    /** Returns the caller trace context, or {@link TraceContext#empty()} when absent. */
    public TraceContext effectiveTraceContext() {
        return traceContext == null ? TraceContext.empty() : traceContext;
    }
}
