/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.mcp.transport;

import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;

/**
 * Minimal request/notification port shared by MCP protocol operations and their wire transports.
 *
 * <p>Implementations return a correlated, validated JSON-RPC response envelope. Keeping this port
 * separate from the protocol operations lets HTTP and stdio reuse the same MCP semantics without
 * sharing transport lifecycle state.
 *
 * @author kongweiguang
 */
interface McpExchange {
    /** Sends one request and returns its validated response envelope. */
    JsonObject request(String method, JsonObject params, CancellationToken cancellation);

    /** Sends one notification without waiting for a response envelope. */
    void notify(String method, JsonObject params, CancellationToken cancellation);
}
