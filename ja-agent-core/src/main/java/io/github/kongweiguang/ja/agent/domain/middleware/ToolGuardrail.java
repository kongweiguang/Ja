/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.middleware;

import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ToolCallContext;

/**
 * Functional permission and argument-policy boundary evaluated before every tool execution.
 *
 * @author kongweiguang
 */
@FunctionalInterface
public interface ToolGuardrail {
    /** Returns an allow, deny, or transform decision for the current immutable arguments. */
    GuardrailDecision evaluate(ToolCallContext context, AgentTool tool, JsonObject arguments);
}
