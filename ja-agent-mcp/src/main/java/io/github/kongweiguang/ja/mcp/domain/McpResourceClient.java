/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.mcp.domain;

import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import java.util.List;

/**
 * Optional capability port implemented by MCP clients supporting {@code resources/list} and
 * {@code resources/read}.
 *
 * @author kongweiguang
 */
public interface McpResourceClient {
    /** Lists all resources advertised by the server under the default request scope. */
    List<McpResourceDescriptor> listResources(CancellationToken cancellation);

    /**
     * Lists all resources advertised by the server under an explicit request scope.
     *
     * @param context optional tenant/trace correlation context
     * @param cancellation cooperative cancellation token
     */
    default List<McpResourceDescriptor> listResources(
            McpRequestContext context, CancellationToken cancellation) {
        return listResources(cancellation);
    }

    /** Reads one resource by URI under the default request scope. */
    McpResourceContent readResource(String uri, CancellationToken cancellation);

    /**
     * Reads one resource by URI under an explicit request scope.
     *
     * @param uri canonical resource URI
     * @param context optional tenant/trace correlation context
     * @param cancellation cooperative cancellation token
     */
    default McpResourceContent readResource(
            String uri, McpRequestContext context, CancellationToken cancellation) {
        return readResource(uri, cancellation);
    }
}
