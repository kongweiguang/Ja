/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.sandbox.docker;

import io.github.kongweiguang.ja.agent.workspace.Workspace;
import io.github.kongweiguang.ja.agent.workspace.WorkspaceFiles;
import io.github.kongweiguang.ja.agent.workspace.command.CommandExecutor;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * {@link Workspace} handle bound to a single Docker sandbox container.
 *
 * <p>Closing this handle is idempotent. When {@link DockerSandboxOptions#reuseContainer()} is
 * {@code false}, {@link #close()} destroys the backing container immediately via the provider
 * callback; when {@code true}, {@link #close()} releases only this handle and leaves container
 * teardown to {@link DockerWorkspaceProvider#close()}.
 *
 * <p><strong>Isolation boundary:</strong> Only workspace files and commands submitted through this
 * handle run inside the container; host JVM {@code @JaTool} methods remain on the host JVM.
 *
 * @author kongweiguang
 */
public final class DockerWorkspace implements Workspace {
    private final String id;
    private final String containerId;
    private final DockerWorkspaceFiles files;
    private final DockerCommandExecutor commands;
    private final Runnable onClose;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    DockerWorkspace(
            String id,
            String containerId,
            DockerWorkspaceFiles files,
            DockerCommandExecutor commands,
            Runnable onClose) {
        this.id = Objects.requireNonNull(id, "id");
        this.containerId = Objects.requireNonNull(containerId, "containerId");
        this.files = Objects.requireNonNull(files, "files");
        this.commands = commands;
        this.onClose = Objects.requireNonNull(onClose, "onClose");
    }

    /** Returns the hashed workspace identifier (never raw tenant or session identifiers). */
    @Override
    public String id() {
        return id;
    }

    /** Returns the Docker container ID or name backing this handle. */
    public String containerId() {
        return containerId;
    }

    /** Returns the container-backed logical filesystem port. */
    @Override
    public WorkspaceFiles files() {
        return files;
    }

    /** Returns the container-backed command executor, or empty when disabled by policy. */
    @Override
    public Optional<CommandExecutor> commands() {
        return Optional.ofNullable(commands);
    }

    /** Releases this handle idempotently, removing the container only in ephemeral mode. */
    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            onClose.run();
        }
    }
}
