/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.extension;

import io.github.kongweiguang.ja.agent.domain.context.PromptSection;
import io.github.kongweiguang.ja.agent.domain.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.domain.middleware.ToolGuardrail;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import java.util.List;

/**
 * Unified OCP extension contract for Skills, MCP, and business plugins.
 *
 * @author kongweiguang
 */
public interface AgentExtension {
    /** Returns the stable unique extension identity. */
    String id();

    /** Contributes tools without modifying the core catalog implementation. */
    default List<AgentTool> tools() {
        return List.of();
    }

    /** Contributes middleware to the ordered chain. */
    default List<AgentMiddleware> middlewares() {
        return List.of();
    }

    /** Contributes preflight guardrails. */
    default List<ToolGuardrail> guardrails() {
        return List.of();
    }

    /** Contributes named prompt sections rather than replacing the base system prompt. */
    default List<PromptSection> promptSections() {
        return List.of();
    }
}
