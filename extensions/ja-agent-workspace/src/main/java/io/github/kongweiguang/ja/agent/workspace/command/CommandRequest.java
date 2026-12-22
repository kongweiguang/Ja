/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.workspace.command;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * Structured, shell-free command execution request.
 *
 * <p>Commands always travel as an explicit {@code argv} vector rather than a shell command line so
 * adapters never accidentally introduce shell-injection vulnerabilities.
 *
 * @author kongweiguang
 * @param argv non-empty argument vector where element {@code 0} is the executable
 * @param workingDirectory logical workspace directory; blanks normalize to workspace root ({@code ""})
 * @param timeout optional per-command timeout override; {@code null} uses policy default
 * @param executionKey optional idempotency key for remote or container result reconciliation
 */
public record CommandRequest(
        List<String> argv,
        String workingDirectory,
        Duration timeout,
        String executionKey) {
    /** Defensively snapshots {@code argv} and rejects malformed inputs before dispatch. */
    public CommandRequest {
        Objects.requireNonNull(argv, "argv");
        argv = List.copyOf(argv);
        if (argv.isEmpty()) {
            throw new IllegalArgumentException("argv cannot be empty");
        }
        for (int i = 0; i < argv.size(); i++) {
            String arg = argv.get(i);
            if (arg.indexOf('\0') >= 0) {
                throw new IllegalArgumentException("argv[" + i + "] cannot contain NUL byte");
            }
        }
        if (argv.getFirst().isBlank()) {
            throw new IllegalArgumentException("argv[0] executable cannot be blank");
        }
        if (workingDirectory == null || workingDirectory.isBlank()) {
            workingDirectory = "";
        } else if (workingDirectory.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("workingDirectory cannot contain NUL byte");
        }
        if (timeout != null && (timeout.isZero() || timeout.isNegative())) {
            throw new IllegalArgumentException("timeout must be positive");
        }
        if (executionKey != null && executionKey.isBlank()) {
            throw new IllegalArgumentException("executionKey cannot be blank when provided");
        }
    }
}
