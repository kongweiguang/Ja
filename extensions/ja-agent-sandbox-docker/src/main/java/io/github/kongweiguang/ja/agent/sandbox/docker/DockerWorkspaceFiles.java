/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.sandbox.docker;

import io.github.kongweiguang.ja.agent.tool.ToolOutcomeUnknownException;
import io.github.kongweiguang.ja.agent.workspace.WorkspaceException;
import io.github.kongweiguang.ja.agent.workspace.WorkspaceFiles;
import io.github.kongweiguang.ja.agent.workspace.WorkspacePolicy;
import io.github.kongweiguang.ja.agent.workspace.file.FileContent;
import io.github.kongweiguang.ja.agent.workspace.file.FileInfo;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.io.UncheckedIOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/**
 * Container-backed {@link WorkspaceFiles} implementation enforcing strict path confinement and
 * shell-injection-free positional argument passing.
 *
 * <p>Every operation invokes {@code docker exec} with a <em>constant</em> POSIX script literal and
 * passes all user-controlled paths strictly after {@code --} as quoted positional parameters
 * ({@code "$1"}, {@code "$2"}). File payloads travel directly over raw stdin/stdout streams,
 * avoiding both shell escaping issues and command-line length limits.
 *
 * <p><strong>Isolation boundary:</strong> Only files accessed through this port reside inside the
 * container; host JVM {@code @JaTool} code is never moved into containers.
 *
 * @author kongweiguang
 */
public final class DockerWorkspaceFiles implements WorkspaceFiles {
    private static final int EXIT_NOT_FOUND = 44;
    private static final int EXIT_ESCAPE = 45;
    private static final int EXIT_WRONG_TYPE = 46;
    private static final int EXIT_TOO_LARGE = 47;
    private static final int EXIT_NOT_EMPTY = 48;
    private static final int EXIT_BYTE_MISMATCH = 49;

    /** Fixed POSIX script: unconditionally verifies confinement and prints {@code kind\tsize\tmtime}. */
    static final String STAT_SCRIPT =
            "set -eu\n"
                    + "target=\"$1\"\n"
                    + "root=\"$2\"\n"
                    + "if [ ! -e \"$target\" ] && [ ! -L \"$target\" ]; then exit 44; fi\n"
                    + "real=$(readlink -f -- \"$target\" 2>/dev/null) || exit 45\n"
                    + "case \"$real\" in \"$root\"|\"$root\"/*) ;; *) exit 45 ;; esac\n"
                    + "if [ -d \"$target\" ]; then kind=D; size=0; else kind=F; size=$(wc -c < \"$target\" | tr -d ' '); fi\n"
                    + "mtime=$(stat -c %Y -- \"$target\" 2>/dev/null || date -r \"$target\" +%s 2>/dev/null || echo 0)\n"
                    + "printf '%s\\t%s\\t%s\\n' \"$kind\" \"$size\" \"$mtime\"\n";

    /** Fixed POSIX script: emits NUL-delimited {@code kind\tsize\tmtime\tname} entries. */
    static final String LIST_SCRIPT =
            "set -eu\n"
                    + "dir=\"$1\"\n"
                    + "root=\"$2\"\n"
                    + "limit=\"$3\"\n"
                    + "if [ ! -e \"$dir\" ] && [ ! -L \"$dir\" ]; then exit 44; fi\n"
                    + "if [ ! -d \"$dir\" ]; then exit 46; fi\n"
                    + "real_dir=$(readlink -f -- \"$dir\" 2>/dev/null) || exit 45\n"
                    + "case \"$real_dir\" in \"$root\"|\"$root\"/*) ;; *) exit 45 ;; esac\n"
                    + "count=0\n"
                    + "for entry in \"$dir\"/* \"$dir\"/.[!.]* \"$dir\"/..?*; do\n"
                    + "  if [ ! -e \"$entry\" ] && [ ! -L \"$entry\" ]; then continue; fi\n"
                    + "  if [ \"$count\" -ge \"$limit\" ]; then break; fi\n"
                    + "  real_entry=$(readlink -f -- \"$entry\" 2>/dev/null) || continue\n"
                    + "  case \"$real_entry\" in \"$root\"|\"$root\"/*) ;; *) continue ;; esac\n"
                    + "  name=${entry##*/}\n"
                    + "  if [ -d \"$entry\" ]; then kind=D; size=0; else kind=F; size=$(wc -c < \"$entry\" | tr -d ' '); fi\n"
                    + "  mtime=$(stat -c %Y -- \"$entry\" 2>/dev/null || date -r \"$entry\" +%s 2>/dev/null || echo 0)\n"
                    + "  printf '%s\\t%s\\t%s\\t%s\\0' \"$kind\" \"$size\" \"$mtime\" \"$name\"\n"
                    + "  count=$((count + 1))\n"
                    + "done\n";

