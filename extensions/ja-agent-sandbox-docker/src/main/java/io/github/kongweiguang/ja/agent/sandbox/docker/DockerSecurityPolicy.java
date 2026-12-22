/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.sandbox.docker;

/**
 * Immutable container hardening policy controlling root filesystem mutability, user identity,
 * process limits, and bounded {@code tmpfs} allocations.
 *
 * <p>{@link #defaults()} keeps {@code readOnlyRootfs} disabled for broad image compatibility while
 * enforcing conservative PID and {@code tmpfs} bounds. {@link #hardened(String)} enables
 * {@code --read-only} rootfs alongside an explicit non-root user specifier.
 *
 * @author kongweiguang
 * @param readOnlyRootfs whether the container root filesystem is mounted {@code --read-only}
 * @param containerUser optional Docker {@code --user} specifier, or {@code null} for image default
 * @param pidsLimit positive Docker {@code --pids-limit} cap bounding fork/thread exhaustion
 * @param workspaceTmpfsBytes positive byte cap applied to the {@code workspaceDir} tmpfs mount in read-only mode
 * @param temporaryDirectoryBytes positive byte cap applied to the {@code /tmp} tmpfs mount in read-only mode
 */
public record DockerSecurityPolicy(
        boolean readOnlyRootfs,
        String containerUser,
        int pidsLimit,
        long workspaceTmpfsBytes,
        long temporaryDirectoryBytes) {
    public static final boolean DEFAULT_READ_ONLY_ROOTFS = false;
    public static final int DEFAULT_PIDS_LIMIT = 256;
    public static final long DEFAULT_WORKSPACE_TMPFS_BYTES = 256L * 1024L * 1024L;
    public static final long DEFAULT_TEMPORARY_DIRECTORY_BYTES = 64L * 1024L * 1024L;

    /** Validates user token syntax and rejects non-positive PID or tmpfs limits. */
    public DockerSecurityPolicy {
        containerUser = validateContainerUser(containerUser);
        if (pidsLimit <= 0) {
            throw new IllegalArgumentException("pidsLimit must be positive");
        }
        if (workspaceTmpfsBytes <= 0L) {
            throw new IllegalArgumentException("workspaceTmpfsBytes must be positive");
        }
        if (temporaryDirectoryBytes <= 0L) {
            throw new IllegalArgumentException("temporaryDirectoryBytes must be positive");
        }
    }

    /** Returns conservative defaults with bounded PID and tmpfs limits. */
    public static DockerSecurityPolicy defaults() {
        return new DockerSecurityPolicy(
                DEFAULT_READ_ONLY_ROOTFS,
                null,
                DEFAULT_PIDS_LIMIT,
                DEFAULT_WORKSPACE_TMPFS_BYTES,
                DEFAULT_TEMPORARY_DIRECTORY_BYTES);
    }

    /** Returns a hardened preset with {@code readOnlyRootfs=true} and image default user. */
    public static DockerSecurityPolicy hardened() {
        return hardened(null);
    }

    /** Returns a hardened preset with {@code readOnlyRootfs=true} and the supplied {@code containerUser}. */
    public static DockerSecurityPolicy hardened(String containerUser) {
        return new DockerSecurityPolicy(
                true,
                containerUser,
                DEFAULT_PIDS_LIMIT,
                DEFAULT_WORKSPACE_TMPFS_BYTES,
                DEFAULT_TEMPORARY_DIRECTORY_BYTES);
    }

    /** Returns a copy with {@code readOnlyRootfs} updated while preserving all other bounds. */
    public DockerSecurityPolicy withReadOnlyRootfs(boolean value) {
        return new DockerSecurityPolicy(
                value, containerUser, pidsLimit, workspaceTmpfsBytes, temporaryDirectoryBytes);
    }

    /** Returns a copy with {@code containerUser} updated while preserving all other bounds. */
    public DockerSecurityPolicy withContainerUser(String value) {
        return new DockerSecurityPolicy(
                readOnlyRootfs, value, pidsLimit, workspaceTmpfsBytes, temporaryDirectoryBytes);
    }

    /** Validates optional container user specifiers while permitting {@code null} for image default. */
    static String validateContainerUser(String value) {
        if (value == null) {
            return null;
        }
        String checked = DockerSandboxOptions.requireSafeCliToken(value, "containerUser");
        for (int i = 0; i < checked.length(); i++) {
            if (Character.isWhitespace(checked.charAt(i))) {
                throw new IllegalArgumentException("containerUser cannot contain whitespace");
            }
        }
        return checked;
    }
}
