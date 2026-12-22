/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.sandbox.docker;

import io.github.kongweiguang.ja.agent.workspace.WorkspacePolicy;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * Immutable configuration governing container creation, resource limits, and workspace policy.
 *
 * <p>Conservative defaults disable container networking ({@code networkMode="none"}), cap CPU and
 * memory ({@code 1} CPU, {@code 512m}), and enable workspace command execution inside the isolated
 * container. Every CLI-bound field rejects NUL bytes and leading dashes to block Docker option
 * injection before any process is started.
 *
 * <p><strong>Boundary:</strong> Options apply strictly to containers managed by
 * {@link DockerWorkspaceProvider}. Host JVM {@code @JaTool} methods remain inside the host process.
 *
 * @author kongweiguang
 */
public final class DockerSandboxOptions {
    public static final String DEFAULT_DOCKER_BINARY = "docker";
    public static final String DEFAULT_WORKSPACE_DIR = "/workspace";
    public static final String DEFAULT_NETWORK_MODE = "none";
    public static final String DEFAULT_CPUS = "1";
    public static final String DEFAULT_MEMORY = "512m";
    public static final boolean DEFAULT_READ_ONLY_ROOTFS = DockerSecurityPolicy.DEFAULT_READ_ONLY_ROOTFS;
    public static final boolean DEFAULT_REUSE_CONTAINER = true;
    public static final String DEFAULT_CONTAINER_PREFIX = "ja-sandbox-";
    public static final String DEFAULT_NAMESPACE = "default";
    public static final int DEFAULT_MAX_REUSABLE_CONTAINERS = 64;
    public static final Duration DEFAULT_CONTAINER_IDLE_TTL = Duration.ofMinutes(30L);