    /** Fixed POSIX script: verifies confinement and byte budget before streaming raw bytes. */
    static final String READ_SCRIPT =
            "set -eu\n"
                    + "target=\"$1\"\n"
                    + "root=\"$2\"\n"
                    + "max_bytes=\"$3\"\n"
                    + "if [ ! -e \"$target\" ] && [ ! -L \"$target\" ]; then exit 44; fi\n"
                    + "if [ -d \"$target\" ]; then exit 46; fi\n"
                    + "real_target=$(readlink -f -- \"$target\" 2>/dev/null) || exit 45\n"
                    + "case \"$real_target\" in \"$root\"|\"$root\"/*) ;; *) exit 45 ;; esac\n"
                    + "size=$(wc -c < \"$target\" | tr -d ' ')\n"
                    + "if [ \"$size\" -gt \"$max_bytes\" ]; then exit 47; fi\n"
                    + "cat -- \"$target\"\n";

    /**
     * Fixed POSIX script: verifies ancestor confinement, buffers stdin to a sibling temp file,
     * checks exact byte count against {@code $4}, and atomically replaces the target.
     */
    static final String WRITE_SCRIPT =
            "set -eu\n"
                    + "target=\"$1\"\n"
                    + "root=\"$2\"\n"
                    + "parent=\"$3\"\n"
                    + "expected_bytes=\"$4\"\n"
                    + "if [ -d \"$target\" ]; then exit 46; fi\n"
                    + "probe=\"$parent\"\n"
                    + "while [ ! -e \"$probe\" ] && [ ! -L \"$probe\" ] && [ \"$probe\" != \"/\" ] && [ \"$probe\" != \".\" ]; do\n"
                    + "  next=${probe%/*}\n"
                    + "  if [ \"$next\" = \"$probe\" ]; then break; fi\n"
                    + "  probe=${next:-/}\n"
                    + "done\n"
                    + "real_probe=$(readlink -f -- \"$probe\" 2>/dev/null) || exit 45\n"
                    + "case \"$real_probe\" in \"$root\"|\"$root\"/*) ;; *) exit 45 ;; esac\n"
                    + "mkdir -p -- \"$parent\"\n"
                    + "real_parent=$(readlink -f -- \"$parent\" 2>/dev/null) || exit 45\n"
                    + "case \"$real_parent\" in \"$root\"|\"$root\"/*) ;; *) exit 45 ;; esac\n"
                    + "if [ -L \"$target\" ]; then\n"
                    + "  real_target=$(readlink -f -- \"$target\" 2>/dev/null) || exit 45\n"
                    + "  case \"$real_target\" in \"$root\"|\"$root\"/*) ;; *) exit 45 ;; esac\n"
                    + "fi\n"
                    + "tmp=$(mktemp \"$parent/.ja-tmp-XXXXXX\")\n"
                    + "trap 'rm -f -- \"$tmp\"' EXIT\n"
                    + "cat > \"$tmp\"\n"
                    + "written=$(wc -c < \"$tmp\" | tr -d ' ')\n"
                    + "if [ \"$written\" != \"$expected_bytes\" ]; then exit 49; fi\n"
                    + "mv -f -- \"$tmp\" \"$target\"\n"
                    + "trap - EXIT\n"
                    + "size=$(wc -c < \"$target\" | tr -d ' ')\n"
                    + "mtime=$(stat -c %Y -- \"$target\" 2>/dev/null || date -r \"$target\" +%s 2>/dev/null || echo 0)\n"
                    + "printf 'F\\t%s\\t%s\\n' \"$size\" \"$mtime\"\n";

