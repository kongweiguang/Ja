/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.sandbox.docker;

import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.workspace.Workspace;
import io.github.kongweiguang.ja.agent.workspace.WorkspaceException;
import io.github.kongweiguang.ja.agent.workspace.WorkspacePolicy;
import io.github.kongweiguang.ja.agent.workspace.WorkspaceProvider;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.HashSet;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;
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
 * <p>Lifecycle coordination uses per-session locks for blocking Docker CLI calls paired with a tiny
 * in-memory state lock protecting cache membership, active handle reference counts, idle TTL, LRU
 * eviction, and taint tracking. Co-located instances are isolated by {@code ja.namespace} and
 * {@code ja.owner} labels; startup never deletes containers blindly across instances.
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
    private static final String LIST_FORMAT =
            "{{.ID}}\t{{.Names}}\t{{.Label \"ja.namespace\"}}\t{{.Label \"ja.owner\"}}\t{{.Label \"ja.session.hash\"}}\t{{.State}}";
    private static final int NAME_HASH_HEX_LENGTH = 32;
    private static final int INSTANCE_ID_LENGTH = 8;
    private static final int CONTAINER_ID_MAX_OUTPUT_BYTES = 4096;
    private static final Pattern SAFE_CONTAINER_ID = Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9_.-]{0,127}$");

    private final DockerSandboxOptions options;
    private final DockerCliRunner cliRunner;
    private final LongSupplier nanoClock;
    private final long idleTtlNanos;
    private final String providerInstanceId;
    private final String policyFingerprint;
    private final Object stateLock = new Object();
    private final Map<String, SessionLockSlot> sessionLocks = new HashMap<>();
    private final Map<String, ManagedEntry> reusableContainers = new LinkedHashMap<>();
    private final AtomicLong containerCounter = new AtomicLong();
    private final Set<String> pendingRemovals = new LinkedHashSet<>();
    private int creatingContainers;
    private int detachedActiveContainers;
    private volatile boolean closed;

    /** Creates a provider backed by {@link ProcessDockerCliRunner}. */
    public DockerWorkspaceProvider(DockerSandboxOptions options) {
        this(options, new ProcessDockerCliRunner());
    }

    /** Creates a provider backed by a caller-supplied {@link DockerCliRunner} (useful for tests). */
    public DockerWorkspaceProvider(DockerSandboxOptions options, DockerCliRunner cliRunner) {
        this(options, cliRunner, System::nanoTime);
    }

    /** Creates a provider with an injectable monotonic clock for deterministic TTL testing. */
    DockerWorkspaceProvider(
            DockerSandboxOptions options, DockerCliRunner cliRunner, LongSupplier nanoClock) {
        this.options = Objects.requireNonNull(options, "options");
        this.cliRunner = Objects.requireNonNull(cliRunner, "cliRunner");
        this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
        this.idleTtlNanos = safeToNanos(options.containerIdleTtl());
        this.providerInstanceId = newInstanceId();
        this.policyFingerprint = sha256Hex("v1|" + options.digest() + "|" + options.policy().fingerprint());
    }

    /** Returns the immutable sandbox options governing this provider. */
    public DockerSandboxOptions options() {
        return options;
    }

    /** Returns the {@link WorkspacePolicy} enforced by this provider. */
    @Override
    public WorkspacePolicy policy() {
        return options.policy();
    }

    /**
     * Returns the number of managed reusable containers currently tracked by this provider,
     * including entries being created, actively held, idle in the cache, detached while still
     * referenced by open handles, or awaiting confirmed removal.
     *
     * @return non-negative count of managed reusable containers
     */
    public int activeContainerCount() {
        synchronized (stateLock) {
            return managedContainerCountLocked();
        }
    }

    /** Returns the unique instance identifier embedded in owned container names and labels. */
    String providerInstanceId() {
        return providerInstanceId;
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
        Runnable onTaint;
        if (options.reuseContainer()) {
            ensureOpen();
            reapPendingRemovals();
            ManagedEntry entry = acquireReusableContainer(sessionHash, paramToken);
            containerId = entry.containerId;
            onClose = () -> releaseReusableHandle(entry);
            onTaint = () -> markContainerTainted(entry);
        } else {
            ensureOpen();
            reapPendingRemovals();
            String containerName = ephemeralContainerName(sessionHash);
            containerId = createContainer(containerName, sessionHash, paramToken, false);
            if (closed) {
                removeOrTrackPending(containerId);
                throw new IllegalStateException("DockerWorkspaceProvider is closed");
            }
            String ownedContainer = containerId;
            onClose = () -> removeOrTrackPending(ownedContainer);
            onTaint = () -> {
                // Ephemeral containers are always removed on handle close.
            };
        }

        DockerWorkspaceFiles files = new DockerWorkspaceFiles(containerId, options, cliRunner);
        DockerCommandExecutor commands = options.policy().allowCommands()
                ? new DockerCommandExecutor(containerId, options, cliRunner, onTaint)
                : null;
        return new DockerWorkspace(workspaceId, containerId, files, commands, onClose);
    }

    /**
     * Lists managed containers matching {@code ja.managed=true} and, when provided,
     * {@code ja.namespace=<namespaceFilter>}.
     *
     * <p>Provided as an explicit maintenance query so operators can inspect orphan containers
     * without blind startup deletion across co-located instances.
     */
    public List<ManagedContainerInfo> listManagedContainers(String namespaceFilter) {
        List<String> argv = new ArrayList<>();
        argv.add(options.dockerBinary());
        argv.add("ps");
        argv.add("-a");
        argv.add("--filter");
        argv.add("label=ja.managed=true");
        if (namespaceFilter != null) {
            String validatedNamespace = DockerSandboxOptions.validateNamespace(namespaceFilter);
            argv.add("--filter");
            argv.add("label=ja.namespace=" + validatedNamespace);
        }
        argv.add("--format");
        argv.add(LIST_FORMAT);

        DockerCliRunner.DockerCliResult result = cliRunner.run(
                argv,
                new byte[0],
                options.policy().commandTimeout(),
                options.policy().maxCommandOutputBytes(),
                CancellationToken.none());
        if (result.timedOut()) {
            throw WorkspaceException.commandTimeout("Timed out listing managed Docker sandbox containers", null);
        }
        if (result.exitCode() != 0) {
            throw WorkspaceException.ioFailure(
                    "Failed to list managed Docker sandbox containers (exitCode="
                            + result.exitCode() + "): " + summarizeError(result.stderrUtf8()),
                    null);
        }
        return parseManagedContainers(result.stdoutUtf8());
    }

    /**
     * Force-removes containers owned by {@code ownerId} strictly within this provider's configured
     * {@code namespace}.
     *
     * @return number of containers removed successfully
     */
    public int removeOwnedContainers(String ownerId) {
        String validatedOwner = DockerSandboxOptions.requireSafeCliToken(ownerId, "ownerId");
        List<String> argv = List.of(
                options.dockerBinary(),
                "ps",
                "-a",
                "-q",
                "--filter",
                "label=ja.managed=true",
                "--filter",
                "label=ja.namespace=" + options.namespace(),
                "--filter",
                "label=ja.owner=" + validatedOwner);

        DockerCliRunner.DockerCliResult result = cliRunner.run(
                argv,
                new byte[0],
                options.policy().commandTimeout(),
                options.policy().maxCommandOutputBytes(),
                CancellationToken.none());
        if (result.timedOut()) {
            throw WorkspaceException.commandTimeout(
                    "Timed out querying owned Docker sandbox containers for owner '" + validatedOwner + "'",
                    null);
        }
        if (result.exitCode() != 0) {
            throw WorkspaceException.ioFailure(
                    "Failed to query owned Docker sandbox containers for owner '" + validatedOwner
                            + "' (exitCode=" + result.exitCode() + "): " + summarizeError(result.stderrUtf8()),
                    null);
        }

        List<String> containerIds = parseContainerIds(result.stdoutUtf8());
        Set<String> removedIds = new HashSet<>();
        for (String containerId : containerIds) {
            if (removeContainerQuietly(containerId)) {
                removedIds.add(containerId);
            }
        }
        if (!removedIds.isEmpty()) {
            synchronized (stateLock) {
                pendingRemovals.removeAll(removedIds);
                if (validatedOwner.equals(providerInstanceId)) {
                    Iterator<ManagedEntry> iterator = reusableContainers.values().iterator();
                    while (iterator.hasNext()) {
                        ManagedEntry entry = iterator.next();
                        if (removedIds.contains(entry.containerId)) {
                            entry.tainted = true;
                            entry.removed = true;
                            iterator.remove();
                        }
                    }
                }
            }
        }
        return removedIds.size();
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

    /**
     * Destroys all cached reusable containers and retries any pending removals; best-effort cleanup
     * never throws checked errors.
     */
    @Override
    public void close() {
        List<String> toRemove;
        synchronized (stateLock) {
            if (!closed) {
                closed = true;
                for (ManagedEntry entry : reusableContainers.values()) {
                    entry.tainted = true;
                    if (!entry.removed) {
                        entry.removed = true;
                        pendingRemovals.add(entry.containerId);
                    }
                }
                reusableContainers.clear();
            }
            toRemove = List.copyOf(pendingRemovals);
        }
        removeAllAndReleaseCapacity(toRemove);
    }

    /**
     * Retries removal or absence confirmation for every tracked pending container outside
     * {@code stateLock}, freeing capacity only when deletion or absence is confirmed.
     */
    void reapPendingRemovals() {
        List<String> snapshot;
        synchronized (stateLock) {
            if (pendingRemovals.isEmpty()) {
                return;
            }
            snapshot = List.copyOf(pendingRemovals);
        }
        removeAllAndReleaseCapacity(snapshot);
    }

    /**
     * Acquires or creates a reusable container serialized strictly on {@code sessionHash} so slow
     * Docker calls for one session never block unrelated sessions.
     */
    private ManagedEntry acquireReusableContainer(String sessionHash, CancellationToken cancellation) {
        SessionLockSlot slot = lockSession(sessionHash);
        try {
            ManagedEntry candidate = null;
            List<String> pendingRemovals = new ArrayList<>();
            long now = nanoClock.getAsLong();

            synchronized (stateLock) {
                ensureOpen();
                ManagedEntry existing = reusableContainers.get(sessionHash);
                if (existing != null) {
                    if (existing.tainted) {
                        detachLocked(existing, pendingRemovals);
                    } else if (existing.activeHandles == 0 && isExpired(existing, now)) {
                        detachLocked(existing, pendingRemovals);
                    } else {
                        // Reserve the handle before releasing stateLock so concurrent eviction skips it.
                        existing.activeHandles++;
                        existing.lastUsedNanos = now;
                        candidate = existing;
                    }
                }
            }

            removeAllAndReleaseCapacity(pendingRemovals);

            if (candidate != null) {
                boolean running = isContainerRunning(candidate.containerId);
                List<String> staleRemovals = new ArrayList<>();
                boolean providerClosed = false;
                boolean reuse = false;
                synchronized (stateLock) {
                    if (closed) {
                        decrementActiveHandlesLocked(candidate);
                        if (candidate.activeHandles == 0) {
                            enqueueRemovalLocked(candidate, staleRemovals);
                        }
                        providerClosed = true;
                    } else if (running && !candidate.tainted) {
                        candidate.lastUsedNanos = nanoClock.getAsLong();
                        reuse = true;
                    } else {
                        decrementActiveHandlesLocked(candidate);
                        candidate.tainted = true;
                        detachLocked(candidate, staleRemovals);
                    }
                }
                removeAllAndReleaseCapacity(staleRemovals);
                if (providerClosed) {
                    throw new IllegalStateException("DockerWorkspaceProvider is closed");
                }
                if (reuse) {
                    return candidate;
                }
            }

            List<String> evicted = new ArrayList<>();
            boolean reserved = false;
            synchronized (stateLock) {
                ensureOpen();
                int maxContainers = options.maxReusableContainers();
                int targetSize = Math.max(0, availableReusableTargetLocked() - 1);
                collectIdleAndOverflowLocked(nanoClock.getAsLong(), evicted, targetSize);
                if (managedContainerCountLocked() < maxContainers) {
                    creatingContainers++;
                    reserved = true;
                }
            }
            removeAllAndReleaseCapacity(evicted);
            if (!reserved) {
                synchronized (stateLock) {
                    ensureOpen();
                    if (managedContainerCountLocked() < options.maxReusableContainers()) {
                        creatingContainers++;
                        reserved = true;
                    }
                }
            }
            if (!reserved) {
                throw WorkspaceException.limitExceeded(
                        "Docker reusable container capacity exhausted (maxReusableContainers="
                                + options.maxReusableContainers() + ")");
            }

            String containerName = reusableContainerName(sessionHash);
            String createdId = createContainer(containerName, sessionHash, cancellation, true);

            boolean removeCreated = false;
            ManagedEntry createdEntry;
            synchronized (stateLock) {
                creatingContainers = Math.max(0, creatingContainers - 1);
                if (closed) {
                    removeCreated = true;
                    pendingRemovals.add(createdId);
                    createdEntry = null;
                } else {
                    createdEntry = new ManagedEntry(sessionHash, createdId, nanoClock.getAsLong());
                    createdEntry.activeHandles = 1;
                    reusableContainers.put(sessionHash, createdEntry);
                }
            }
            if (removeCreated) {
                removeAllAndReleaseCapacity(List.of(createdId));
                throw new IllegalStateException("DockerWorkspaceProvider is closed");
            }
            return createdEntry;
        } finally {
            unlockSession(sessionHash, slot);
        }
    }

    /** Marks a reusable container tainted and detaches it so no subsequent acquire reuses it. */
    private void markContainerTainted(ManagedEntry entry) {
        synchronized (stateLock) {
            entry.tainted = true;
            if (reusableContainers.remove(entry.sessionHash, entry)
                    && entry.activeHandles > 0
                    && !entry.detachedActive) {
                entry.detachedActive = true;
                detachedActiveContainers++;
            }
        }
    }

    /** Releases one active handle reference and removes tainted, expired, or overflow idle containers. */
    private void releaseReusableHandle(ManagedEntry entry) {
        List<String> toRemove = new ArrayList<>();
        synchronized (stateLock) {
            long now = nanoClock.getAsLong();
            boolean expired = isExpired(entry, now);
            decrementActiveHandlesLocked(entry);
            entry.lastUsedNanos = now;
            if (entry.activeHandles == 0) {
                boolean detached = reusableContainers.get(entry.sessionHash) != entry;
                if (entry.tainted || closed || detached || expired) {
                    reusableContainers.remove(entry.sessionHash, entry);
                    enqueueRemovalLocked(entry, toRemove);
                }
            }
            collectIdleAndOverflowLocked(now, toRemove, availableReusableTargetLocked());
        }
        removeAllAndReleaseCapacity(toRemove);
    }

    /**
     * Collects expired, tainted, and least-recently-used idle containers while leaving every
     * actively referenced container untouched.
     */
    private void collectIdleAndOverflowLocked(long nowNanos, List<String> toRemove, int targetSize) {
        Iterator<ManagedEntry> iterator = reusableContainers.values().iterator();
        while (iterator.hasNext()) {
            ManagedEntry entry = iterator.next();
            if (entry.activeHandles == 0 && (entry.tainted || isExpired(entry, nowNanos))) {
                iterator.remove();
                enqueueRemovalLocked(entry, toRemove);
            }
        }
        while (reusableContainers.size() > targetSize) {
            ManagedEntry lru = null;
            for (ManagedEntry entry : reusableContainers.values()) {
                if (entry.activeHandles == 0
                        && (lru == null || (entry.lastUsedNanos - lru.lastUsedNanos) < 0L)) {
                    lru = entry;
                }
            }
            if (lru == null) {
                // Every remaining container has active handles; never evict a container in use.
                break;
            }
            reusableContainers.remove(lru.sessionHash, lru);
            enqueueRemovalLocked(lru, toRemove);
        }
    }

    /** Detaches an entry from the reusable cache while preserving capacity accounting until removed. */
    private void detachLocked(ManagedEntry entry, List<String> toRemove) {
        reusableContainers.remove(entry.sessionHash, entry);
        if (entry.activeHandles == 0) {
            if (entry.detachedActive) {
                entry.detachedActive = false;
                detachedActiveContainers = Math.max(0, detachedActiveContainers - 1);
            }
            enqueueRemovalLocked(entry, toRemove);
        } else if (!entry.detachedActive) {
            entry.detachedActive = true;
            detachedActiveContainers++;
        }
    }

    /** Decrements active handles and releases detached-active accounting when the last handle closes. */
    private void decrementActiveHandlesLocked(ManagedEntry entry) {
        entry.activeHandles = Math.max(0, entry.activeHandles - 1);
        if (entry.activeHandles == 0 && entry.detachedActive) {
            entry.detachedActive = false;
            detachedActiveContainers = Math.max(0, detachedActiveContainers - 1);
        }
    }

    /** Schedules one container ID for removal and reserves its slot until removal is confirmed. */
    private void enqueueRemovalLocked(ManagedEntry entry, List<String> toRemove) {
        if (!entry.removed) {
            entry.removed = true;
            pendingRemovals.add(entry.containerId);
            toRemove.add(entry.containerId);
        }
    }

    private int managedContainerCountLocked() {
        return reusableContainers.size()
                + creatingContainers
                + detachedActiveContainers
                + pendingRemovals.size();
    }

    private int availableReusableTargetLocked() {
        return Math.max(
                0,
                options.maxReusableContainers()
                        - creatingContainers
                        - detachedActiveContainers
                        - pendingRemovals.size());
    }

    private boolean isExpired(ManagedEntry entry, long nowNanos) {
        return (nowNanos - entry.lastUsedNanos) >= idleTtlNanos;
    }

    private SessionLockSlot lockSession(String sessionHash) {
        SessionLockSlot slot;
        synchronized (stateLock) {
            slot = sessionLocks.computeIfAbsent(sessionHash, ignored -> new SessionLockSlot());
            slot.waiters++;
        }
        slot.lock.lock();
        return slot;
    }

    private void unlockSession(String sessionHash, SessionLockSlot slot) {
        slot.lock.unlock();
        synchronized (stateLock) {
            slot.waiters--;
            if (slot.waiters == 0) {
                sessionLocks.remove(sessionHash, slot);
            }
        }
    }

    /** Checks live container state before reusing a cached ID so stopped containers are replaced. */
    private boolean isContainerRunning(String containerId) {
        try {
            List<String> argv = List.of(
                    options.dockerBinary(), "inspect", "-f", "{{.State.Running}}", containerId);
            DockerCliRunner.DockerCliResult result = cliRunner.run(
                    argv,
                    new byte[0],
                    options.policy().commandTimeout(),
                    CONTAINER_ID_MAX_OUTPUT_BYTES,
                    CancellationToken.none());
            return !result.timedOut()
                    && !result.truncated()
                    && result.exitCode() == 0
                    && "true".equals(result.stdoutUtf8().trim());
        } catch (RuntimeException error) {
            LOG.warn("Failed to inspect Docker sandbox container {} liveness", containerId, error);
            return false;
        }
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("DockerWorkspaceProvider is closed");
        }
    }

    /**
     * Launches a detached container with hardening flags, bounded tmpfs mounts in read-only mode,
     * resource caps, and namespace/owner/session labels.
     *
     * <p>The keep-alive script is a fixed POSIX literal with zero interpolated input so container
     * startup stays immune to shell injection across Alpine, Debian, and Ubuntu images. When
     * {@code reservedSlot} is {@code true}, the caller holds one {@code creatingContainers} slot
     * that remains held on normal return and is either released (confirmed absent or deterministic
     * failure) or atomically transferred into {@code pendingRemovals} (unconfirmed ambiguous failure)
     * before any exception propagates.
     */
    private String createContainer(
            String containerName,
            String sessionHash,
            CancellationToken cancellation,
            boolean reservedSlot) {
        DockerSecurityPolicy security = options.securityPolicy();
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
        argv.add("--cap-drop=ALL");
        argv.add("--security-opt=no-new-privileges:true");
        argv.add("--pids-limit=" + security.pidsLimit());
        argv.add("--workdir");
        argv.add(options.workspaceDir());
        if (security.readOnlyRootfs()) {
            argv.add("--read-only");
            argv.add("--tmpfs");
            argv.add(options.workspaceDir() + ":rw,nosuid,nodev,size=" + security.workspaceTmpfsBytes());
            argv.add("--tmpfs");
            argv.add("/tmp:rw,nosuid,nodev,size=" + security.temporaryDirectoryBytes());
        }
        if (security.containerUser() != null) {
            argv.add("--user");
            argv.add(security.containerUser());
        }
        for (Map.Entry<String, String> entry : options.env().entrySet()) {
            argv.add("--env");
            argv.add(entry.getKey() + "=" + entry.getValue());
        }
        argv.add("--label");
        argv.add("ja.managed=true");
        argv.add("--label");
        argv.add("ja.namespace=" + options.namespace());
        argv.add("--label");
        argv.add("ja.owner=" + providerInstanceId);
        argv.add("--label");
        argv.add("ja.session.hash=" + sessionHash);
        argv.add(options.image());
        argv.add("sh");
        argv.add("-c");
        argv.add(KEEP_ALIVE_SCRIPT);

        // containerName embeds providerInstanceId, so cleanup only ever targets this call's container.
        boolean returned = false;
        boolean accounted = false;
        try {
            DockerCliRunner.DockerCliResult result;
            try {
                result = cliRunner.run(
                        argv,
                        new byte[0],
                        options.policy().commandTimeout(),
                        CONTAINER_ID_MAX_OUTPUT_BYTES,
                        cancellation);
            } catch (RuntimeException error) {
                finishAmbiguousCreate(containerName, reservedSlot);
                accounted = true;
                throw error;
            }
            if (result.timedOut()) {
                finishAmbiguousCreate(containerName, reservedSlot);
                accounted = true;
                throw WorkspaceException.commandTimeout(
                        "Timed out creating Docker sandbox container '" + containerName + "'", null);
            }
            if (DockerCommandExecutor.isDaemonDisconnect(result)) {
                finishAmbiguousCreate(containerName, reservedSlot);
                accounted = true;
                throw WorkspaceException.ioFailure(
                        "Docker daemon connection lost while creating sandbox container '" + containerName
                                + "' (exitCode=" + result.exitCode() + "): "
                                + summarizeError(result.stderrUtf8()),
                        null);
            }
            if (result.exitCode() != 0) {
                releaseReservedSlot(reservedSlot);
                accounted = true;
                throw WorkspaceException.ioFailure(
                        "Failed to create Docker sandbox container '" + containerName
                                + "' (exitCode=" + result.exitCode() + "): "
                                + summarizeError(result.stderrUtf8()),
                        null);
            }
            if (result.truncated()) {
                finishAmbiguousCreate(containerName, reservedSlot);
                accounted = true;
                throw WorkspaceException.ioFailure(
                        "Docker returned truncated container ID output for '" + containerName + "'",
                        null);
            }
            String returnedId = result.stdoutUtf8().trim();
            if (returnedId.isEmpty()) {
                returned = true;
                return containerName;
            }
            if (!SAFE_CONTAINER_ID.matcher(returnedId).matches()) {
                finishAmbiguousCreate(containerName, reservedSlot);
                accounted = true;
                throw WorkspaceException.ioFailure(
                        "Docker returned an invalid container identifier for '" + containerName + "'",
                        null);
            }
            returned = true;
            return returnedId;
        } finally {
            if (!returned && !accounted) {
                releaseReservedSlot(reservedSlot);
            }
        }
    }

    /**
     * Attempts cleanup for an ambiguous {@code docker run} outside {@code stateLock} and keeps
     * {@code containerName} in {@code pendingRemovals} whenever removal or absence is unconfirmed.
     */
    private void finishAmbiguousCreate(String containerName, boolean reservedSlot) {
        boolean removed = removeContainerForCapacity(containerName);
        synchronized (stateLock) {
            if (reservedSlot) {
                creatingContainers = Math.max(0, creatingContainers - 1);
            }
            if (!removed) {
                pendingRemovals.add(containerName);
            }
        }
    }

    private void releaseReservedSlot(boolean reservedSlot) {
        if (reservedSlot) {
            synchronized (stateLock) {
                creatingContainers = Math.max(0, creatingContainers - 1);
            }
        }
    }

    /** Removes a container immediately or tracks it in {@code pendingRemovals} for later retry. */
    private void removeOrTrackPending(String containerId) {
        if (containerId == null || containerId.isBlank() || containerId.startsWith("-")) {
            return;
        }
        if (!removeContainerForCapacity(containerId)) {
            synchronized (stateLock) {
                pendingRemovals.add(containerId);
            }
        }
    }

    /** Removes queued containers and releases pending capacity only for confirmed removals or absence. */
    private void removeAllAndReleaseCapacity(List<String> containerIds) {
        if (containerIds.isEmpty()) {
            return;
        }
        List<String> confirmed = new ArrayList<>();
        for (String containerId : containerIds) {
            if (removeContainerForCapacity(containerId)) {
                confirmed.add(containerId);
            }
        }
        if (!confirmed.isEmpty()) {
            synchronized (stateLock) {
                pendingRemovals.removeAll(confirmed);
            }
        }
    }

    /** Removes a container forcefully; failures are logged without blocking other cleanups. */
    private boolean removeContainerQuietly(String containerId) {
        return removeContainerInternal(containerId, false);
    }

    /**
     * Removes a container for capacity reclamation, confirming removal on exit code {@code 0} or
     * when {@code docker rm -f} / {@code docker inspect} positively reports the container absent.
     */
    private boolean removeContainerForCapacity(String containerId) {
        return removeContainerInternal(containerId, true);
    }

    private boolean removeContainerInternal(String containerId, boolean allowAlreadyMissing) {
        if (containerId == null || containerId.isBlank() || containerId.startsWith("-")) {
            return false;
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
                String summary = summarizeError(result.stderrUtf8());
                LOG.warn(
                        "Failed to remove Docker sandbox container {} (exitCode={}, timedOut={}): {}",
                        containerId,
                        result.exitCode(),
                        result.timedOut(),
                        summary);
                if (!allowAlreadyMissing || result.timedOut()) {
                    return false;
                }
                return isMissingContainerMessage(result) || confirmAbsentByInspect(containerId);
            }
            return true;
        } catch (RuntimeException error) {
            LOG.warn("Error removing Docker sandbox container {}", containerId, error);
            return false;
        }
    }

    /** Positively confirms a container no longer exists via {@code docker inspect}. */
    private boolean confirmAbsentByInspect(String containerIdOrName) {
        try {
            List<String> argv = List.of(options.dockerBinary(), "inspect", containerIdOrName);
            DockerCliRunner.DockerCliResult result = cliRunner.run(
                    argv,
                    new byte[0],
                    options.policy().commandTimeout(),
                    CONTAINER_ID_MAX_OUTPUT_BYTES,
                    CancellationToken.none());
            return !result.timedOut()
                    && result.exitCode() != 0
                    && isMissingContainerMessage(result);
        } catch (RuntimeException error) {
            LOG.warn(
                    "Failed to inspect Docker sandbox container {} for absence confirmation",
                    containerIdOrName,
                    error);
            return false;
        }
    }

    private static boolean isMissingContainerMessage(DockerCliRunner.DockerCliResult result) {
        String stderr = result.stderrUtf8().toLowerCase(Locale.ROOT);
        if (stderr.contains("no such container") || stderr.contains("no such object")) {
            return true;
        }
        String stdout = result.stdoutUtf8().toLowerCase(Locale.ROOT);
        return stdout.contains("no such container") || stdout.contains("no such object");
    }

    private static List<ManagedContainerInfo> parseManagedContainers(String output) {
        List<ManagedContainerInfo> containers = new ArrayList<>();
        if (output == null || output.isBlank()) {
            return List.of();
        }
        for (String rawLine : output.split("\\R")) {
            if (rawLine.isBlank()) {
                continue;
            }
            String[] fields = rawLine.split("\t", -1);
            if (fields.length != 6) {
                throw WorkspaceException.ioFailure(
                        "Malformed docker ps output line for managed container listing", null);
            }
            String id = fields[0].trim();
            String name = fields[1].trim();
            String namespace = fields[2].trim();
            String owner = fields[3].trim();
            String hash = fields[4].trim();
            boolean running = "running".equalsIgnoreCase(fields[5].trim());
            containers.add(new ManagedContainerInfo(id, name, namespace, owner, hash, running));
        }
        return List.copyOf(containers);
    }

    private static List<String> parseContainerIds(String output) {
        List<String> ids = new ArrayList<>();
        if (output == null || output.isBlank()) {
            return List.of();
        }
        for (String rawLine : output.split("\\R")) {
            String trimmed = rawLine.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            if (!SAFE_CONTAINER_ID.matcher(trimmed).matches()) {
                throw WorkspaceException.ioFailure(
                        "Docker returned an invalid container identifier while querying owned containers",
                        null);
            }
            ids.add(trimmed);
        }
        return List.copyOf(ids);
    }

    /**
     * Builds a unique, provider-owned container name using a per-invocation counter so retried
     * creations after an ambiguous timeout never collide with a container awaiting cleanup.
     */
    private String reusableContainerName(String sessionHash) {
        String suffix = Long.toHexString(containerCounter.incrementAndGet());
        return options.containerPrefix()
                + providerInstanceId
                + "-"
                + sessionHash.substring(0, NAME_HASH_HEX_LENGTH)
                + "-"
                + suffix;
    }

    private String ephemeralContainerName(String sessionHash) {
        String suffix = Long.toHexString(containerCounter.incrementAndGet());
        return options.containerPrefix()
                + providerInstanceId
                + "-"
                + sessionHash.substring(0, 24)
                + "-"
                + suffix;
    }

    private static String newInstanceId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, INSTANCE_ID_LENGTH);
    }

    private static long safeToNanos(Duration duration) {
        try {
            return duration.toNanos();
        } catch (ArithmeticException overflow) {
            return Long.MAX_VALUE;
        }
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

    /** Encodes with strict UTF-8 reporting so malformed surrogates cannot collapse distinct keys. */
    private static String sha256Hex(String value) {
        try {
            ByteBuffer encoded = StandardCharsets.UTF_8.newEncoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .encode(CharBuffer.wrap(value));
            byte[] bytes = new byte[encoded.remaining()];
            encoded.get(bytes);
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(bytes));
        } catch (CharacterCodingException error) {
            throw new IllegalArgumentException("Identifier contains invalid UTF-16 sequence", error);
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

    private static final class SessionLockSlot {
        private final ReentrantLock lock = new ReentrantLock();
        private int waiters;
    }

    private static final class ManagedEntry {
        private final String sessionHash;
        private final String containerId;
        private int activeHandles;
        private long lastUsedNanos;
        private boolean tainted;
        private boolean removed;
        private boolean detachedActive;

        private ManagedEntry(String sessionHash, String containerId, long nowNanos) {
            this.sessionHash = sessionHash;
            this.containerId = containerId;
            this.lastUsedNanos = nowNanos;
        }
    }
}
