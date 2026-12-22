/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.extension;

/**
 * Unified extension contract for Skills, MCP clients, and business plugins backed by atomic
 * versioned snapshots and explicit resource ownership.
 *
 * @author kongweiguang
 */
public interface AgentExtension extends AutoCloseable {
    /** Returns the stable extension name. */
    String name();

    /**
     * Returns whether the runtime owns this extension's lifecycle; defaults to {@code BORROWED} so
     * host-managed resources are not unexpectedly closed on runtime shutdown.
     */
    default ResourceOwnership ownership() {
        return ResourceOwnership.BORROWED;
    }

    /** Returns the current immutable versioned snapshot of tools and prompt sections. */
    ExtensionSnapshot snapshot();

    /**
     * Releases resources held by this extension without throwing checked exceptions, keeping
     * try-with-resources and runtime shutdown cleanup uniform.
     */
    @Override
    default void close() {
        // Default no-op: stateless or externally managed extensions hold no owned resources.
    }
}
