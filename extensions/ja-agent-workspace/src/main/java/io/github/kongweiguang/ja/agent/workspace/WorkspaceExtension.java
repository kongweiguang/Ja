/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.workspace;

import io.github.kongweiguang.ja.agent.extension.AgentExtension;
import io.github.kongweiguang.ja.agent.extension.ExtensionSnapshot;
import io.github.kongweiguang.ja.agent.extension.ResourceOwnership;
import io.github.kongweiguang.ja.agent.tool.AgentTool;
import io.github.kongweiguang.ja.agent.workspace.tool.DeleteFileTool;
import io.github.kongweiguang.ja.agent.workspace.tool.ExecuteCommandTool;
import io.github.kongweiguang.ja.agent.workspace.tool.ListFilesTool;
import io.github.kongweiguang.ja.agent.workspace.tool.ReadFileTool;
import io.github.kongweiguang.ja.agent.workspace.tool.WriteFileTool;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Exposes standard workspace file tools—and optionally {@code execute_command}—as a single
 * {@link AgentExtension}.
 *
 * <p>{@code execute_command} is registered only when {@link WorkspacePolicy#allowCommands()} is
 * {@code true} so models never see a command execution capability that policy forbids.
 *
 * @author kongweiguang
 */
public final class WorkspaceExtension implements AgentExtension {
    public static final String EXTENSION_NAME = "ja.workspace";

    private final WorkspaceProvider provider;
    private final WorkspacePolicy policy;
    private final ResourceOwnership ownership;
    private final ExtensionSnapshot snapshot;

    /** Creates a {@link ResourceOwnership#BORROWED} extension for an externally managed provider. */
    public WorkspaceExtension(WorkspaceProvider provider) {
        this(provider, ResourceOwnership.BORROWED);
    }

    /**
     * Creates a workspace extension with explicit provider lifecycle ownership.
     *
     * <p>Policy is always read from {@link WorkspaceProvider#policy()} so tool exposure and
     * runtime enforcement share a single source of truth.
     */
    public WorkspaceExtension(WorkspaceProvider provider, ResourceOwnership ownership) {
        this.provider = Objects.requireNonNull(provider, "provider");
        this.policy = Objects.requireNonNull(provider.policy(), "provider.policy");
        this.ownership = Objects.requireNonNull(ownership, "ownership");
        List<AgentTool> tools = new ArrayList<>(5);
        tools.add(new ListFilesTool(provider));
        tools.add(new ReadFileTool(provider));
        tools.add(new WriteFileTool(provider));
        tools.add(new DeleteFileTool(provider));
        if (policy.allowCommands()) {
            tools.add(new ExecuteCommandTool(provider));
        }
        this.snapshot = new ExtensionSnapshot(EXTENSION_NAME, 0L, tools, List.of());
    }

    /** Returns the stable extension identifier. */
    @Override
    public String name() {
        return EXTENSION_NAME;
    }

    /** Returns the configured lifecycle ownership semantics. */
    @Override
    public ResourceOwnership ownership() {
        return ownership;
    }

    /** Returns the immutable tool snapshot contributed by this extension. */
    @Override
    public ExtensionSnapshot snapshot() {
        return snapshot;
    }

    /** Returns the policy bound to this extension. */
    public WorkspacePolicy policy() {
        return policy;
    }

    /** Closes the underlying provider only when this extension owns it. */
    @Override
    public void close() {
        if (ownership == ResourceOwnership.OWNED) {
            provider.close();
        }
    }
}