    /**
     * Fixed POSIX script: verifies parent confinement unconditionally first before inspecting or
     * deleting a confined file, symlink, or empty directory.
     */
    static final String DELETE_SCRIPT =
            "set -eu\n"
                    + "target=\"$1\"\n"
                    + "root=\"$2\"\n"
                    + "parent=\"$3\"\n"
                    + "real_parent=$(readlink -f -- \"$parent\" 2>/dev/null) || exit 45\n"
                    + "case \"$real_parent\" in \"$root\"|\"$root\"/*) ;; *) exit 45 ;; esac\n"
                    + "if [ ! -e \"$target\" ] && [ ! -L \"$target\" ]; then exit 44; fi\n"
                    + "if [ -L \"$target\" ]; then\n"
                    + "  real_target=$(readlink -f -- \"$target\" 2>/dev/null) || exit 45\n"
                    + "  case \"$real_target\" in \"$root\"|\"$root\"/*) ;; *) exit 45 ;; esac\n"
                    + "  rm -- \"$target\"\n"
                    + "  exit 0\n"
                    + "fi\n"
                    + "if [ -d \"$target\" ]; then rmdir -- \"$target\" || exit 48; else rm -- \"$target\"; fi\n";

    private final String containerId;
    private final DockerSandboxOptions options;
    private final WorkspacePolicy policy;
    private final DockerCliRunner cliRunner;

    DockerWorkspaceFiles(
            String containerId, DockerSandboxOptions options, DockerCliRunner cliRunner) {
        this.containerId = DockerSandboxOptions.requireSafeCliToken(containerId, "containerId");
        this.options = Objects.requireNonNull(options, "options");
        this.policy = options.policy();
        this.cliRunner = Objects.requireNonNull(cliRunner, "cliRunner");
    }

    /** Lists direct entries sorted deterministically by logical path up to {@code maxListEntries}. */
    @Override
    public List<FileInfo> list(String path, CancellationToken cancellation) {
        CancellationToken token = safeToken(cancellation);
        token.throwIfCancelled();
        String logical = normalizeLogicalPath(path);
        String target = toContainerPath(options.workspaceDir(), logical);
        List<String> argv = execArgv(
                false,
                LIST_SCRIPT,
                target,
                options.workspaceDir(),
                Integer.toString(policy.maxListEntries()));
        DockerCliRunner.DockerCliResult result = runCli(
                argv, new byte[0], policy.maxCommandOutputBytes(), token);
        if (result.exitCode() != 0) {
            throw mapExitFailure("list", logical, result);
        }
        if (result.truncated()) {
            throw WorkspaceException.ioFailure(
                    "Docker workspace directory listing truncated for '" + displayPath(logical) + "'",
                    null);
        }
        List<FileInfo> entries = parseListOutput(logical, result.stdoutUtf8(), policy.maxListEntries());
        entries.sort(Comparator.comparing(FileInfo::path));
        return List.copyOf(entries);
    }

    /** Reads a regular file enforcing {@code maxReadBytes} both inside the container and locally. */
    @Override
    public FileContent read(String path, CancellationToken cancellation) {
        CancellationToken token = safeToken(cancellation);
        token.throwIfCancelled();
        String logical = normalizeLogicalPath(path);
        if (logical.isEmpty()) {
            throw WorkspaceException.invalidPath("Cannot read workspace root directory as a file");
        }
        String target = toContainerPath(options.workspaceDir(), logical);
        int outputCap = cappedOutputBytes(policy.maxReadBytes());
        List<String> argv = execArgv(
                false,
                READ_SCRIPT,
                target,
                options.workspaceDir(),
                Long.toString(policy.maxReadBytes()));
        DockerCliRunner.DockerCliResult result = runCli(argv, new byte[0], outputCap, token);
        if (result.exitCode() != 0) {
            throw mapExitFailure("read", logical, result);
        }
        byte[] bytes = result.stdout();
        if (result.truncated() || bytes.length > policy.maxReadBytes()) {
            throw WorkspaceException.limitExceeded(
                    "File '" + logical + "' exceeds maxReadBytes (" + policy.maxReadBytes() + ")");
        }
        return FileContent.ofBytes(bytes, detectMimeType(logical));
    }

