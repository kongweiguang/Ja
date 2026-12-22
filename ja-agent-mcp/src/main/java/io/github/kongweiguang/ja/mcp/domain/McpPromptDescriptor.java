/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.mcp.domain;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import java.util.List;
import java.util.Objects;

/**
 * Immutable description of a reusable prompt advertised by an MCP server via {@code prompts/list}.
 *
 * @author kongweiguang
 * @param name prompt identifier passed to {@code prompts/get}
 * @param description optional prompt description; normalized to empty string when absent
 * @param arguments immutable ordered list of prompt argument declarations
 */
public record McpPromptDescriptor(
        String name,
        String description,
        List<Argument> arguments) {
    /** Validates the prompt name and defensively copies argument metadata. */
    public McpPromptDescriptor {
        Objects.requireNonNull(name, "name");
        if (name.isBlank()) {
            throw JaException.invalidArgument("MCP prompt name cannot be blank");
        }
        description = description == null ? "" : description;
        arguments = arguments == null ? List.of() : List.copyOf(arguments);
    }

    /**
     * Declaration of one named argument accepted by an MCP prompt template.
     *
     * @author kongweiguang
     * @param name non-blank argument name
     * @param description optional argument description
     * @param required whether callers must provide this argument
     */
    public record Argument(String name, String description, boolean required) {
        /** Rejects missing or blank argument names. */
        public Argument {
            Objects.requireNonNull(name, "name");
            if (name.isBlank()) {
                throw JaException.invalidArgument("MCP prompt argument name cannot be blank");
            }
            description = description == null ? "" : description;
        }
    }
}
