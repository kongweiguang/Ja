/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.tool;

/**
 * Open output-protection strategy applied before tool content enters model context.
 *
 * @author kongweiguang
 */
public interface ToolOutputProjector {
    /** Projects one result while preserving correlation, error, termination, and duration metadata. */
    ToolResult project(ToolCallContext context, AgentTool tool, ToolResult result);
}