    /** Writes raw payload bytes atomically over stdin, creating missing parent directories. */
    @Override
    public FileInfo write(String path, FileContent content, CancellationToken cancellation) {
        CancellationToken token = safeToken(cancellation);
        token.throwIfCancelled();
        Objects.requireNonNull(content, "content");
        if (content.sizeBytes() > policy.maxWriteBytes()) {
            throw WorkspaceException.limitExceeded(
                    "Payload size (" + content.sizeBytes()
                            + " bytes) exceeds maxWriteBytes (" + policy.maxWriteBytes() + ")");
        }
        String logical = normalizeLogicalPath(path);
        if (logical.isEmpty()) {
            throw WorkspaceException.invalidPath("Cannot write directly to workspace root");
        }
        String target = toContainerPath(options.workspaceDir(), logical);
        String parent = parentContainerPath(options.workspaceDir(), logical);
        byte[] payload = content.content();
        List<String> argv = execArgv(
                true,
                WRITE_SCRIPT,
                target,
                options.workspaceDir(),
                parent,
                Integer.toString(payload.length));
        DockerCliRunner.DockerCliResult result = runMutatingCli(
                "write", logical, argv, payload, token);
        if (result.hasStdinError()) {
            if (isDeterministicFileExit(result.exitCode())) {
                throw mapExitFailure("write", logical, result);
            }
            if (result.exitCode() == 0) {
                throw new ToolOutcomeUnknownException(
                        "Docker workspace write encountered stdin error for '" + logical
                                + "' despite exitCode=0; outcome is unknown: " + result.stdinError());
            }
            throw WorkspaceException.ioFailure(
                    "Docker workspace write failed sending stdin for '" + logical
                            + "' (exitCode=" + result.exitCode() + "): " + result.stdinError(),
                    null);
        }
        if (result.exitCode() != 0) {
            throw mapExitFailure("write", logical, result);
        }
        return parseStatLine(logical, result.stdoutUtf8());
    }

    /** Deletes a confined file, symlink, or empty directory; missing targets return {@code false}. */
    @Override
    public boolean delete(String path, CancellationToken cancellation) {
        CancellationToken token = safeToken(cancellation);
        token.throwIfCancelled();
        String logical = normalizeLogicalPath(path);
        if (logical.isEmpty()) {
            throw WorkspaceException.accessDenied("Cannot delete workspace root directory");
        }
        String target = toContainerPath(options.workspaceDir(), logical);
        String parent = parentContainerPath(options.workspaceDir(), logical);
        List<String> argv = execArgv(false, DELETE_SCRIPT, target, options.workspaceDir(), parent);
        DockerCliRunner.DockerCliResult result = runMutatingCli(
                "delete", logical, argv, new byte[0], token);
        if (result.exitCode() == EXIT_NOT_FOUND) {
            return false;
        }
        if (result.exitCode() != 0) {
            throw mapExitFailure("delete", logical, result);
        }
        return true;
    }

    /** Returns metadata for a confined entry, or {@link Optional#empty()} when absent. */
    @Override
    public Optional<FileInfo> stat(String path, CancellationToken cancellation) {
        CancellationToken token = safeToken(cancellation);
        token.throwIfCancelled();
        String logical = normalizeLogicalPath(path);
        String target = toContainerPath(options.workspaceDir(), logical);
        List<String> argv = execArgv(false, STAT_SCRIPT, target, options.workspaceDir());
        DockerCliRunner.DockerCliResult result = runCli(
                argv, new byte[0], policy.maxCommandOutputBytes(), token);
        if (result.exitCode() == EXIT_NOT_FOUND) {
            return Optional.empty();
        }
        if (result.exitCode() != 0) {
            throw mapExitFailure("stat", logical, result);
        }
        return Optional.of(parseStatLine(logical, result.stdoutUtf8()));
    }

