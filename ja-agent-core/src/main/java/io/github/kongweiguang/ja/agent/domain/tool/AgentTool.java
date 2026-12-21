/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.tool;

import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import java.util.concurrent.CompletionStage;

/**
 * Open tool strategy implemented by annotated, functional, MCP, and Skill adapters.
 *
 * @author kongweiguang
 */
public interface AgentTool {
    /** Returns the model-facing name, description, and JSON Schema. */
    ToolDefinition definition();

    /** Returns execution capabilities; conservative defaults keep the adapter small. */
    default ToolFlags flags() {
        return ToolFlags.defaults();
    }

    /** Derives the execution mode from concurrency safety unless an adapter overrides it. */
    default ToolExecutionMode executionMode() {
        return flags().concurrencySafe() ? ToolExecutionMode.PARALLEL : ToolExecutionMode.SEQUENTIAL;
    }

    /** Executes with explicit identity, arguments, cancellation, and progressive-update ports. */
    CompletionStage<ToolResult> execute(
            ToolCallContext context,
            JsonObject arguments,
            CancellationToken cancellation,
            ToolUpdateSink updates);
}
