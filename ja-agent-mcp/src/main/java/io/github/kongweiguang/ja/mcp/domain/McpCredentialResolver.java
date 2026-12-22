/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.mcp.domain;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Functional strategy resolving dynamic outbound MCP headers (such as tenant-scoped bearer tokens
 * or short-lived API keys) for a given {@link McpRequestContext}.
 *
 * <p>Keeping credential lookup behind this port avoids embedding OAuth flows or secret stores
 * inside {@code ja-agent-mcp} while guaranteeing every request can resolve fresh tenant headers.
 *
 * @author kongweiguang
 */
@FunctionalInterface
public interface McpCredentialResolver {
    /**
     * Resolves outbound headers for {@code context}. Returned values override matching static
     * headers from {@link McpServerConfig#headers()} case-insensitively.
     *
     * @param context explicit server, session, and trace context for the outbound request
     * @return map of header names to values; empty when no dynamic credentials apply
     */
    Map<String, String> resolveHeaders(McpRequestContext context);

    /** Returns a shared resolver supplying no dynamic headers. */
    static McpCredentialResolver empty() {
        return context -> Map.of();
    }

    /**
     * Returns a resolver always returning a defensive immutable snapshot of {@code headers}.
     *
     * @param headers static headers to emit on every request
     * @return immutable header resolver rejecting null header names or values upfront
     */
    static McpCredentialResolver staticHeaders(Map<String, String> headers) {
        Objects.requireNonNull(headers, "headers");
        if (headers.isEmpty()) {
            return empty();
        }
        LinkedHashMap<String, String> copy = new LinkedHashMap<>(headers.size());
        headers.forEach((name, value) -> copy.put(
                Objects.requireNonNull(name, "header name"),
                Objects.requireNonNull(value, "header value")));
        Map<String, String> immutable = Collections.unmodifiableMap(copy);
        return context -> immutable;
    }
}