    /**
     * Resolves and confines a workspace-logical path strictly under {@code workspaceDir}.
     *
     * <p>Shared with {@link DockerCommandExecutor} so working directories and file paths enforce
     * identical traversal, absolute-path, drive, UNC, and NUL-byte rejections.
     */
    static String resolveContainerPath(String workspaceDir, String logicalPath) {
        return toContainerPath(workspaceDir, normalizeLogicalPath(logicalPath));
    }

    /** Validates and normalizes a workspace-logical path to a forward-slash relative string. */
    static String normalizeLogicalPath(String logicalPath) {
        if (logicalPath == null || logicalPath.isBlank() || ".".equals(logicalPath.trim())) {
            return "";
        }
        if (logicalPath.indexOf('\0') >= 0) {
            throw WorkspaceException.invalidPath("Workspace path cannot contain NUL byte");
        }
        String slashPath = logicalPath.replace('\\', '/');
        if (slashPath.startsWith("//?/") || slashPath.startsWith("//./")) {
            throw WorkspaceException.invalidPath("Device namespace paths are not allowed: " + logicalPath);
        }
        if (hasWindowsDrivePrefix(slashPath) || slashPath.startsWith("//") || slashPath.startsWith("/")) {
            throw WorkspaceException.invalidPath(
                    "Absolute, drive, or UNC paths are not allowed in Docker workspace: " + logicalPath);
        }
        String[] parts = slashPath.split("/", -1);
        List<String> kept = new ArrayList<>(parts.length);
        for (String segment : parts) {
            if ("..".equals(segment)) {
                throw WorkspaceException.invalidPath(
                        "Parent directory traversal ('..') is not allowed: " + logicalPath);
            }
            if (segment.indexOf(':') >= 0) {
                throw WorkspaceException.invalidPath(
                        "Colon is not allowed in workspace path segment: " + logicalPath);
            }
            if (!segment.isEmpty() && !".".equals(segment)) {
                kept.add(segment);
            }
        }
        return String.join("/", kept);
    }

    /**
     * Computes the normalized container parent directory in Java so shell scripts never invoke
     * {@code $(dirname ...)}, which strips trailing newlines from directory names.
     */
    static String parentContainerPath(String workspaceDir, String normalizedLogical) {
        int lastSlash = normalizedLogical.lastIndexOf('/');
        if (lastSlash < 0) {
            return workspaceDir;
        }
        return toContainerPath(workspaceDir, normalizedLogical.substring(0, lastSlash));
    }

    private static String toContainerPath(String workspaceDir, String normalizedLogical) {
        String resolved = normalizedLogical.isEmpty()
                ? workspaceDir
                : workspaceDir + "/" + normalizedLogical;
        if (!resolved.equals(workspaceDir) && !resolved.startsWith(workspaceDir + "/")) {
            throw WorkspaceException.accessDenied("Path escapes container workspace root");
        }
        return resolved;
    }

    private List<String> execArgv(boolean interactiveStdin, String scriptLiteral, String... args) {
        List<String> argv = new ArrayList<>(6 + args.length);
        argv.add(options.dockerBinary());
        argv.add("exec");
        if (interactiveStdin) {
            argv.add("-i");
        }
        argv.add(containerId);
        argv.add("sh");
        argv.add("-c");
        argv.add(scriptLiteral);
        argv.add("--");
        for (String arg : args) {
            argv.add(arg);
        }
        return argv;
    }

    private DockerCliRunner.DockerCliResult runCli(
            List<String> argv, byte[] stdin, int maxOutputBytes, CancellationToken token) {
        DockerCliRunner.DockerCliResult result = cliRunner.run(
                argv, stdin, policy.commandTimeout(), maxOutputBytes, token);
        if (result.timedOut()) {
            throw WorkspaceException.commandTimeout(
                    "Docker workspace file operation timed out after "
                            + result.duration().toMillis() + " ms",
                    null);
        }
        return result;
    }

