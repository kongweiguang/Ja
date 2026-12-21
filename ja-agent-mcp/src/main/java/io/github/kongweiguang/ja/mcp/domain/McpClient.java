/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.mcp.domain;

import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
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

    /** Returns a health snapshot instead of allowing an optional server failure to escape. */
    McpServerStatus probe(CancellationToken cancellation);

    /** Releases transport resources; implementations should make repeated calls harmless. */
    @Override
    void close() throws Exception;
}
