/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.workspace.local;

import io.github.kongweiguang.ja.agent.workspace.Workspace;
import io.github.kongweiguang.ja.agent.workspace.WorkspaceFiles;
import io.github.kongweiguang.ja.agent.workspace.command.CommandExecutor;
import java.util.Objects;
import java.util.Optional;

/**
 * Local directory-backed {@link Workspace} handle exposing confined files and optional commands.
 *
 * @author kongweiguang
 */
final class LocalWorkspace implements Workspace {
    private final String id;
    private final WorkspaceFiles files;
    private final CommandExecutor commands;

    LocalWorkspace(String id, WorkspaceFiles files, CommandExecutor commands) {
        this.id = Objects.requireNonNull(id, "id");
        this.files = Objects.requireNonNull(files, "files");
        this.commands = commands;
    }

    /** Returns the hashed workspace identifier without revealing raw host paths or session IDs. */
    @Override
    public String id() {
        return id;
    }

    /** Returns the confined local filesystem port. */
    @Override
    public WorkspaceFiles files() {
        return files;
    }

    /** Returns the local command executor only when explicitly enabled by policy. */
    @Override
    public Optional<CommandExecutor> commands() {
        return Optional.ofNullable(commands);
    }
}
