/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.sandbox.docker;

import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Minimal process-execution port used to invoke the {@code docker} CLI without a heavy SDK.
 *
 * <p>Implementations must execute {@code argv} directly without shell interpolation, bound captured
 * stdout/stderr buffers, enforce timeouts, and terminate the subprocess when {@code cancellation}
 * fires. Separating this port keeps container lifecycle, file confinement, and error-mapping logic
 * deterministically unit-testable with a fake runner.
 *
 * @author kongweiguang
 */
@FunctionalInterface
public interface DockerCliRunner {
    /** Executes one structured {@code docker} CLI invocation with optional raw stdin bytes. */
    DockerCliResult run(
            List<String> argv,
            byte[] stdin,
            Duration timeout,
            int maxOutputBytes,
            CancellationToken cancellation);

    /**
     * Immutable captured outcome of one {@code docker} CLI invocation.
     *
     * <p>Both stdout and stderr byte arrays are defensively cloned on entry and exit so callers
     * cannot mutate captured output across adapter boundaries.
     *
     * @author kongweiguang
     * @param exitCode process exit code ({@code -1} when terminated without an exit status)
     * @param stdout captured standard output bytes (possibly truncated)
     * @param stderr captured standard error bytes (possibly truncated)
     * @param timedOut whether the invocation exceeded its timeout and was terminated
     * @param truncated whether either output stream exceeded {@code maxOutputBytes}
     * @param duration monotonic elapsed invocation duration
     * @param stdinError error summary when writing stdin failed, or {@code null} on clean write
     */
    record DockerCliResult(
            int exitCode,
            byte[] stdout,
            byte[] stderr,
            boolean timedOut,
            boolean truncated,
            Duration duration,
            String stdinError) {
        /** Backward-compatible constructor for invocations without stdin write errors. */
        public DockerCliResult(
                int exitCode,
                byte[] stdout,
                byte[] stderr,
                boolean timedOut,
                boolean truncated,
                Duration duration) {
            this(exitCode, stdout, stderr, timedOut, truncated, duration, null);
        }

        /** Defensively clones byte buffers and rejects negative durations. */
        public DockerCliResult {
            stdout = stdout == null ? new byte[0] : stdout.clone();
            stderr = stderr == null ? new byte[0] : stderr.clone();
            Objects.requireNonNull(duration, "duration");
            if (duration.isNegative()) {
                throw new IllegalArgumentException("duration cannot be negative");
            }
        }

        /** Returns whether writing the optional stdin payload encountered an I/O failure. */
        public boolean hasStdinError() {
            return stdinError != null;
        }

        /** Returns a defensive copy of captured stdout bytes. */
        @Override
        public byte[] stdout() {
            return stdout.clone();
        }

        /** Returns a defensive copy of captured stderr bytes. */
        @Override
        public byte[] stderr() {
            return stderr.clone();
        }

        /** Decodes captured stdout bytes explicitly as UTF-8 text. */
        public String stdoutUtf8() {
            return new String(stdout, StandardCharsets.UTF_8);
        }

        /** Decodes captured stderr bytes explicitly as UTF-8 text. */
        public String stderrUtf8() {
            return new String(stderr, StandardCharsets.UTF_8);
        }

        /** Uses content-based array equality rather than reference identity. */
        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            if (!(other instanceof DockerCliResult that)) {
                return false;
            }
            return exitCode == that.exitCode
                    && timedOut == that.timedOut
                    && truncated == that.truncated
                    && Arrays.equals(stdout, that.stdout)
                    && Arrays.equals(stderr, that.stderr)
                    && duration.equals(that.duration)
                    && Objects.equals(stdinError, that.stdinError);
        }

        /** Uses content-based hashing matching {@link #equals(Object)}. */
        @Override
        public int hashCode() {
            int result = Integer.hashCode(exitCode);
            result = 31 * result + Arrays.hashCode(stdout);
            result = 31 * result + Arrays.hashCode(stderr);
            result = 31 * result + Boolean.hashCode(timedOut);
            result = 31 * result + Boolean.hashCode(truncated);
            result = 31 * result + duration.hashCode();
            result = 31 * result + Objects.hashCode(stdinError);
            return result;
        }

        /** Summarizes exit state and byte counts without dumping potentially sensitive payloads. */
        @Override
        public String toString() {
            return "DockerCliResult[exitCode=" + exitCode
                    + ", stdoutBytes=" + stdout.length
                    + ", stderrBytes=" + stderr.length
                    + ", timedOut=" + timedOut
                    + ", truncated=" + truncated
                    + ", duration=" + duration
                    + ", hasStdinError=" + (stdinError != null) + "]";
        }
    }
}
