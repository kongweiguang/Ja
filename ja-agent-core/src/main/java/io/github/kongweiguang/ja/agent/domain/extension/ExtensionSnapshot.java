/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.extension;

import io.github.kongweiguang.ja.agent.domain.context.PromptSection;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import java.util.List;
import java.util.Objects;

/**
 * Versioned immutable snapshot of an extension's contributed tools and prompt sections.
 *
 * <p>In-flight turns continue observing the snapshot they captured even after a newer version is
 * atomically swapped into the runtime.
 *
 * @author kongweiguang
 * @param extensionId stable non-blank extension identifier
 * @param version monotonically non-decreasing snapshot version ({@code >= 0})
 * @param tools immutable list of tools contributed by this version
 * @param promptSections immutable list of prompt sections contributed by this version
 */
public record ExtensionSnapshot(
        String extensionId,
        long version,
        List<AgentTool> tools,
        List<PromptSection> promptSections) {
    /**
     * Copies collections defensively and rejects incomplete or negative-version snapshots so
     * atomic runtime swaps never expose mutable or partially initialized catalogs.
     */
    public ExtensionSnapshot {
        Objects.requireNonNull(extensionId, "extensionId");
        if (extensionId.isBlank()) {
            throw new IllegalArgumentException("extensionId cannot be blank");
        }
        if (version < 0L) {
            throw new IllegalArgumentException("version cannot be negative");
        }
        Objects.requireNonNull(tools, "tools");
        Objects.requireNonNull(promptSections, "promptSections");
        tools = List.copyOf(tools);
        promptSections = List.copyOf(promptSections);
    }
}
