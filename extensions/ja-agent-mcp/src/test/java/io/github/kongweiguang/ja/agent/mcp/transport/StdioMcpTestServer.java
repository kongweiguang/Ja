/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.mcp.transport;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Dependency-free child JVM speaking line-delimited MCP JSON-RPC for real subprocess tests.
 *
 * <p>The first argument is a per-test state directory and the optional second argument selects a
 * crash, drift, pagination, notification, or error mode. Generation marker files are created
 * atomically so tests can identify restarts without relying on timing-sensitive process names.
 *
 * @author kongweiguang
 */
public final class StdioMcpTestServer {
    private static final Pattern ID_PATTERN = Pattern.compile("\\\"id\\\"\\s*:\\s*(\\d+)");
    private static final Pattern METHOD_PATTERN =
            Pattern.compile("\\\"method\\\"\\s*:\\s*\\\"([^\\\"]+)\\\"");
    private static final Pattern NAME_PATTERN =
            Pattern.compile("\\\"name\\\"\\s*:\\s*\\\"([^\\\"]+)\\\"");
    private static final String STRING_SCHEMA =
            "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\"}},"
                    + "\"additionalProperties\":false}";
    private static final String REORDERED_STRING_SCHEMA =
            "{\"additionalProperties\":false,\"properties\":{\"text\":{\"type\":\"string\"}},"
                    + "\"type\":\"object\"}";
    private static final String NUMBER_SCHEMA =
            "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"number\"}},"
                    + "\"additionalProperties\":false}";

    /** Prevents instantiation of the child entry point. */
    private StdioMcpTestServer() {
    }

