/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.tool;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.ToolDefinition;
import java.util.List;
import java.util.Objects;
import java.util.ServiceLoader;

/**
 * Composition factories for functional tools and service-loaded reflective tool scanning.
 *
 * @author kongweiguang
 */
public final class Tools {
    /** Prevents instantiation of this factory holder. */
    private Tools() {
    }

    /** Defines a functional tool with default flags. */
    public static AgentTool define(
            String name, String description, JsonObject parameters, ToolFunction function) {
        return define(name, description, parameters, ToolFlags.defaults(), function);
    }

    /** Defines a functional tool with explicit capabilities and no reflective adapter. */
    public static AgentTool define(
            String name,
            String description,
            JsonObject parameters,
            ToolFlags flags,
            ToolFunction function) {
        return define(new ToolDefinition(name, description, parameters), flags, function);
    }

    /** Defines a functional tool from an existing immutable definition. */
    public static AgentTool define(ToolDefinition definition, ToolFlags flags, ToolFunction function) {
        Objects.requireNonNull(definition, "definition");
        Objects.requireNonNull(flags, "flags");
        Objects.requireNonNull(function, "function");
        return new AgentTool() {
            @Override
            public ToolDefinition definition() {
                return definition;
            }

            @Override
            public ToolFlags flags() {
                return flags;
            }

            @Override
            public java.util.concurrent.CompletionStage<ToolResult> execute(
                    ToolCallContext context,
                    JsonObject arguments,
                    io.github.kongweiguang.ja.ai.domain.stream.CancellationToken cancellation,
                    ToolUpdateSink updates) {
                return function.execute(context, arguments, cancellation, updates);
            }
        };
    }

    /**
     * Scans {@link JaTool} methods through the service-loaded infrastructure port.
     *
     * @throws JaException when no scanner is installed on the module classpath
     */
    public static List<AgentTool> fromObject(Object bean) {
        Objects.requireNonNull(bean, "bean");
        return ServiceLoader.load(ToolObjectScanner.class)
                .findFirst()
                .orElseThrow(() -> JaException.internalError(
                        "No ToolObjectScanner service is installed", null))
                .scan(bean);
    }
}
