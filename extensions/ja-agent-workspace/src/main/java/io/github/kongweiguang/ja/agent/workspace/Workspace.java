/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.workspace;

import io.github.kongweiguang.ja.agent.workspace.command.CommandExecutor;
import java.util.Optional;

/**
 * Scoped handle to an execution workspace exposing logical files and optional command execution.
 *
 * <p>Callers acquire a handle per tool invocation inside a try-with-resources block so remote or
 * container adapters can release leases cleanly without coupling {@code ToolCallContext} to
 * environment types.
 *
 * @author kongweiguang
 */
public interface Workspace extends AutoCloseable {
    /** Returns the stable identifier of this workspace instance (never raw host secrets). */
    String id();

    /** Returns the logical filesystem port bound to this workspace. */
    WorkspaceFiles files();

    /** Returns the optional command execution port; empty when commands are disabled. */
    Optional<CommandExecutor> commands();

    /**
     * Releases any resources associated with this handle without throwing checked exceptions.
     */
    @Override
    default void close() {
        // Default no-op: stateless local handles hold no pooled resources.
    }
}
