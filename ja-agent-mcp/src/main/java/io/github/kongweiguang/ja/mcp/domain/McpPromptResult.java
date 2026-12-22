/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.mcp.domain;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.model.ContentBlock;
import java.util.List;
import java.util.Objects;

/**
 * Immutable result returned by an MCP {@code prompts/get} call.
 *
 * @author kongweiguang
 * @param description optional rendered prompt description
 * @param messages ordered immutable list of prompt messages
 */
public record McpPromptResult(
        String description,
        List<PromptMessage> messages) {
    /** Normalizes optional description text and takes a defensive copy of messages. */
    public McpPromptResult {
        description = description == null ? "" : description;
        messages = messages == null ? List.of() : List.copyOf(messages);
    }

    /**
     * Single role-annotated message within an MCP prompt result.
     *
     * @author kongweiguang
     * @param role non-blank role such as {@code user} or {@code assistant}
     * @param content immutable ordered list of decoded content blocks
     */
    public record PromptMessage(String role, List<ContentBlock> content) {
        /** Validates the role and copies content blocks defensively. */
        public PromptMessage {
            Objects.requireNonNull(role, "role");
            if (role.isBlank()) {
                throw JaException.invalidArgument("MCP prompt message role cannot be blank");
            }
            Objects.requireNonNull(content, "content");
            content = List.copyOf(content);
        }
    }
}
