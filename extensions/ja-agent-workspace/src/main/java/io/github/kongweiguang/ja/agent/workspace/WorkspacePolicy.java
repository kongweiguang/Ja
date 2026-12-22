/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.workspace;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Objects;

/**
 * Immutable resource and capability policy enforced across workspace files and command execution.
 *
 * <p>{@link #allowCommands()} defaults to {@code false} so hosts must explicitly opt into shell-free
 * process execution. {@link #fingerprint()} hashes every policy field deterministically so approval
 * preflight detects policy drift before resuming suspended tool calls.
 *
 * @author kongweiguang
 * @param maxReadBytes maximum bytes allowed per {@code read} call
 * @param maxWriteBytes maximum bytes allowed per {@code write} call
 * @param maxListEntries maximum entries returned per {@code list} call
 * @param allowCommands whether command execution tools and executors are enabled
 * @param commandTimeout default timeout applied when a command request omits one
 * @param maxCommandOutputBytes maximum bytes captured per output stream (stdout and stderr)
 * @param maxScannedEntries maximum raw directory entries inspected per {@code list} call before stopping early
 */
public record WorkspacePolicy(
        long maxReadBytes,
        long maxWriteBytes,
        int maxListEntries,
        boolean allowCommands,
        Duration commandTimeout,
        int maxCommandOutputBytes,
        int maxScannedEntries) {
    public static final long DEFAULT_MAX_READ_BYTES = 1024L * 1024L;
    public static final long DEFAULT_MAX_WRITE_BYTES = 1024L * 1024L;
    public static final int DEFAULT_MAX_LIST_ENTRIES = 500;
    public static final boolean DEFAULT_ALLOW_COMMANDS = false;
    public static final Duration DEFAULT_COMMAND_TIMEOUT = Duration.ofSeconds(30L);
    public static final int DEFAULT_MAX_COMMAND_OUTPUT_BYTES = 256 * 1024;
    public static final int DEFAULT_MAX_SCANNED_ENTRIES = 10_000;

    /** Backward-compatible constructor applying {@link #DEFAULT_MAX_SCANNED_ENTRIES}. */
    public WorkspacePolicy(
            long maxReadBytes,
            long maxWriteBytes,
            int maxListEntries,
            boolean allowCommands,
            Duration commandTimeout,
            int maxCommandOutputBytes) {
        this(
                maxReadBytes,
                maxWriteBytes,
                maxListEntries,
                allowCommands,
                commandTimeout,
                maxCommandOutputBytes,
                DEFAULT_MAX_SCANNED_ENTRIES);
    }

    /** Rejects zero or negative limits so runtime checks never silently disable bounds. */
    public WorkspacePolicy {
        if (maxReadBytes <= 0L) {
            throw new IllegalArgumentException("maxReadBytes must be positive");
        }
        if (maxWriteBytes <= 0L) {
            throw new IllegalArgumentException("maxWriteBytes must be positive");
        }
        if (maxListEntries <= 0) {
            throw new IllegalArgumentException("maxListEntries must be positive");
        }
        Objects.requireNonNull(commandTimeout, "commandTimeout");
        if (commandTimeout.isZero() || commandTimeout.isNegative()) {
            throw new IllegalArgumentException("commandTimeout must be positive");
        }
        if (maxCommandOutputBytes <= 0) {
            throw new IllegalArgumentException("maxCommandOutputBytes must be positive");
        }
        if (maxScannedEntries <= 0) {
            throw new IllegalArgumentException("maxScannedEntries must be positive");
        }
    }

    /** Returns conservative defaults with bounded I/O limits and command execution disabled. */
    public static WorkspacePolicy defaults() {
        return new WorkspacePolicy(
                DEFAULT_MAX_READ_BYTES,
                DEFAULT_MAX_WRITE_BYTES,
                DEFAULT_MAX_LIST_ENTRIES,
                DEFAULT_ALLOW_COMMANDS,
                DEFAULT_COMMAND_TIMEOUT,
                DEFAULT_MAX_COMMAND_OUTPUT_BYTES,
                DEFAULT_MAX_SCANNED_ENTRIES);
    }

    /** Creates a builder initialized with {@link #defaults()}. */
    public static Builder builder() {
        return new Builder();
    }

    /** Creates a builder initialized from this immutable policy snapshot. */
    public Builder toBuilder() {
        return new Builder()
                .maxReadBytes(maxReadBytes)
                .maxWriteBytes(maxWriteBytes)
                .maxListEntries(maxListEntries)
                .allowCommands(allowCommands)
                .commandTimeout(commandTimeout)
                .maxCommandOutputBytes(maxCommandOutputBytes)
                .maxScannedEntries(maxScannedEntries);
    }

    /**
     * Returns a stable SHA-256 hex digest covering every policy field.
     *
     * <p>Included by {@link WorkspaceProvider#policyFingerprint()} so changing read/write limits,
     * timeouts, or command enablement invalidates approval snapshots created under prior policy.
     */
    public String fingerprint() {
        String canonical = "v1|r=" + maxReadBytes
                + "|w=" + maxWriteBytes
                + "|l=" + maxListEntries
                + "|c=" + allowCommands
                + "|t=" + commandTimeout.toSeconds() + "." + commandTimeout.getNano()
                + "|o=" + maxCommandOutputBytes
                + "|s=" + maxScannedEntries;
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 algorithm is unavailable", error);
        }
    }

    /**
     * Builder for {@link WorkspacePolicy}.
     *
     * @author kongweiguang
     */
    public static final class Builder {
        private long maxReadBytes = DEFAULT_MAX_READ_BYTES;
        private long maxWriteBytes = DEFAULT_MAX_WRITE_BYTES;
        private int maxListEntries = DEFAULT_MAX_LIST_ENTRIES;
        private boolean allowCommands = DEFAULT_ALLOW_COMMANDS;
        private Duration commandTimeout = DEFAULT_COMMAND_TIMEOUT;
        private int maxCommandOutputBytes = DEFAULT_MAX_COMMAND_OUTPUT_BYTES;
        private int maxScannedEntries = DEFAULT_MAX_SCANNED_ENTRIES;

        private Builder() {
        }

        /** Sets the maximum readable payload size in bytes. */
        public Builder maxReadBytes(long value) {
            maxReadBytes = value;
            return this;
        }

        /** Sets the maximum writable payload size in bytes. */
        public Builder maxWriteBytes(long value) {
            maxWriteBytes = value;
            return this;
        }

        /** Sets the maximum number of directory entries returned per listing. */
        public Builder maxListEntries(int value) {
            maxListEntries = value;
            return this;
        }

        /** Enables or disables structured command execution. */
        public Builder allowCommands(boolean value) {
            allowCommands = value;
            return this;
        }

        /** Sets the default timeout applied to commands lacking an explicit timeout. */
        public Builder commandTimeout(Duration value) {
            commandTimeout = value;
            return this;
        }

        /** Sets the maximum captured bytes per output stream (stdout and stderr). */
        public Builder maxCommandOutputBytes(int value) {
            maxCommandOutputBytes = value;
            return this;
        }

        /** Sets the maximum raw directory entries inspected per {@code list} call. */
        public Builder maxScannedEntries(int value) {
            maxScannedEntries = value;
            return this;
        }

        /** Builds an immutable validated policy snapshot. */
        public WorkspacePolicy build() {
            return new WorkspacePolicy(
                    maxReadBytes,
                    maxWriteBytes,
                    maxListEntries,
                    allowCommands,
                    commandTimeout,
                    maxCommandOutputBytes,
                    maxScannedEntries);
        }
    }
}
