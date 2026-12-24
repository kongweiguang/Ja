/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.mcp;

import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.util.List;

/**
 * Domain port for an MCP client, allowing transports and test doubles to be substituted safely.
 *
 * @author kongweiguang
 */
public interface McpClient extends AutoCloseable {
    /** Performs the MCP initialize handshake and initialized notification. */
    void initialize(CancellationToken cancellation);

    /** Discovers all tools, following pagination when the server provides it. */
    List<McpToolDescriptor> listTools(CancellationToken cancellation);

    /** Invokes one remote tool with its original MCP name and JSON arguments. */
    McpCallResult callTool(String toolName, JsonObject arguments, CancellationToken cancellation);

    /**
     * Invokes one remote tool with explicit session and trace correlation context.
     *
     * <p>Multi-tenant clients override this method to isolate remote MCP sessions, resolve dynamic
     * credentials, and propagate W3C trace headers per request.
     *
     * @param toolName original remote MCP tool name
     * @param arguments validated JSON arguments
     * @param context optional tenant/user/session and trace carrier
     * @param cancellation cooperative cancellation token
     * @return decoded MCP tool outcome
     */
    default McpCallResult callTool(
            String toolName,
            JsonObject arguments,
            McpRequestContext context,
            CancellationToken cancellation) {
        return callTool(toolName, arguments, cancellation);
    }

    /**
     * Returns an optional transport-level non-secret environment fingerprint to incorporate into
     * tool approval fingerprints, or {@code null} when endpoint/policy fields already identify it.
     */
    default String environmentFingerprint() {
        return null;
    }

    /**
     * Registers an optional listener invoked when the server reports
     * {@code notifications/tools/list_changed}.
     *
     * @param listener callback triggered on catalog invalidation notifications
     * @return closeable registration handle removing {@code listener}
     */
    default AutoCloseable onToolsListChanged(Runnable listener) {
        return () -> {
            // Default no-op: clients without server notification streams emit no callbacks.
        };
    }

    /** Returns a health snapshot instead of allowing an optional server failure to escape. */
    McpServerStatus probe(CancellationToken cancellation);

    /** Releases transport resources; implementations should make repeated calls harmless. */
    @Override
    void close() throws Exception;
}
