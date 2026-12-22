/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.suspension;

import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ToolCallContext;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;

/**
 * Projects raw tool-call arguments into a bounded, secret-safe summary for human approval.
 *
 * @author kongweiguang
 */
@FunctionalInterface
public interface ApprovalArgumentProjector {
    /**
     * Returns a safe argument summary for one preflight-frozen tool call.
     *
     * @param context explicit call identity context
     * @param tool resolved tool definition
     * @param arguments effective raw arguments after guardrail transforms
     * @return immutable projected argument summary suitable for persistence and display
     */
    JsonObject project(ToolCallContext context, AgentTool tool, JsonObject arguments);
}