    /** Runs the configurable child server until EOF or a deliberately injected crash. */
    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            throw new IllegalArgumentException("Expected a test state directory");
        }
        Path stateDirectory = Path.of(args[0]);
        String mode = args.length > 1 ? args[1] : "normal";
        Files.createDirectories(stateDirectory);
        int generation = registerGeneration(stateDirectory);
        BufferedReader reader = new BufferedReader(
                new InputStreamReader(System.in, StandardCharsets.UTF_8));
        BufferedWriter writer = new BufferedWriter(
                new OutputStreamWriter(System.out, StandardCharsets.UTF_8));

        String line;
        while ((line = reader.readLine()) != null) {
            String method = extract(METHOD_PATTERN, line, "");
            String id = extract(ID_PATTERN, line, "1");
            recordRequest(stateDirectory, generation, method, line);
            if ("initialize".equals(method)) {
                if ("hold-initialize".equals(mode)) {
                    awaitRelease(stateDirectory.resolve("release-initialize.txt"));
                }
                String responseId = "padded-initialize-id".equals(mode) ? "\"01\"" : id;
                sendResult(writer, responseId, initializeResult());
                if (targets(mode, "crash-initialize-response", generation)) {
                    System.exit(21);
                    return;
                }
            } else if ("notifications/initialized".equals(method)) {
                if (targets(mode, "crash-initialized", generation)) {
                    System.exit(22);
                    return;
                }
            } else if ("tools/list".equals(method)) {
                if (targets(mode, "crash-pagination", generation)) {
                    if (line.contains("\"cursor\"")) {
                        System.exit(23);
                        return;
                    }
                    sendResult(writer, id, "{\"tools\":" + toolsJson(mode, generation)
                            + ",\"nextCursor\":\"page-2\"}");
                    continue;
                }
                sendResult(writer, id, "{\"tools\":" + toolsJson(mode, generation) + "}");
            } else if ("tools/call".equals(method)) {
                String toolName = extract(NAME_PATTERN, line, "echo");
                if ("debit".equals(toolName)) {
                    Files.writeString(
                            stateDirectory.resolve("side-effects.log"),
                            generation + ":" + toolName + "\n",
                            StandardCharsets.UTF_8,
                            StandardOpenOption.CREATE,
                            StandardOpenOption.APPEND);
                }
                if ("debit".equals(toolName)
                        && targets(mode, "crash-after-side-effect", generation)) {
                    System.exit(24);
                    return;
                }
                if ("notify-on-call".equals(mode)) {
                    sendNotification(writer, "notifications/tools/list_changed");
                }
                sendToolCallOutcome(writer, id, toolName);
            } else if ("resources/list".equals(method)) {
                sendResult(writer, id, "{\"resources\":[{\"uri\":\"file:///sample.txt\","
                        + "\"name\":\"sample\",\"description\":\"Sample resource\","
                        + "\"mimeType\":\"text/plain\"}]}");
            } else if ("resources/read".equals(method)) {
                sendResult(writer, id, "{\"contents\":[{\"uri\":\"file:///sample.txt\","
                        + "\"mimeType\":\"text/plain\",\"text\":\"resource-ok\"}]}");
            } else if ("prompts/list".equals(method)) {
                sendResult(writer, id, "{\"prompts\":[{\"name\":\"welcome\","
                        + "\"description\":\"Welcome prompt\",\"arguments\":[]}]}");
            } else if ("prompts/get".equals(method)) {
                sendResult(writer, id, "{\"description\":\"Resolved prompt\",\"messages\":[{"
                        + "\"role\":\"user\",\"content\":{\"type\":\"text\","
                        + "\"text\":\"prompt-ok\"}}]}");
            } else if ("ping".equals(method)) {
                if ("notify-on-ping".equals(mode)) {
                    sendNotification(writer, "notifications/tools/list_changed");
                }
                sendResult(writer, id, "{}");
            } else if (!method.startsWith("notifications/")) {
                sendError(writer, id, -32601, "unknown method");
            }
        }
    }

    /** Sends a tool result or the configured JSON-RPC error classification. */
    private static void sendToolCallOutcome(BufferedWriter writer, String id, String toolName)
            throws IOException {
        switch (toolName) {
            case "toolError" -> sendResult(writer, id, toolResult("remote-error", true));
            case "invalid" -> sendError(writer, id, -32602, "invalid params");
            case "internal" -> sendError(writer, id, -32603, "internal error");
            case "serverError" -> sendError(writer, id, -32000, "server error");
            default -> sendResult(
                    writer,
                    id,
                    toolResult("debit".equals(toolName) ? "debit-ok" : "stdio-ok", false));
        }
    }

    /** Returns the mode- and generation-specific tool catalog as a JSON array. */
    private static String toolsJson(String mode, int generation) {
        if ("tool-vanishes".equals(mode) && generation > 1) {
            return "[]";
        }
        if ("errors".equals(mode)) {
            return "[" + descriptor("echo", "Echo", STRING_SCHEMA, false)
                    + "," + descriptor("toolError", "Tool error", STRING_SCHEMA, false)
                    + "," + descriptor("invalid", "Invalid", STRING_SCHEMA, false)
                    + "," + descriptor("internal", "Internal", STRING_SCHEMA, false)
                    + "," + descriptor("serverError", "Server error", STRING_SCHEMA, false)
                    + "]";
        }
        if (isDebitCatalog(mode)) {
            if ("other-tool-drift".equals(mode)) {
                return "[" + descriptor("debit", "Debit", STRING_SCHEMA, false)
                        + "," + descriptor(
                                "other",
                                generation == 1 ? "Other v1" : "Other v2",
                                STRING_SCHEMA,
                                false)
                        + "]";
            }
            if ("identical-restart".equals(mode) && generation > 1) {
                return "[" + descriptor("debit", "Debit", REORDERED_STRING_SCHEMA, true) + "]";
            }
            if ("schema-drift".equals(mode) && generation > 1) {
                return "[" + descriptor("debit", "Debit", NUMBER_SCHEMA, false) + "]";
            }
            if ("description-drift".equals(mode) && generation > 1) {
                return "[" + descriptor("debit", "Debit changed", STRING_SCHEMA, false) + "]";
            }
            return "[" + descriptor("debit", "Debit", STRING_SCHEMA, false) + "]";
        }
        return "[" + descriptor("echo", "Echo", STRING_SCHEMA, false) + "]";
    }

    /** Returns whether a mode uses the side-effecting debit tool as its catalog target. */
    private static boolean isDebitCatalog(String mode) {
        return mode.startsWith("crash-after-side-effect-")
                || mode.equals("schema-drift")
                || mode.equals("description-drift")
                || mode.equals("tool-vanishes")
                || mode.equals("identical-restart")
                || mode.equals("other-tool-drift");
    }

    /** Builds one tool descriptor, optionally reversing field order for canonicalization tests. */
    private static String descriptor(
            String name, String description, String schema, boolean reordered) {
        if (reordered) {
            return "{\"inputSchema\":" + schema + ",\"description\":\"" + description
                    + "\",\"name\":\"" + name + "\"}";
        }
        return "{\"name\":\"" + name + "\",\"description\":\"" + description
                + "\",\"inputSchema\":" + schema + "}";
    }

    /** Returns a minimal successful initialize result. */
    private static String initializeResult() {
        return "{\"protocolVersion\":\"2025-03-26\",\"capabilities\":{},"
                + "\"serverInfo\":{\"name\":\"stdio-test\",\"version\":\"1.0\"}}";
    }

    /** Builds one MCP text content result with an explicit tool-level error flag. */
    private static String toolResult(String text, boolean isError) {
        return "{\"content\":[{\"type\":\"text\",\"text\":\"" + text + "\"}],\"isError\":"
                + isError + "}";
    }

    /** Writes and flushes one successful response envelope. */
    private static void sendResult(BufferedWriter writer, String id, String result)
            throws IOException {
        writer.write("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":" + result + "}\n");
        writer.flush();
    }

    /** Writes and flushes one JSON-RPC error response envelope. */
    private static void sendError(BufferedWriter writer, String id, int code, String message)
            throws IOException {
        writer.write("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"error\":{\"code\":" + code
                + ",\"message\":\"" + message + "\"}}\n");
        writer.flush();
    }

    /** Writes and flushes one server notification. */
    private static void sendNotification(BufferedWriter writer, String method) throws IOException {
        writer.write("{\"jsonrpc\":\"2.0\",\"method\":\"" + method + "\"}\n");
        writer.flush();
    }

    /** Atomically claims the next generation marker and publishes the latest child PID. */
    private static int registerGeneration(Path stateDirectory) throws IOException {
        long pid = ProcessHandle.current().pid();
        int generation = 1;
        while (true) {
            try {
                Files.writeString(
                        stateDirectory.resolve("generation-" + generation + ".pid"),
                        Long.toString(pid),
                        StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE_NEW);
                break;
            } catch (FileAlreadyExistsException error) {
                generation++;
            }
        }
        Files.writeString(
                stateDirectory.resolve("latest-pid.txt"),
                Long.toString(pid),
                StandardCharsets.UTF_8);
        return generation;
    }

    /** Appends one generation-scoped request record for handshake and cursor assertions. */
    private static void recordRequest(
            Path stateDirectory, int generation, String method, String line) throws IOException {
        Files.writeString(
                stateDirectory.resolve("requests.log"),
                "g=" + generation + " method=" + method + " request=" + line + "\n",
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.APPEND);
    }

    /** Waits for a test-controlled release file with a finite child-side bound. */
    private static void awaitRelease(Path releaseFile) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L);
        while (!Files.exists(releaseFile) && System.nanoTime() < deadline) {
            Thread.sleep(10L);
        }
        if (!Files.exists(releaseFile)) {
            throw new IllegalStateException("Timed out waiting for initialize release");
        }
    }

    /** Returns whether a crash mode targets the current generation. */
    private static boolean targets(String mode, String prefix, int generation) {
        return mode.equals(prefix + "-" + generation);
    }

    /** Extracts a simple regex field from the compact request JSON. */
    private static String extract(Pattern pattern, String line, String defaultValue) {
        Matcher matcher = pattern.matcher(line);
        return matcher.find() ? matcher.group(1) : defaultValue;
    }
}
