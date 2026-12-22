/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.mcp.domain;

import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import java.util.List;
import java.util.Map;

/**
 * Optional capability port implemented by MCP clients supporting {@code prompts/list} and
 * {@code prompts/get}.
 *
 * @author kongweiguang
 */
public interface McpPromptClient {
    /** Lists all prompts advertised by the server under the default request scope. */
    List<McpPromptDescriptor> listPrompts(CancellationToken cancellation);

    /**
     * Lists all prompts advertised by the server under an explicit request scope.
     *
     * @param context optional tenant/trace correlation context
     * @param cancellation cooperative cancellation token
     */
    default List<McpPromptDescriptor> listPrompts(
            McpRequestContext context, CancellationToken cancellation) {
        return listPrompts(cancellation);
    }

    /** Resolves one prompt template with arguments under the default request scope. */
    McpPromptResult getPrompt(
            String name, Map<String, String> arguments, CancellationToken cancellation);

    /**
     * Resolves one prompt template with arguments under an explicit request scope.
     *
     * @param name prompt identifier
     * @param arguments template substitution parameters
     * @param context optional tenant/trace correlation context
     * @param cancellation cooperative cancellation token
     */
    default McpPromptResult getPrompt(
            String name,
            Map<String, String> arguments,
            McpRequestContext context,
            CancellationToken cancellation) {
        return getPrompt(name, arguments, cancellation);
    }
}
