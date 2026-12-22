/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.mcp.domain;

import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import java.util.Map;

/**
 * Transport SPI exchanging JSON-RPC 2.0 requests and notifications with an MCP server over any
 * wire protocol (such as Streamable HTTP or local stdio pipes).
 *
 * @author kongweiguang
 */
public interface McpTransport extends AutoCloseable {
    /**
     * Sends a JSON-RPC request envelope and returns its correlated JSON-RPC response envelope.
     *
     * @param request JSON-RPC request object containing {@code jsonrpc}, {@code id}, and {@code method}
     * @param headers resolved outbound transport headers; ignored by non-HTTP transports such as stdio
     * @param context explicit request correlation context
     * @param cancellation cooperative cancellation token bounding the exchange
     * @return correlated JSON-RPC response envelope containing either {@code result} or {@code error}
     */
    JsonObject sendRequest(
            JsonObject request,
            Map<String, String> headers,
            McpRequestContext context,
            CancellationToken cancellation);

    /**
     * Sends a JSON-RPC notification envelope without expecting a response envelope.
     *
     * @param notification JSON-RPC notification object without an {@code id} member
     * @param headers resolved outbound transport headers; ignored by non-HTTP transports such as stdio
     * @param context explicit request correlation context
     * @param cancellation cooperative cancellation token bounding the exchange
     */
    void sendNotification(
            JsonObject notification,
            Map<String, String> headers,
            McpRequestContext context,
            CancellationToken cancellation);

    /**
     * Registers an optional listener invoked when the server emits
     * {@code notifications/tools/list_changed}.
     *
     * @param listener callback triggered on tool-list invalidation notifications
     * @return closeable handle that unregisters {@code listener}
     */
    default AutoCloseable onToolsListChanged(Runnable listener) {
        return () -> {
            // Default no-op: transports without server-initiated notifications emit no events.
        };
    }

    /** Releases underlying transport resources without throwing checked exceptions. */
    @Override
    void close();
}