    /**
     * Executes side-effecting file mutations ({@code write}, {@code delete}) and classifies
     * post-dispatch timeout, daemon disconnect, and transport failures as
     * {@link ToolOutcomeUnknownException} so the runtime records {@code OUTCOME_UNKNOWN}.
     */
    private DockerCliRunner.DockerCliResult runMutatingCli(
            String operation,
            String logical,
            List<String> argv,
            byte[] stdin,
            CancellationToken token) {
        String target = displayPath(logical);
        DockerCliRunner.DockerCliResult result;
        try {
            result = cliRunner.run(
                    argv, stdin, policy.commandTimeout(), policy.maxCommandOutputBytes(), token);
        } catch (JaException error) {
            if (isAmbiguousTransportFailure(error)) {
                throw new ToolOutcomeUnknownException(
                        "Docker workspace " + operation + " transport failure for '" + target
                                + "'; outcome is unknown",
                        error);
            }
            throw error;
        } catch (UncheckedIOException error) {
            throw new ToolOutcomeUnknownException(
                    "Docker workspace " + operation + " I/O failure for '" + target
                            + "'; outcome is unknown",
                    error);
        }
        if (result.timedOut()) {
            throw new ToolOutcomeUnknownException(
                    "Docker workspace " + operation + " timed out after "
                            + result.duration().toMillis() + " ms for '" + target
                            + "'; outcome is unknown");
        }
        if (DockerCommandExecutor.isDaemonDisconnect(result)) {
            throw new ToolOutcomeUnknownException(
                    "Docker daemon connection lost during " + operation + " for '" + target
                            + "' (exitCode=" + result.exitCode() + "); outcome is unknown: "
                            + summarizeError(result.stderrUtf8()));
        }
        return result;
    }

    private static boolean isAmbiguousTransportFailure(JaException error) {
        if (error.errorCode() == JaErrorCode.CANCELLED || !(error instanceof WorkspaceException)) {
            return false;
        }
        return error.errorCode() == JaErrorCode.INTERNAL_ERROR
                || error.errorCode() == JaErrorCode.TOOL_TIMEOUT;
    }

    private static boolean isDeterministicFileExit(int exitCode) {
        return exitCode == EXIT_NOT_FOUND
                || exitCode == EXIT_ESCAPE
                || exitCode == EXIT_WRONG_TYPE
                || exitCode == EXIT_TOO_LARGE
                || exitCode == EXIT_NOT_EMPTY
                || exitCode == EXIT_BYTE_MISMATCH;
    }

    private static RuntimeException mapExitFailure(
            String operation, String logical, DockerCliRunner.DockerCliResult result) {
        String target = displayPath(logical);
        switch (result.exitCode()) {
            case EXIT_NOT_FOUND -> {
                return WorkspaceException.notFound("Path does not exist: " + target);
            }
            case EXIT_ESCAPE -> {
                return WorkspaceException.accessDenied(
                        "Symbolic link escapes workspace root: " + target);
            }
            case EXIT_WRONG_TYPE -> {
                return WorkspaceException.invalidPath(
                        "Incompatible file type for " + operation + ": " + target);
            }
            case EXIT_TOO_LARGE -> {
                return WorkspaceException.limitExceeded("File exceeds maxReadBytes: " + target);
            }
            case EXIT_NOT_EMPTY -> {
                return WorkspaceException.invalidPath(
                        "Directory is not empty and cannot be deleted: " + target);
            }
            case EXIT_BYTE_MISMATCH -> {
                return WorkspaceException.ioFailure(
                        "Docker workspace write byte count mismatch for '" + target
                                + "'; target file was not overwritten",
                        null);
            }
            default -> {
                return WorkspaceException.ioFailure(
                        "Docker workspace " + operation + " failed for '" + target
                                + "' (exitCode=" + result.exitCode() + "): "
                                + summarizeError(result.stderrUtf8()),
                        null);
            }
        }
    }