    private static final Pattern CONTAINER_PREFIX_PATTERN = Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9_.-]{0,30}$");
    private static final Pattern NAMESPACE_PATTERN = Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9_.-]{0,62}$");
    private static final Pattern CPU_PATTERN = Pattern.compile("^[0-9]+(\\.[0-9]+)?$");
    private static final Pattern MEMORY_PATTERN = Pattern.compile("^[1-9][0-9]*[bBkKmMgG]?$");
    private static final Pattern ENV_KEY_PATTERN = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*$");

    private final String dockerBinary;
    private final String image;
    private final String workspaceDir;
    private final String networkMode;
    private final String cpus;
    private final String memory;
    private final DockerSecurityPolicy securityPolicy;
    private final boolean reuseContainer;
    private final String containerPrefix;
    private final String namespace;
    private final int maxReusableContainers;
    private final Duration containerIdleTtl;
    private final Map<String, String> env;
    private final WorkspacePolicy policy;
    private final String digest;

    private DockerSandboxOptions(Builder builder) {
        this.dockerBinary = requireSafeCliToken(builder.dockerBinary, "dockerBinary");
        this.image = requireSafeCliToken(builder.image, "image");
        this.workspaceDir = validateWorkspaceDir(builder.workspaceDir);
        this.networkMode = requireSafeCliToken(builder.networkMode, "networkMode");
        this.cpus = validateCpus(builder.cpus);
        this.memory = validateMemory(builder.memory);
        this.securityPolicy = Objects.requireNonNull(builder.securityPolicy, "securityPolicy");
        this.reuseContainer = builder.reuseContainer;
        this.containerPrefix = validateContainerPrefix(builder.containerPrefix);
        this.namespace = validateNamespace(builder.namespace);
        if (builder.maxReusableContainers <= 0) {
            throw new IllegalArgumentException("maxReusableContainers must be positive");
        }
        this.maxReusableContainers = builder.maxReusableContainers;
        Objects.requireNonNull(builder.containerIdleTtl, "containerIdleTtl");
        if (builder.containerIdleTtl.isZero() || builder.containerIdleTtl.isNegative()) {
            throw new IllegalArgumentException("containerIdleTtl must be positive");
        }
        this.containerIdleTtl = builder.containerIdleTtl;
        this.env = freezeEnv(builder.env);
        this.policy = Objects.requireNonNull(builder.policy, "policy");
        this.digest = computeDigest();
    }

    /** Creates a builder initialized with secure defaults for the given required {@code image}. */
    public static Builder builder(String image) {
        return new Builder(image);
    }

    /** Returns a builder initialized with every field from this immutable snapshot. */
    public Builder toBuilder() {
        return new Builder(image)
                .dockerBinary(dockerBinary)
                .workspaceDir(workspaceDir)
                .networkMode(networkMode)
                .cpus(cpus)
                .memory(memory)
                .securityPolicy(securityPolicy)
                .reuseContainer(reuseContainer)
                .containerPrefix(containerPrefix)
                .namespace(namespace)
                .maxReusableContainers(maxReusableContainers)
                .containerIdleTtl(containerIdleTtl)
                .env(env)
                .policy(policy);
    }

    /** Returns the Docker CLI executable name or path. */
    public String dockerBinary() {
        return dockerBinary;
    }

    /** Returns the container image reference. */
    public String image() {
        return image;
    }

    /** Returns the normalized absolute POSIX workspace directory inside the container. */
    public String workspaceDir() {
        return workspaceDir;
    }

    /** Returns the Docker {@code --network} mode (defaults to {@code "none"}). */
    public String networkMode() {
        return networkMode;
    }

    /** Returns the Docker {@code --cpus} limit. */
    public String cpus() {
        return cpus;
    }

    /** Returns the Docker {@code --memory} limit. */
    public String memory() {
        return memory;
    }

    /** Returns the container hardening policy applied when launching containers. */
    public DockerSecurityPolicy securityPolicy() {
        return securityPolicy;
    }

    /** Returns whether the container root filesystem is mounted {@code --read-only}. */
    public boolean readOnlyRootfs() {
        return securityPolicy.readOnlyRootfs();
    }

    /** Returns whether session containers are reused until provider close or destroyed per handle. */
    public boolean reuseContainer() {
        return reuseContainer;
    }

    /** Returns the validated prefix prepended to hashed container names. */
    public String containerPrefix() {
        return containerPrefix;
    }

    /** Returns the optional container {@code --user} specifier, or {@code null} for image default. */
    public String containerUser() {
        return securityPolicy.containerUser();
    }

    /** Returns the logical namespace written to the {@code ja.namespace} container label. */
    public String namespace() {
        return namespace;
    }

    /** Returns the maximum number of idle reusable containers retained in the cache. */
    public int maxReusableContainers() {
        return maxReusableContainers;
    }

    /** Returns the idle TTL after which unused reusable containers are eligible for eviction. */
    public Duration containerIdleTtl() {
        return containerIdleTtl;
    }

    /** Returns an immutable, sorted snapshot of environment variables injected on container creation. */
    public Map<String, String> env() {
        return Map.copyOf(env);
    }

    /** Returns the {@link WorkspacePolicy} enforced on files and commands. */
    public WorkspacePolicy policy() {
        return policy;
    }

    /**
     * Returns a deterministic SHA-256 hex digest covering every option and policy field.
     *
     * <p>Length-prefixing every token guarantees distinct configurations can never produce an
     * identical canonical string through delimiter injection.
     */
    public String digest() {
        return digest;
    }

    private String computeDigest() {
        StringBuilder canonical = new StringBuilder("v1");
        appendField(canonical, "bin", dockerBinary);
        appendField(canonical, "img", image);
        appendField(canonical, "dir", workspaceDir);
        appendField(canonical, "net", networkMode);
        appendField(canonical, "cpu", cpus);
        appendField(canonical, "mem", memory);
        appendField(canonical, "ro", Boolean.toString(securityPolicy.readOnlyRootfs()));
        appendField(canonical, "reuse", Boolean.toString(reuseContainer));
        appendField(canonical, "pfx", containerPrefix);
        appendField(canonical, "usr", securityPolicy.containerUser() == null ? "" : securityPolicy.containerUser());
        appendField(canonical, "pids", Integer.toString(securityPolicy.pidsLimit()));
        appendField(canonical, "wsTmpfs", Long.toString(securityPolicy.workspaceTmpfsBytes()));
        appendField(canonical, "tmpTmpfs", Long.toString(securityPolicy.temporaryDirectoryBytes()));
        appendField(canonical, "ns", namespace);
        appendField(canonical, "maxReuse", Integer.toString(maxReusableContainers));
        appendField(canonical, "idleTtl", containerIdleTtl.toSeconds() + "." + containerIdleTtl.getNano());
        appendField(canonical, "envCount", Integer.toString(env.size()));
        for (Map.Entry<String, String> entry : env.entrySet()) {
            appendField(canonical, "ek", entry.getKey());
            appendField(canonical, "ev", entry.getValue());
        }
        appendField(canonical, "pol", policy.fingerprint());
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(
                    sha.digest(canonical.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 algorithm is unavailable", error);
        }
    }

    private static void appendField(StringBuilder out, String key, String value) {
        out.append('|').append(key).append('=').append(value.length()).append(':').append(value);
    }

    /** Rejects null, blank, NUL-containing, or leading-dash tokens to prevent CLI option injection. */
    static String requireSafeCliToken(String value, String fieldName) {
        Objects.requireNonNull(value, fieldName);
        if (value.isBlank()) {
            throw new IllegalArgumentException(fieldName + " cannot be blank");
        }
        if (value.indexOf('\0') >= 0) {
            throw new IllegalArgumentException(fieldName + " cannot contain NUL byte");
        }
        if (!value.equals(value.trim())) {
            throw new IllegalArgumentException(fieldName + " cannot have leading or trailing whitespace");
        }
        if (value.startsWith("-")) {
            throw new IllegalArgumentException(fieldName + " cannot start with '-': option injection rejected");
        }
        return value;
    }

    /** Ensures {@code workspaceDir} is a normalized, non-root absolute POSIX path without traversal. */
    private static String validateWorkspaceDir(String value) {
        String checked = requireSafeCliToken(value, "workspaceDir");
        if (checked.indexOf('\\') >= 0) {
            throw new IllegalArgumentException("workspaceDir cannot contain backslashes");
        }
        if (!checked.startsWith("/")) {
            throw new IllegalArgumentException("workspaceDir must be an absolute POSIX path starting with '/'");
        }
        if (checked.indexOf(':') >= 0) {
            throw new IllegalArgumentException("workspaceDir cannot contain ':'");
        }
        String normalized = checked;
        while (normalized.length() > 1 && normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        if ("/".equals(normalized)) {
            throw new IllegalArgumentException("workspaceDir cannot be container root '/'");
        }
        String[] parts = normalized.split("/", -1);
        for (int i = 1; i < parts.length; i++) {
            String segment = parts[i];
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
                throw new IllegalArgumentException(
                        "workspaceDir must be normalized without '.', '..', or empty segments: " + value);
            }
        }
        return normalized;
    }

    /** Accepts positive integer or decimal CPU quotas without shell or option syntax. */
    private static String validateCpus(String value) {
        String checked = requireSafeCliToken(value, "cpus");
        if (!CPU_PATTERN.matcher(checked).matches()) {
            throw new IllegalArgumentException("cpus must be a positive decimal number: " + checked);
        }
        double parsed = Double.parseDouble(checked);
        if (parsed <= 0.0) {
            throw new IllegalArgumentException("cpus must be greater than zero: " + checked);
        }
        return checked;
    }

    /** Accepts positive Docker memory limits such as {@code 256m}, {@code 1g}, or raw bytes. */
    private static String validateMemory(String value) {
        String checked = requireSafeCliToken(value, "memory");
        if (!MEMORY_PATTERN.matcher(checked).matches()) {
            throw new IllegalArgumentException("memory must be a positive Docker size (e.g. 512m, 1g): " + checked);
        }
        return checked;
    }

    /** Restricts container name prefixes to safe DNS/Docker characters and bounded length. */
    private static String validateContainerPrefix(String value) {
        String checked = requireSafeCliToken(value, "containerPrefix");
        if (!CONTAINER_PREFIX_PATTERN.matcher(checked).matches()) {
            throw new IllegalArgumentException(
                    "containerPrefix must match " + CONTAINER_PREFIX_PATTERN.pattern() + ": " + checked);
        }
        return checked;
    }

    /** Validates namespace labels so Docker filter/label arguments remain injection-safe. */
    static String validateNamespace(String value) {
        String checked = requireSafeCliToken(value, "namespace");
        if (!NAMESPACE_PATTERN.matcher(checked).matches()) {
            throw new IllegalArgumentException(
                    "namespace must match " + NAMESPACE_PATTERN.pattern() + ": " + checked);
        }
        return checked;
    }

    /** Validates and sorts environment variables so container arguments and digests are deterministic. */
    private static Map<String, String> freezeEnv(Map<String, String> raw) {
        Objects.requireNonNull(raw, "env");
        if (raw.isEmpty()) {
            return Map.of();
        }
        Map<String, String> sorted = new TreeMap<>();
        for (Map.Entry<String, String> entry : raw.entrySet()) {
            String key = Objects.requireNonNull(entry.getKey(), "env key");
            String val = Objects.requireNonNull(entry.getValue(), "env value for key " + key);
            if (!ENV_KEY_PATTERN.matcher(key).matches()) {
                throw new IllegalArgumentException("Invalid environment variable name: " + key);
            }
            if (val.indexOf('\0') >= 0) {
                throw new IllegalArgumentException("Environment variable value cannot contain NUL byte: " + key);
            }
            sorted.put(key, val);
        }
        return Collections.unmodifiableMap(sorted);
    }

    /** Returns value-based equality across every option and policy field. */
    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof DockerSandboxOptions that)) {
            return false;
        }
        return reuseContainer == that.reuseContainer
                && maxReusableContainers == that.maxReusableContainers
                && dockerBinary.equals(that.dockerBinary)
                && image.equals(that.image)
                && workspaceDir.equals(that.workspaceDir)
                && networkMode.equals(that.networkMode)
                && cpus.equals(that.cpus)
                && memory.equals(that.memory)
                && securityPolicy.equals(that.securityPolicy)
                && containerPrefix.equals(that.containerPrefix)
                && namespace.equals(that.namespace)
                && containerIdleTtl.equals(that.containerIdleTtl)
                && env.equals(that.env)
                && policy.equals(that.policy);
    }

    /** Returns hash code matching {@link #equals(Object)}. */
    @Override
    public int hashCode() {
        return Objects.hash(
                dockerBinary,
                image,
                workspaceDir,
                networkMode,
                cpus,
                memory,
                securityPolicy,
                reuseContainer,
                containerPrefix,
                namespace,
                maxReusableContainers,
                containerIdleTtl,
                env,
                policy);
    }

    /** Summarizes options without printing environment variable values that may carry secrets. */
    @Override
    public String toString() {
        return "DockerSandboxOptions[image=" + image
                + ", workspaceDir=" + workspaceDir
                + ", networkMode=" + networkMode
                + ", cpus=" + cpus
                + ", memory=" + memory
                + ", readOnlyRootfs=" + securityPolicy.readOnlyRootfs()
                + ", pidsLimit=" + securityPolicy.pidsLimit()
                + ", namespace=" + namespace
                + ", reuseContainer=" + reuseContainer
                + ", maxReusableContainers=" + maxReusableContainers
                + ", containerIdleTtl=" + containerIdleTtl
                + ", envKeys=" + env.keySet() + "]";
    }

    /**
     * Mutable builder for {@link DockerSandboxOptions}.
     *
     * @author kongweiguang
     */
    public static final class Builder {
        private String dockerBinary = DEFAULT_DOCKER_BINARY;
        private String image;
        private String workspaceDir = DEFAULT_WORKSPACE_DIR;
        private String networkMode = DEFAULT_NETWORK_MODE;
        private String cpus = DEFAULT_CPUS;
        private String memory = DEFAULT_MEMORY;
        private DockerSecurityPolicy securityPolicy = DockerSecurityPolicy.defaults();
        private boolean reuseContainer = DEFAULT_REUSE_CONTAINER;
        private String containerPrefix = DEFAULT_CONTAINER_PREFIX;
        private String namespace = DEFAULT_NAMESPACE;
        private int maxReusableContainers = DEFAULT_MAX_REUSABLE_CONTAINERS;
        private Duration containerIdleTtl = DEFAULT_CONTAINER_IDLE_TTL;
        private Map<String, String> env = new LinkedHashMap<>();
        private WorkspacePolicy policy = WorkspacePolicy.builder().allowCommands(true).build();

        private Builder(String image) {
            this.image = image;
        }

        /** Sets the Docker CLI executable name or path. */
        public Builder dockerBinary(String value) {
            this.dockerBinary = value;
            return this;
        }

        /** Sets the container image reference. */
        public Builder image(String value) {
            this.image = value;
            return this;
        }

        /** Sets the normalized absolute POSIX workspace directory inside containers. */
        public Builder workspaceDir(String value) {
            this.workspaceDir = value;
            return this;
        }

        /** Sets the Docker {@code --network} mode (defaults to {@code "none"}). */
        public Builder networkMode(String value) {
            this.networkMode = value;
            return this;
        }

        /** Sets the Docker {@code --cpus} resource limit. */
        public Builder cpus(String value) {
            this.cpus = value;
            return this;
        }

        /** Sets the Docker {@code --memory} resource limit. */
        public Builder memory(String value) {
            this.memory = value;
            return this;
        }

        /** Sets the container hardening policy applied when launching containers. */
        public Builder securityPolicy(DockerSecurityPolicy value) {
            this.securityPolicy = Objects.requireNonNull(value, "securityPolicy");
            return this;
        }

        /** Controls whether the container root filesystem is mounted read-only. */
        public Builder readOnlyRootfs(boolean value) {
            this.securityPolicy = this.securityPolicy.withReadOnlyRootfs(value);
            return this;
        }

        /** Controls whether containers are reused per session or removed on handle close. */
        public Builder reuseContainer(boolean value) {
            this.reuseContainer = value;
            return this;
        }

        /** Sets the prefix prepended to hashed container names. */
        public Builder containerPrefix(String value) {
            this.containerPrefix = value;
            return this;
        }

        /** Sets an optional {@code --user} specifier for container processes. */
        public Builder containerUser(String value) {
            this.securityPolicy = this.securityPolicy.withContainerUser(value);
            return this;
        }

        /** Sets the logical namespace written to the {@code ja.namespace} container label. */
        public Builder namespace(String value) {
            this.namespace = value;
            return this;
        }

        /** Sets the maximum number of idle reusable containers retained in the cache. */
        public Builder maxReusableContainers(int value) {
            this.maxReusableContainers = value;
            return this;
        }

        /** Sets the idle TTL after which unused reusable containers are eligible for eviction. */
        public Builder containerIdleTtl(Duration value) {
            this.containerIdleTtl = value;
            return this;
        }

        /** Replaces environment variables injected at container creation. */
        public Builder env(Map<String, String> value) {
            Objects.requireNonNull(value, "env");
            this.env = new LinkedHashMap<>(value);
            return this;
        }

        /** Adds or overwrites a single environment variable injected at container creation. */
        public Builder putEnv(String key, String value) {
            this.env.put(key, value);
            return this;
        }

        /** Sets the workspace policy enforced on files and commands. */
        public Builder policy(WorkspacePolicy value) {
            this.policy = value;
            return this;
        }

        /** Validates and constructs an immutable {@link DockerSandboxOptions} snapshot. */
        public DockerSandboxOptions build() {
            return new DockerSandboxOptions(this);
        }
    }
}
