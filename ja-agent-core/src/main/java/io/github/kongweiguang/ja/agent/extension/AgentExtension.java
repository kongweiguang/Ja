/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.extension;

import java.util.Objects;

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
     * Registers a listener notified after this extension publishes a refreshed {@link #snapshot()}.
     *
     * <p>The returned handle must be closed to unregister the listener. Static extensions inherit
     * the default no-op implementation so dynamic extensions such as MCP can push refresh signals
     * to {@code ExtensionRegistry} without downcasting.
     *
     * @param listener non-null callback triggered on snapshot changes
     * @return close handle removing the registration
     */
    default AutoCloseable onSnapshotChanged(Runnable listener) {
        Objects.requireNonNull(listener, "listener");
        return () -> {
            // Default no-op: static extensions never replace their snapshot.
        };
    }

    /**
     * Releases resources held by this extension without throwing checked exceptions, keeping
     * try-with-resources and runtime shutdown cleanup uniform.
     */
    @Override
    default void close() {
        // Default no-op: stateless or externally managed extensions hold no owned resources.
    }
}
