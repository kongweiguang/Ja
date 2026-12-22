/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.tool;

import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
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

    /**
     * Returns an optional digest representing the external execution environment or policy bound
     * to this tool (such as workspace root mode or container image/network policy).
     *
     * <p>Included in preflight tool fingerprints so approval-suspended calls detect environment
     * drift before resuming execution. Tools without external environment bindings return {@code ""}.
     */
    default String environmentFingerprint() {
        return "";
    }

    /**
     * Returns the authoritative origin of this tool for profile authorization and approval drift
     * fingerprinting. Defaults to {@link ToolOrigin#local()} for built-in and application tools.
     */
    default ToolOrigin origin() {
        return ToolOrigin.local();
    }

    /** Executes with explicit identity, arguments, cancellation, and progressive-update ports. */
    CompletionStage<ToolResult> execute(
            ToolCallContext context,
            JsonObject arguments,
            CancellationToken cancellation,
            ToolUpdateSink updates);
}
