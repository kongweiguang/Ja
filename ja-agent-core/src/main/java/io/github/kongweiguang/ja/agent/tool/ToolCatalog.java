/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.tool;

import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.model.ToolDefinition;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BiPredicate;
import java.util.function.Predicate;

/**
 * Name-indexed tool registry with deterministic definition order and an immutable frozen view.
 *
 * @author kongweiguang
 */
public final class ToolCatalog {
    private final Map<String, AgentTool> tools = new LinkedHashMap<>();
    private volatile boolean frozen;

    /** Creates an empty mutable catalog for runtime composition. */
    public ToolCatalog() {
    }

    /** Creates a catalog containing an initial snapshot. */
    public ToolCatalog(Collection<? extends AgentTool> initialTools) {
        registerAll(initialTools);
    }

    /** Registers one uniquely named tool before the catalog is frozen. */
    public synchronized ToolCatalog register(AgentTool tool) {
        ensureMutable();
        Objects.requireNonNull(tool, "tool");
        String name = tool.definition().name();
        if (tools.containsKey(name)) {
            throw JaException.invalidArgument("Duplicate tool name: " + name);
        }
        tools.put(name, tool);
        return this;
    }

    /** Registers every tool in encounter order. */
    public ToolCatalog registerAll(Collection<? extends AgentTool> newTools) {
        Objects.requireNonNull(newTools, "newTools");
        newTools.forEach(this::register);
        return this;
    }

    /** Scans and registers all annotated methods on one object. */
    public ToolCatalog registerObject(Object bean) {
        return registerAll(Tools.fromObject(bean));
    }

    /** Freezes this registry so a shared runtime cannot be mutated by a caller. */
    public synchronized ToolCatalog freeze() {
        frozen = true;
        return this;
    }

    /** Returns whether this catalog is an immutable runtime view. */
    public boolean isFrozen() {
        return frozen;
    }

    /** Finds a tool by its exact declared name. */
    public synchronized Optional<AgentTool> find(String name) {
        return Optional.ofNullable(tools.get(name));
    }

    /** Returns a tool or fails with a client error which can be fed back to the model. */
    public synchronized AgentTool get(String name) {
        AgentTool tool = tools.get(name);
        if (tool == null) {
            throw JaException.invalidArgument("Unknown tool: " + name);
        }
        return tool;
    }

    /** Returns an immutable point-in-time tool snapshot. */
    public synchronized List<AgentTool> tools() {
        return List.copyOf(tools.values());
    }

    /** Returns tools matching the supplied predicate in stable registration order. */
    public synchronized List<AgentTool> filter(Predicate<AgentTool> predicate) {
        Objects.requireNonNull(predicate, "predicate");
        List<AgentTool> matched = new ArrayList<>();
        for (AgentTool tool : tools.values()) {
            if (predicate.test(tool)) {
                matched.add(tool);
            }
        }
        return List.copyOf(matched);
    }

    /**
     * Returns tools authorized by the supplied name-and-origin predicate in stable registration
     * order, preserving {@link AgentTool#origin()} for downstream authorization and fingerprinting.
     */
    public List<AgentTool> filter(BiPredicate<String, ToolOrigin> predicate) {
        Objects.requireNonNull(predicate, "predicate");
        return filter(tool -> predicate.test(tool.definition().name(), tool.origin()));
    }

    /** Returns model-facing schemas in stable registration order. */
    public List<ToolDefinition> definitions() {
        return tools().stream().map(AgentTool::definition).toList();
    }

    /** Returns the current number of registered tools. */
    public synchronized int size() {
        return tools.size();
    }

    /** Returns whether no tools are registered. */
    public synchronized boolean isEmpty() {
        return tools.isEmpty();
    }

    /** Returns a detached mutable copy, useful for a new runtime builder. */
    public synchronized ToolCatalog copy() {
        return new ToolCatalog(new ArrayList<>(tools.values()));
    }

    /** Rejects registration after safe publication to shared sessions. */
    private void ensureMutable() {
        if (frozen) {
            throw JaException.invalidArgument("Tool catalog is frozen");
        }
    }
}
