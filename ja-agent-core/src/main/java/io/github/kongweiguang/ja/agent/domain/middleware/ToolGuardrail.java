/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.middleware;

import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ToolCallContext;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;

/**
 * Functional permission and argument-policy boundary evaluated before every tool execution.
 *
 * @author kongweiguang
 */
@FunctionalInterface
public interface ToolGuardrail {
    /**
     * Evaluates the current immutable tool arguments and returns an allow, deny, transform,
     * approval, or user-input decision before any side effect occurs.
     */
    GuardrailDecision evaluate(ToolCallContext context, AgentTool tool, JsonObject arguments);
}
