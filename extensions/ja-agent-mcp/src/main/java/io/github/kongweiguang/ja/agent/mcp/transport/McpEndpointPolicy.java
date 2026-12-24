/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.mcp.transport;

import io.github.kongweiguang.ja.ai.error.JaException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Policy validating outbound MCP HTTP endpoints before any network request is dispatched.
 *
 * <p>The default policy requires an absolute HTTP(S) URI so local development and internal service
 * deployments continue working unchanged. Deployments connecting to configurable endpoints can
 * compose {@link #allowHosts(Set)} or {@link #rejectPrivateAddresses()} to block SSRF targets
 * before socket creation.
 *
 * @author kongweiguang
 */
@FunctionalInterface
public interface McpEndpointPolicy {
    /** Validates {@code endpoint} and throws {@link JaException} when rejected. */
    void validate(URI endpoint);

    /** Returns the default policy permitting any absolute {@code http} or {@code https} URI. */
    static McpEndpointPolicy allowAbsoluteHttp() {
        return McpEndpointPolicy::requireAbsoluteHttp;
    }

    /**
     * Returns a policy permitting only exact hostnames (case-insensitive) over absolute HTTP(S).
     *
     * @param allowedHosts non-empty set of permitted hostnames or IP literals
     */
    static McpEndpointPolicy allowHosts(Set<String> allowedHosts) {
        Objects.requireNonNull(allowedHosts, "allowedHosts");
        Set<String> normalized = allowedHosts.stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(host -> !host.isEmpty())
                .map(host -> host.toLowerCase(Locale.ROOT))
                .collect(Collectors.toUnmodifiableSet());
        if (normalized.isEmpty()) {
            throw JaException.invalidArgument("Allowed MCP host set cannot be empty");
        }
        return endpoint -> {
            requireAbsoluteHttp(endpoint);
            String host = requireHost(endpoint).toLowerCase(Locale.ROOT);
            if (!normalized.contains(host)) {
                throw JaException.invalidArgument("MCP endpoint host is not allowed: " + host);
            }
        };
    }

    /**
     * Returns a policy rejecting loopback, link-local, site-local, multicast, unspecified, CGNAT,
     * and IPv6 ULA addresses to mitigate SSRF against internal services and cloud metadata hosts.
     */
    static McpEndpointPolicy rejectPrivateAddresses() {
        return endpoint -> {
            requireAbsoluteHttp(endpoint);
            String host = requireHost(endpoint);
            if ("localhost".equalsIgnoreCase(host)) {
                throw JaException.invalidArgument("MCP endpoint cannot target loopback host: " + host);
            }
            final InetAddress[] addresses;
            try {
                addresses = InetAddress.getAllByName(host);
            } catch (UnknownHostException error) {
                throw JaException.invalidArgument(
                        "MCP endpoint host could not be resolved: " + host);
            }
            for (InetAddress address : addresses) {
                if (isPrivateOrReserved(address)) {
                    throw JaException.invalidArgument(
                            "MCP endpoint resolves to a forbidden private or reserved address: " + host);
                }
            }
        };
    }

    /** Ensures {@code endpoint} is an absolute HTTP or HTTPS URI. */
    static void requireAbsoluteHttp(URI endpoint) {
        Objects.requireNonNull(endpoint, "endpoint");
        String scheme = endpoint.getScheme();
        if ("stdio".equalsIgnoreCase(scheme)) {
            throw JaException.invalidArgument(
                    "MCP stdio endpoint cannot be used with StreamableHttpMcpClient; "
                            + "use McpExtension.stdio(...) or StdioMcpClient instead");
        }
        if (!endpoint.isAbsolute()
                || scheme == null
                || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
            throw JaException.invalidArgument(
                    "MCP Streamable HTTP endpoint must be an absolute HTTP(S) URI");
        }
    }

    /** Ensures {@code endpoint} specifies a non-blank host component. */
    private static String requireHost(URI endpoint) {
        String host = endpoint.getHost();
        if (host == null || host.isBlank()) {
            throw JaException.invalidArgument("MCP endpoint URI must specify a host");
        }
        return host;
    }

    /** Checks standard private, loopback, link-local, unspecified, multicast, CGNAT, and ULA ranges. */
    private static boolean isPrivateOrReserved(InetAddress address) {
        if (address.isAnyLocalAddress()
                || address.isLoopbackAddress()
                || address.isLinkLocalAddress()
                || address.isSiteLocalAddress()
                || address.isMulticastAddress()) {
            return true;
        }
        byte[] bytes = address.getAddress();
        if (bytes.length == 4) {
            int first = bytes[0] & 0xFF;
            int second = bytes[1] & 0xFF;
            return first == 100 && second >= 64 && second <= 127;
        }
        if (bytes.length == 16) {
            return (bytes[0] & 0xFE) == 0xFC;
        }
        return false;
    }
}
