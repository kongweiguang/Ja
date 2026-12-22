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

    /** Returns a redacted representation exposing header names only, never credential values or URI secrets. */
    @Override
    public String toString() {
        return "McpServerConfig["
                + "id=" + id
                + ", endpoint=" + redactEndpoint(endpoint)
                + ", headerKeys=" + headers.keySet()
                + ", timeout=" + timeout
                + ", requiresApproval=" + requiresApproval
                + ", toolPrefix=" + toolPrefix
                + ", includeUserInSessionScope=" + includeUserInSessionScope
                + "]";
    }

    /** Redacts embedded userinfo, query parameters, and fragments from an endpoint URI for safe diagnostics. */
    private static String redactEndpoint(URI uri) {
        String rawUserInfo = uri.getRawUserInfo();
        String rawQuery = uri.getRawQuery();
        String rawFragment = uri.getRawFragment();
        if (rawUserInfo == null && rawQuery == null && rawFragment == null) {
            return uri.toString();
        }
        StringBuilder redacted = new StringBuilder();
        if (uri.getScheme() != null) {
            redacted.append(uri.getScheme()).append(':');
        }
        if (uri.isOpaque()) {
            redacted.append(uri.getRawSchemeSpecificPart());
        } else {
            String rawAuthority = uri.getRawAuthority();
            if (rawAuthority != null) {
                redacted.append("//");
                if (rawUserInfo != null) {
                    int at = rawAuthority.lastIndexOf('@');
                    redacted.append("[redacted]@")
                            .append(at >= 0 ? rawAuthority.substring(at + 1) : rawAuthority);
                } else {
                    redacted.append(rawAuthority);
                }
            }
            if (uri.getRawPath() != null) {
                redacted.append(uri.getRawPath());
            }
            if (rawQuery != null) {
                redacted.append("?[redacted]");
            }
        }
        if (rawFragment != null) {
            redacted.append("#[redacted]");
        }
        return redacted.toString();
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
