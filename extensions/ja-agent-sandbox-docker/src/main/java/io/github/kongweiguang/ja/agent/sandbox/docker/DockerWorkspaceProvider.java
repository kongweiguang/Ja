/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.sandbox.docker;

import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.workspace.Workspace;
import io.github.kongweiguang.ja.agent.workspace.WorkspaceException;
import io.github.kongweiguang.ja.agent.workspace.WorkspaceProvider;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@link WorkspaceProvider} isolating each session's workspace files and commands inside a Docker
 * container managed through the {@code docker} CLI.
 *
 * <p>Container names are derived solely from a length-prefixed SHA-256 hash of
 * {@code (tenantId, userId, sessionId)} so raw tenant or session identifiers never enter Docker CLI
 * arguments and hostile inputs such as {@code ../} cannot collide across tenants.
 *
 * <p><strong>Isolation boundary:</strong> Only workspace file operations and commands submitted via
 * {@link Workspace} run inside containers. Host JVM {@code @JaTool} Java methods are never moved
 * into containers.
 *
 * @author kongweiguang
 */
public final class DockerWorkspaceProvider implements WorkspaceProvider {
    private static final Logger LOG = LoggerFactory.getLogger(DockerWorkspaceProvider.class);
    private static final String KEEP_ALIVE_SCRIPT = "trap 'exit 0' TERM INT; while :; do sleep 3600; done";
    private static final int NAME_HASH_HEX_LENGTH = 32;
    private static final Pattern SAFE_CONTAINER_ID = Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9_.-]{0,127}$");

    private final DockerSandboxOptions options;
    private final DockerCliRunner cliRunner;
    private final String policyFingerprint;
    private final Object lifecycleLock = new Object();
    private final Map<String, String> reusableContainers = new ConcurrentHashMap<>();
    private final AtomicLong ephemeralCounter = new AtomicLong();
    private volatile boolean closed;

    /** Creates a provider backed by {@link ProcessDockerCliRunner}. */
    public DockerWorkspaceProvider(DockerSandboxOptions options) {
        this(options, new ProcessDockerCliRunner());
    }

    /** Creates a provider backed by a caller-supplied {@link DockerCliRunner} (useful for tests). */
    public DockerWorkspaceProvider(DockerSandboxOptions options, DockerCliRunner cliRunner) {
        this.options = Objects.requireNonNull(options, "options");
        this.cliRunner = Objects.requireNonNull(cliRunner, "cliRunner");
        this.policyFingerprint = sha256Hex("v1|" + options.digest() + "|" + options.policy().fingerprint());
    }

    /** Returns the immutable sandbox options governing this provider. */
    public DockerSandboxOptions options() {
        return options;
    }

    /** Acquires a session-isolated {@link DockerWorkspace}, creating a container if needed. */
    @Override
    public Workspace acquire(ToolCallContext context, CancellationToken cancellation) {
        Objects.requireNonNull(context, "context");
        CancellationToken paramToken = cancellation == null ? CancellationToken.none() : cancellation;
        context.cancellation().throwIfCancelled();
        paramToken.throwIfCancelled();

        String sessionHash = sessionHash(context.sessionKey());
        String workspaceId = "docker-sandbox-" + sessionHash;
        String containerId;
        Runnable onClose;
        if (options.reuseContainer()) {
            containerId = acquireReusableContainer(sessionHash, paramToken);
            onClose = () -> {
                // Reusable containers remain active until DockerWorkspaceProvider.close().
            };
        } else {
            ensureOpen();
            String containerName = ephemeralContainerName(sessionHash);
            containerId = createContainer(containerName, sessionHash, paramToken);
            if (closed) {
                removeContainerQuietly(containerId);
                throw new IllegalStateException("DockerWorkspaceProvider is closed");
            }
            String ownedContainer = containerId;
            onClose = () -> removeContainerQuietly(ownedContainer);
        }

        DockerWorkspaceFiles files = new DockerWorkspaceFiles(containerId, options, cliRunner);
        DockerCommandExecutor commands = options.policy().allowCommands()
                ? new DockerCommandExecutor(containerId, options, cliRunner)
                : null;
        return new DockerWorkspace(workspaceId, containerId, files, commands, onClose);
    }

    /** Returns a per-session fingerprint combining policy digest and hashed session partition. */
    @Override
    public String environmentFingerprint(ToolCallContext context) {
        Objects.requireNonNull(context, "context");
        return sha256Hex(policyFingerprint + "|" + sessionHash(context.sessionKey()));
    }

    /** Returns the static digest combining {@link DockerSandboxOptions#digest()} and policy hash. */
    @Override
    public String policyFingerprint() {
        return policyFingerprint;
    }

    /** Destroys all cached reusable containers; best-effort cleanup never throws checked errors. */
    @Override
    public void close() {
        List<String> toRemove;
        synchronized (lifecycleLock) {
            if (closed) {
                return;
            }
            closed = true;
            toRemove = new ArrayList<>(reusableContainers.values());
            reusableContainers.clear();
        }
        for (String containerId : toRemove) {
            removeContainerQuietly(containerId);
        }
    }

    private String acquireReusableContainer(String sessionHash, CancellationToken cancellation) {
        synchronized (lifecycleLock) {
            ensureOpen();
            String existing = reusableContainers.get(sessionHash);
            if (existing != null) {
                return existing;
            }
            String containerName = reusableContainerName(sessionHash);
            String createdId = createContainer(containerName, sessionHash, cancellation);
            reusableContainers.put(sessionHash, createdId);
            return createdId;
        }
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("DockerWorkspaceProvider is closed");
        }
    }

    /**
     * Launches a detached container with configured resource caps and hashed session label.
     *
     * <p>The keep-alive script is a fixed POSIX literal with zero interpolated input so container
     * startup stays immune to shell injection across Alpine, Debian, and Ubuntu images.
     */
    private String createContainer(
            String containerName, String sessionHash, CancellationToken cancellation) {
        List<String> argv = new ArrayList<>();
        argv.add(options.dockerBinary());
        argv.add("run");
        argv.add("-d");
        argv.add("--name");
        argv.add(containerName);
        argv.add("--network");
        argv.add(options.networkMode());
        argv.add("--cpus");
        argv.add(options.cpus());
        argv.add("--memory");
        argv.add(options.memory());
        argv.add("--workdir");
        argv.add(options.workspaceDir());
        if (options.readOnlyRootfs()) {
            argv.add("--read-only");
        }
        if (options.containerUser() != null) {
            argv.add("--user");
            argv.add(options.containerUser());
        }
        for (Map.Entry<String, String> entry : options.env().entrySet()) {
            argv.add("--env");
            argv.add(entry.getKey() + "=" + entry.getValue());
        }
        argv.add("--label");
        argv.add("ja.managed=true");
        argv.add("--label");
        argv.add("ja.session.hash=" + sessionHash);
        argv.add(options.image());
        argv.add("sh");
        argv.add("-c");
        argv.add(KEEP_ALIVE_SCRIPT);

        DockerCliRunner.DockerCliResult result = cliRunner.run(
                argv,
                new byte[0],
                options.policy().commandTimeout(),
                options.policy().maxCommandOutputBytes(),
                cancellation);
        if (result.timedOut()) {
            removeContainerQuietly(containerName);
            throw WorkspaceException.commandTimeout(
                    "Timed out creating Docker sandbox container '" + containerName + "'", null);
        }
        if (result.exitCode() != 0) {
            throw WorkspaceException.ioFailure(
                    "Failed to create Docker sandbox container '" + containerName
                            + "' (exitCode=" + result.exitCode() + "): "
                            + summarizeError(result.stderrUtf8()),
                    null);
        }
        String returnedId = result.stdoutUtf8().trim();
        if (returnedId.isEmpty()) {
            return containerName;
        }
        if (!SAFE_CONTAINER_ID.matcher(returnedId).matches()) {
            throw WorkspaceException.ioFailure(
                    "Docker returned an invalid container identifier for '" + containerName + "'",
                    null);
        }
        return returnedId;
    }

    /** Removes a container forcefully; failures are logged without blocking other cleanups. */
    private void removeContainerQuietly(String containerId) {
        if (containerId == null || containerId.isBlank() || containerId.startsWith("-")) {
            return;
        }
        try {
            List<String> argv = List.of(options.dockerBinary(), "rm", "-f", containerId);
            DockerCliRunner.DockerCliResult result = cliRunner.run(
                    argv,
                    new byte[0],
                    options.policy().commandTimeout(),
                    options.policy().maxCommandOutputBytes(),
                    CancellationToken.none());
            if (result.timedOut() || result.exitCode() != 0) {
                LOG.warn(
                        "Failed to remove Docker sandbox container {} (exitCode={}, timedOut={}): {}",
                        containerId,
                        result.exitCode(),
                        result.timedOut(),
                        summarizeError(result.stderrUtf8()));
            }
        } catch (RuntimeException error) {
            LOG.warn("Error removing Docker sandbox container {}", containerId, error);
        }
    }

    private String reusableContainerName(String sessionHash) {
        return options.containerPrefix() + sessionHash.substring(0, NAME_HASH_HEX_LENGTH);
    }

    private String ephemeralContainerName(String sessionHash) {
        String suffix = Long.toHexString(ephemeralCounter.incrementAndGet());
        return options.containerPrefix() + sessionHash.substring(0, 24) + "-" + suffix;
    }

    /**
     * Hashes {@code (tenantId, userId, sessionId)} with length prefixes so delimiters or traversal
     * sequences inside hostile identifiers can never collide or leak into Docker container names.
     */
    static String sessionHash(SessionKey sessionKey) {
        Objects.requireNonNull(sessionKey, "sessionKey");
        String canonical = sessionKey.tenantId().length() + ":" + sessionKey.tenantId()
                + "|" + sessionKey.userId().length() + ":" + sessionKey.userId()
                + "|" + sessionKey.sessionId().length() + ":" + sessionKey.sessionId();
        return sha256Hex(canonical);
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 algorithm is unavailable", error);
        }
    }

    private static String summarizeError(String stderr) {
        if (stderr == null) {
            return "";
        }
        String trimmed = stderr.trim();
        return trimmed.length() > 512 ? trimmed.substring(0, 512) + "..." : trimmed;
    }
}
