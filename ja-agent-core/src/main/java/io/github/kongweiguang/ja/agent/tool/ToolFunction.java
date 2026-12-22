/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.tool;

import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.util.concurrent.CompletionStage;

/**
 * Functional execution port used by {@link Tools#define} without reflective machinery.
 *
 * @author kongweiguang
 */
@FunctionalInterface
public interface ToolFunction {
    /** Executes one call with the same explicit context contract as {@link AgentTool}. */
    CompletionStage<ToolResult> execute(
            ToolCallContext context,
            JsonObject arguments,
            CancellationToken cancellation,
            ToolUpdateSink updates);
}
