/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.sandbox.docker;

import java.util.Objects;

/**
 * Snapshot describing a Docker container tagged with {@code ja.managed=true}.
 *
 * <p>Returned by {@link DockerWorkspaceProvider#listManagedContainers(String)} so operators and
 * maintenance routines can inspect orphan containers scoped by namespace and owner without blind
 * startup deletion across co-located instances.
 *
 * @author kongweiguang
 * @param containerId container identifier reported by {@code docker ps}
 * @param name Docker container name
 * @param namespace value of {@code ja.namespace} label (empty string when absent)
 * @param ownerId value of {@code ja.owner} label (empty string when absent)
 * @param sessionHash value of {@code ja.session.hash} label (empty string when absent)
 * @param running {@code true} when container state reported by Docker is {@code running}
 */
public record ManagedContainerInfo(
        String containerId,
        String name,
        String namespace,
        String ownerId,
        String sessionHash,
        boolean running) {
    /** Rejects null metadata fields while permitting empty labels for legacy containers. */
    public ManagedContainerInfo {
        Objects.requireNonNull(containerId, "containerId");
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(namespace, "namespace");
        Objects.requireNonNull(ownerId, "ownerId");
        Objects.requireNonNull(sessionHash, "sessionHash");
    }
}
