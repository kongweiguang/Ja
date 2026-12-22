/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.workspace.local;

import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.workspace.Workspace;
import io.github.kongweiguang.ja.agent.workspace.WorkspaceException;
import io.github.kongweiguang.ja.agent.workspace.WorkspacePolicy;
import io.github.kongweiguang.ja.agent.workspace.WorkspaceProvider;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;

/**
 * Pure JDK {@link WorkspaceProvider} backed by host directories and {@link LocalPathPolicy}.
 *
 * <p>In {@link LocalPathPolicy.Mode#SANDBOXED} mode, every {@link SessionKey} maps to its own
 * subdirectory named solely by a length-prefixed SHA-256 digest of {@code (tenantId, userId,
 * sessionId)}. Raw identifiers are never concatenated into filesystem paths, blocking directory
 * traversal and cross-tenant collisions even for hostile session keys.
 *
 * <p>In {@link LocalPathPolicy.Mode#ROOTED} mode, workspaces share the explicitly whitelisted host
 * roots configured on the provider.
 *
 * @author kongweiguang
 */
public final class LocalWorkspaceProvider implements WorkspaceProvider {
    private final LocalPathPolicy basePathPolicy;
    private final WorkspacePolicy policy;
    private final String policyFingerprint;

    private LocalWorkspaceProvider(LocalPathPolicy basePathPolicy, WorkspacePolicy policy) {
        this.basePathPolicy = Objects.requireNonNull(basePathPolicy, "basePathPolicy");
        this.policy = Objects.requireNonNull(policy, "policy");
        this.policyFingerprint = sha256Hex(basePathPolicy.fingerprint() + "|" + policy.fingerprint());
    }

    /** Creates a sandboxed provider with default {@link WorkspacePolicy} (commands disabled). */
    public static LocalWorkspaceProvider sandboxed(Path rootDir) {
        return sandboxed(rootDir, WorkspacePolicy.defaults());
    }

    /** Creates a sandboxed provider isolating each {@link SessionKey} under {@code rootDir}. */
    public static LocalWorkspaceProvider sandboxed(Path rootDir, WorkspacePolicy policy) {
        return new LocalWorkspaceProvider(LocalPathPolicy.sandboxed(rootDir), policy);
    }

    /** Creates a rooted multi-whitelist provider with default {@link WorkspacePolicy}. */
    public static LocalWorkspaceProvider rooted(List<Path> allowedRoots) {
        return rooted(allowedRoots, WorkspacePolicy.defaults());
    }

    /** Creates a rooted multi-whitelist provider enforcing {@code policy}. */
    public static LocalWorkspaceProvider rooted(List<Path> allowedRoots, WorkspacePolicy policy) {
        return new LocalWorkspaceProvider(LocalPathPolicy.rooted(allowedRoots), policy);
    }

    /** Returns the active workspace policy. */
    public WorkspacePolicy policy() {
        return policy;
    }

    /** Returns the base path policy governing root confinement. */
    public LocalPathPolicy pathPolicy() {
        return basePathPolicy;
    }

    /** Acquires a confined {@link Workspace} handle for {@code context.sessionKey()}. */
    @Override
    public Workspace acquire(ToolCallContext context, CancellationToken cancellation) {
        Objects.requireNonNull(context, "context");
        CancellationToken paramToken = cancellation == null ? CancellationToken.none() : cancellation;
        context.cancellation().throwIfCancelled();
        paramToken.throwIfCancelled();

        String partition = partitionKey(context.sessionKey());
        LocalPathPolicy workspacePathPolicy;
        String workspaceId;
        if (basePathPolicy.mode() == LocalPathPolicy.Mode.SANDBOXED) {
            ensureDirectory(basePathPolicy.primaryRoot());
            Path sessionRoot = basePathPolicy.resolve(partition);
            ensureDirectory(sessionRoot);
            workspacePathPolicy = LocalPathPolicy.sandboxed(sessionRoot);
            workspaceId = "local-sandbox-" + partition;
        } else {
            workspacePathPolicy = basePathPolicy;
            workspaceId = "local-rooted-" + partition;
        }

        LocalWorkspaceFiles files = new LocalWorkspaceFiles(workspacePathPolicy, policy);
        LocalCommandExecutor commands = policy.allowCommands()
                ? new LocalCommandExecutor(workspacePathPolicy, policy)
                : null;
        return new LocalWorkspace(workspaceId, files, commands);
    }

    /** Returns a context-specific digest combining provider policy and hashed session partition. */
    @Override
    public String environmentFingerprint(ToolCallContext context) {
        Objects.requireNonNull(context, "context");
        return sha256Hex(policyFingerprint + "|" + partitionKey(context.sessionKey()));
    }

    /** Returns a static digest covering mode, allowed roots, and every {@link WorkspacePolicy} field. */
    @Override
    public String policyFingerprint() {
        return policyFingerprint;
    }

    /**
     * Hashes {@code (tenantId, userId, sessionId)} with length prefixes so delimiter characters
     * or path traversal payloads inside raw identifiers can never collide or escape.
     */
    static String partitionKey(SessionKey sessionKey) {
        Objects.requireNonNull(sessionKey, "sessionKey");
        String canonical = sessionKey.tenantId().length() + ":" + sessionKey.tenantId()
                + "|" + sessionKey.userId().length() + ":" + sessionKey.userId()
                + "|" + sessionKey.sessionId().length() + ":" + sessionKey.sessionId();
        return sha256Hex(canonical);
    }

    /** Creates missing workspace directories, translating I/O failures into {@link WorkspaceException}. */
    private static void ensureDirectory(Path dir) {
        try {
            Files.createDirectories(dir);
        } catch (IOException error) {
            throw WorkspaceException.ioFailure("Failed to initialize workspace directory", error);
        }
    }

    /** Computes lowercase hexadecimal SHA-256 over UTF-8 bytes. */
    private static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 algorithm is unavailable", error);
        }
    }
}
