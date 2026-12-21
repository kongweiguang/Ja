/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.mcp.application;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ReplayPolicy;
import io.github.kongweiguang.ja.agent.domain.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.domain.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.domain.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.mcp.domain.McpCallResult;
import io.github.kongweiguang.ja.mcp.domain.McpClient;
import io.github.kongweiguang.ja.mcp.domain.McpServerConfig;
import io.github.kongweiguang.ja.mcp.domain.McpToolDescriptor;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Adapter from one remote MCP tool to the core AgentTool strategy.
 *
 * @author kongweiguang
 */
public final class McpToolAdapter implements AgentTool {
    private static final int MAX_TOOL_NAME_LENGTH = 64;
    private static final int HASH_LENGTH = 8;

    private final McpServerConfig config;
    private final McpToolDescriptor descriptor;
    private final McpClient client;
    private final ToolDefinition definition;
    private final ToolFlags flags;

    /** Creates an adapter while keeping the remote name separate from its model-facing name. */
    public McpToolAdapter(
            McpServerConfig config, McpToolDescriptor descriptor, McpClient client) {
        this.config = Objects.requireNonNull(config, "config");
        this.descriptor = Objects.requireNonNull(descriptor, "descriptor");
        this.client = Objects.requireNonNull(client, "client");
        this.definition = new ToolDefinition(
                adaptedToolName(config, descriptor.name()),
                descriptor.description(),
                descriptor.inputSchema());
        this.flags = ToolFlags.builder()
                .readOnly(false)
                .concurrencySafe(false)
                .evictable(true)
                .prunable(true)
                .requiresApproval(config.requiresApproval())
                .returnDirect(false)
                .replayPolicy(ReplayPolicy.NEVER)
                .build();
    }

    /** Creates an adapter using the alternative config/client/descriptor argument order. */
    public McpToolAdapter(
            McpServerConfig config, McpClient client, McpToolDescriptor descriptor) {
        this(config, descriptor, client);
    }

    /** Creates an adapter using the descriptor/client/config argument order. */
    public McpToolAdapter(
            McpToolDescriptor descriptor, McpClient client, McpServerConfig config) {
        this(config, descriptor, client);
    }

    /** Returns the immutable model-facing tool definition. */
    @Override
    public ToolDefinition definition() {
        return definition;
    }

    /** Returns conservative execution flags with the configured approval policy. */
    @Override
    public ToolFlags flags() {
        return flags;
    }

    /**
     * Executes on a virtual thread so a blocking MCP response does not block the core cancellation waiter.
     * Transport failures remain exceptional here; the core tool boundary converts them to model-visible
     * ToolResult errors and preserves cancellation semantics.
     */
    @Override
    public CompletionStage<ToolResult> execute(
            ToolCallContext context,
            JsonObject arguments,
            CancellationToken cancellation,
            ToolUpdateSink updates) {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(arguments, "arguments");
        Objects.requireNonNull(cancellation, "cancellation");
        Objects.requireNonNull(updates, "updates");
        return CompletableFuture.supplyAsync(
                () -> invoke(arguments, cancellation),
                command -> Thread.startVirtualThread(command));
    }

    /** Returns the original remote name used for tools/call rather than the adapted catalog name. */
    public String remoteToolName() {
        return descriptor.name();
    }

    /** Returns the server policy associated with this adapter. */
    public McpServerConfig serverConfig() {
        return config;
    }

    /** Builds a deterministic, provider-safe name and shortens only overlong names with a hash suffix. */
    public static String adaptedToolName(McpServerConfig config, String remoteToolName) {
        Objects.requireNonNull(config, "config");
        Objects.requireNonNull(remoteToolName, "remoteToolName");
        String prefix = config.toolPrefix() == null
                ? "mcp_" + sanitize(config.id()) + "_"
                : prefix(config.toolPrefix());
        String name = prefix + sanitize(remoteToolName);
        if (name.length() <= MAX_TOOL_NAME_LENGTH) {
            return name;
        }
        String hash = sha256(config.id() + "\u0000" + remoteToolName).substring(0, HASH_LENGTH);
        int prefixLength = MAX_TOOL_NAME_LENGTH - HASH_LENGTH - 1;
        return name.substring(0, prefixLength) + "_" + hash;
    }

    /** Invokes the remote client and projects only bounded metadata into ToolResult details. */
    private ToolResult invoke(JsonObject arguments, CancellationToken cancellation) {
        McpCallResult result = client.callTool(descriptor.name(), arguments, cancellation);
        if (result == null) {
            throw JaException.internalError("MCP client returned a null tool result", null);
        }
        JsonObject details = McpCallResult.safeDetails(
                config.id(), descriptor.name(), result.isError(), result.content());
        return ToolResult.of(result.content(), details, result.isError());
    }

    /** Normalizes a custom prefix to exactly one separating underscore before the remote name. */
    private static String prefix(String value) {
        String sanitized = sanitize(value.trim());
        return sanitized.endsWith("_") ? sanitized : sanitized + "_";
    }

    /** Replaces characters outside the conservative provider-independent tool-name alphabet. */
    private static String sanitize(String value) {
        StringBuilder sanitized = new StringBuilder(value.length());
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            sanitized.append(Character.isLetterOrDigit(character) && character < 128 ? character : '_');
        }
        return sanitized.toString();
    }

    /** Hashes the unambiguous server/remote pair for stable collision-resistant long-name shortening. */
    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hexadecimal = new StringBuilder(digest.length * 2);
            for (byte item : digest) {
                hexadecimal.append(String.format("%02x", item & 0xff));
            }
            return hexadecimal.toString();
        } catch (NoSuchAlgorithmException error) {
            throw JaException.internalError("SHA-256 is unavailable for MCP tool naming", error);
        }
    }
}
