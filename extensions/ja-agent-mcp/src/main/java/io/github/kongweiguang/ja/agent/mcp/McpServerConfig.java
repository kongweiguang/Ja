/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.mcp;

import io.github.kongweiguang.ja.ai.error.JaException;
import java.net.URI;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable connection and safety policy for one MCP server.
 *
 * @author kongweiguang
 * @param id stable server identity used for diagnostics and default tool names
 * @param endpoint Streamable HTTP endpoint
 * @param headers additional HTTP headers, such as authorization metadata
 * @param timeout maximum time allowed for one transport operation
 * @param requiresApproval whether calls through the adapter require explicit approval
 * @param toolPrefix optional model-facing prefix; blank values mean no custom prefix
 * @param includeUserInSessionScope whether {@code userId} participates in remote MCP session
 *     isolation alongside {@code serverId}, {@code tenantId}, and credential scope hash
 */
public record McpServerConfig(
        String id,
        URI endpoint,
        Map<String, String> headers,
        Duration timeout,
        boolean requiresApproval,
        String toolPrefix,
        boolean includeUserInSessionScope) {
    /** Default per-operation timeout which keeps a broken optional server bounded. */
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(30L);

    /** Validates the configuration and takes defensive snapshots of mutable values. */
    public McpServerConfig {
        Objects.requireNonNull(id, "id");
        if (id.isBlank()) {
            throw JaException.invalidArgument("MCP server id cannot be blank");
        }
        Objects.requireNonNull(endpoint, "endpoint");
        headers = copyHeaders(Objects.requireNonNull(headers, "headers"));
        timeout = Objects.requireNonNull(timeout, "timeout");
        if (timeout.isNegative() || timeout.isZero()) {
            throw JaException.invalidArgument("MCP server timeout must be positive");
        }
        toolPrefix = toolPrefix == null || toolPrefix.isBlank() ? null : toolPrefix.trim();
    }

    /** Creates a secure default configuration with no custom headers or prefix. */
    public McpServerConfig(String id, URI endpoint) {
        this(id, endpoint, Map.of(), DEFAULT_TIMEOUT, true, null, false);
    }

    /** Creates a configuration with the secure approval default and no custom prefix. */
    public McpServerConfig(String id, URI endpoint, Map<String, String> headers, Duration timeout) {
        this(id, endpoint, headers, timeout, true, null, false);
    }

    /** Creates a configuration with an explicit approval policy and no custom prefix. */
    public McpServerConfig(
            String id,
            URI endpoint,
            Map<String, String> headers,
            Duration timeout,
            boolean requiresApproval) {
        this(id, endpoint, headers, timeout, requiresApproval, null, false);
    }

    /** Creates a configuration with the secure approval default and a custom prefix. */
    public McpServerConfig(
            String id,
            URI endpoint,
            Map<String, String> headers,
            Duration timeout,
            String toolPrefix) {
        this(id, endpoint, headers, timeout, true, toolPrefix, false);
    }

    /** Creates a configuration with tenant-and-credential session scoping (user id excluded). */
    public McpServerConfig(
            String id,
            URI endpoint,
            Map<String, String> headers,
            Duration timeout,
            boolean requiresApproval,
            String toolPrefix) {
        this(id, endpoint, headers, timeout, requiresApproval, toolPrefix, false);
    }

    /** Returns a redacted representation exposing header names only, never credential values. */
    @Override
    public String toString() {
        return "McpServerConfig["
                + "id=" + id
                + ", endpoint=" + endpoint
                + ", headerKeys=" + headers.keySet()
                + ", timeout=" + timeout
                + ", requiresApproval=" + requiresApproval
                + ", toolPrefix=" + toolPrefix
                + ", includeUserInSessionScope=" + includeUserInSessionScope
                + "]";
    }

    /** Copies headers while rejecting null names and values at the trust boundary. */
    private static Map<String, String> copyHeaders(Map<String, String> source) {
        if (source.isEmpty()) {
            return Map.of();
        }
        LinkedHashMap<String, String> copy = new LinkedHashMap<>();
        source.forEach((name, value) -> copy.put(
                Objects.requireNonNull(name, "header name"),
                Objects.requireNonNull(value, "header value")));
        return Collections.unmodifiableMap(copy);
    }
}
