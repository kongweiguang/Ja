/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.workspace;

import io.github.kongweiguang.ja.agent.tool.ToolCallContext;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;

/**
 * Factory port acquiring tenant- and session-scoped {@link Workspace} handles on demand.
 *
 * <p>Injected directly into workspace tools and extensions so {@code ja-agent-core} remains free
 * of filesystem, container, or sandbox dependencies.
 *
 * @author kongweiguang
 */
public interface WorkspaceProvider extends AutoCloseable {
    /** Acquires a workspace handle scoped to {@code context.sessionKey()}. */
    Workspace acquire(ToolCallContext context, CancellationToken cancellation);

    /**
     * Returns the effective {@link WorkspacePolicy} enforced by this provider.
     *
     * <p>Exposing policy on the provider makes it the single source of truth for both tool
     * registration (such as {@code execute_command} visibility) and runtime enforcement, avoiding
     * mismatched policies between extensions and providers.
     */
    default WorkspacePolicy policy() {
        return WorkspacePolicy.defaults();
    }

    /**
     * Returns an optional per-context digest representing the resolved execution environment.
     *
     * <p>Providers whose environment varies by tenant or session override this method for auditing
     * and runtime-level checks; static tool definitions should prefer {@link #policyFingerprint()}.
     */
    default String environmentFingerprint(ToolCallContext context) {
        return "";
    }

    /**
     * Returns a static digest of the provider's mode, roots/image, and {@link WorkspacePolicy}.
     *
     * <p>Returned by workspace tools' {@code AgentTool.environmentFingerprint()} so suspended
     * approval calls detect policy or environment drift without leaking per-session state into
     * shared tool catalogs.
     */
    default String policyFingerprint() {
        return "";
    }

    /** Releases provider-owned resources without throwing checked exceptions. */
    @Override
    default void close() {
        // Default no-op: stateless or externally managed providers hold no owned resources.
    }
}