    private static List<FileInfo> parseListOutput(String parentLogical, String output, int limit) {
        List<FileInfo> entries = new ArrayList<>();
        if (output.isEmpty()) {
            return entries;
        }
        if (output.charAt(output.length() - 1) != '\0') {
            throw WorkspaceException.ioFailure(
                    "Incomplete directory listing output from Docker container (missing NUL terminator)",
                    null);
        }
        String[] records = output.split("\0");
        for (String record : records) {
            if (record.isEmpty()) {
                continue;
            }
            if (entries.size() >= limit) {
                break;
            }
            String[] fields = record.split("\t", 4);
            if (fields.length != 4) {
                throw WorkspaceException.ioFailure(
                        "Malformed directory listing record from Docker container", null);
            }
            boolean isDir = "D".equals(fields[0]);
            long size = isDir ? 0L : parseNonNegativeLong(fields[1], "size");
            long mtimeEpoch = parseNonNegativeLong(fields[2], "mtime");
            String name = fields[3];
            if (name.isEmpty() || ".".equals(name) || "..".equals(name)) {
                continue;
            }
            String entryLogical = parentLogical.isEmpty() ? name : parentLogical + "/" + name;
            entries.add(new FileInfo(entryLogical, isDir, size, Instant.ofEpochSecond(mtimeEpoch)));
        }
        return entries;
    }

    private static FileInfo parseStatLine(String logical, String output) {
        String trimmed = output.trim();
        String[] fields = trimmed.split("\t", 3);
        if (fields.length != 3) {
            throw WorkspaceException.ioFailure(
                    "Malformed stat metadata returned from Docker container for '"
                            + displayPath(logical) + "'",
                    null);
        }
        boolean isDir = "D".equals(fields[0]);
        long size = isDir ? 0L : parseNonNegativeLong(fields[1], "size");
        long mtimeEpoch = parseNonNegativeLong(fields[2], "mtime");
        return new FileInfo(displayPath(logical), isDir, size, Instant.ofEpochSecond(mtimeEpoch));
    }

    private static long parseNonNegativeLong(String raw, String fieldName) {
        try {
            long value = Long.parseLong(raw.trim());
            return Math.max(0L, value);
        } catch (NumberFormatException error) {
            throw WorkspaceException.ioFailure(
                    "Invalid numeric " + fieldName + " from Docker container: " + raw, error);
        }
    }

    private static int cappedOutputBytes(long maxReadBytes) {
        long withHeadroom = maxReadBytes < Integer.MAX_VALUE - 1024L
                ? maxReadBytes + 1024L
                : Integer.MAX_VALUE;
        return (int) Math.min(Integer.MAX_VALUE, withHeadroom);
    }

    private static boolean hasWindowsDrivePrefix(String path) {
        if (path.length() < 2) {
            return false;
        }
        char first = path.charAt(0);
        boolean asciiLetter = (first >= 'A' && first <= 'Z') || (first >= 'a' && first <= 'z');
        return asciiLetter && path.charAt(1) == ':';
    }

    private static String detectMimeType(String logicalPath) {
        String name = logicalPath.toLowerCase(Locale.ROOT);
        if (name.endsWith(".json")) {
            return "application/json";
        }
        if (name.endsWith(".xml")) {
            return "application/xml";
        }
        if (name.endsWith(".md")) {
            return "text/markdown; charset=utf-8";
        }
        if (name.endsWith(".txt")
                || name.endsWith(".java")
                || name.endsWith(".yaml")
                || name.endsWith(".yml")
                || name.endsWith(".properties")
                || name.endsWith(".csv")
                || name.endsWith(".log")
                || name.endsWith(".sql")
                || name.endsWith(".toml")
                || name.endsWith(".sh")
                || name.endsWith(".py")
                || name.endsWith(".js")
                || name.endsWith(".ts")
                || name.endsWith(".html")
                || name.endsWith(".css")) {
            return FileContent.UTF8_TEXT_MIME_TYPE;
        }
        return FileContent.DEFAULT_MIME_TYPE;
    }

    private static CancellationToken safeToken(CancellationToken cancellation) {
        return cancellation == null ? CancellationToken.none() : cancellation;
    }

    private static String displayPath(String logical) {
        return logical == null || logical.isEmpty() ? "." : logical;
    }

    private static String summarizeError(String stderr) {
        if (stderr == null) {
            return "";
        }
        String trimmed = stderr.trim();
        return trimmed.length() > 512 ? trimmed.substring(0, 512) + "..." : trimmed;
    }
}
