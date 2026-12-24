/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.mcp;

import io.github.kongweiguang.ja.agent.mcp.transport.DispatchState;
import io.github.kongweiguang.ja.agent.mcp.transport.McpTransportException;
import io.github.kongweiguang.ja.agent.tool.AgentTool;
import io.github.kongweiguang.ja.agent.tool.ReplayPolicy;
import io.github.kongweiguang.ja.agent.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.tool.ToolOrigin;
import io.github.kongweiguang.ja.agent.tool.ToolOutcomeUnknownException;
import io.github.kongweiguang.ja.agent.tool.ToolResult;
import io.github.kongweiguang.ja.agent.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.agent.trace.ExecutionTraceBridge;
import io.github.kongweiguang.ja.agent.trace.TraceContext;
import io.github.kongweiguang.ja.agent.trace.TraceScope;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Adapter from one remote MCP tool to the 1.0 {@link AgentTool} strategy, forwarding explicit
 * tenant session keys and captured W3C trace contexts into the MCP client.
 *
 * @author kongweiguang
 */
public final class McpToolAdapter implements AgentTool {
    private static final int MAX_TOOL_NAME_LENGTH = 64;
    private static final int HASH_LENGTH = 8;

    private final McpServerConfig config;
    private final McpToolDescriptor descriptor;
    private final McpClient client;
    private final ExecutionTraceBridge traceBridge;
    private final ToolDefinition definition;
    private final ToolFlags flags;
    private final ToolOrigin origin;
    private final String environmentFingerprint;

    /** Creates an adapter using a no-op trace propagation bridge. */
    public McpToolAdapter(
            McpServerConfig config, McpToolDescriptor descriptor, McpClient client) {
        this(config, descriptor, client, ExecutionTraceBridge.noop());
    }

    /**
     * Creates an adapter keeping the remote tool name separate from its model-facing name and
     * capturing active trace context through {@code traceBridge}.
     *
     * @param config server policy governing naming and approval defaults
     * @param descriptor remote MCP tool metadata
     * @param client target MCP client port
     * @param traceBridge framework-neutral trace bridge; {@code null} defaults to no-op
     */
    public McpToolAdapter(
            McpServerConfig config,
            McpToolDescriptor descriptor,
            McpClient client,
            ExecutionTraceBridge traceBridge) {
        this.config = Objects.requireNonNull(config, "config");
        this.descriptor = Objects.requireNonNull(descriptor, "descriptor");
        this.client = Objects.requireNonNull(client, "client");
        this.traceBridge = traceBridge == null ? ExecutionTraceBridge.noop() : traceBridge;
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
        this.origin = ToolOrigin.mcp(config.id(), descriptor.name());
        this.environmentFingerprint = computeEnvironmentFingerprint(config, descriptor.name(), client);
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
     * Returns the authoritative MCP origin independent of any custom model-facing {@code toolPrefix}.
     */
    @Override
    public ToolOrigin origin() {
        return origin;
    }

    /**
     * Returns a deterministic SHA-256 digest of the non-secret server identity, endpoint, remote
     * tool name, and approval policy so post-approval drift invalidates cached authorizations.
     */
    @Override
    public String environmentFingerprint() {
        return environmentFingerprint;
    }

    /**
     * Captures the caller's trace context before hopping to a virtual thread so blocking MCP I/O
     * never stalls the core cancellation waiter while keeping tenant and trace correlation intact.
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
        TraceContext capturedTrace = traceBridge.capture();
        McpRequestContext requestContext =
                new McpRequestContext(config.id(), context.sessionKey(), capturedTrace);
        return CompletableFuture.supplyAsync(
                () -> invoke(arguments, requestContext, capturedTrace, cancellation),
                Thread::startVirtualThread);
    }

    /** Returns the original remote name used for {@code tools/call} rather than the adapted name. */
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

    /** Invokes the remote client under the captured trace scope and projects bounded metadata. */
    private ToolResult invoke(
            JsonObject arguments,
            McpRequestContext requestContext,
            TraceContext capturedTrace,
            CancellationToken cancellation) {
        try (TraceScope ignored = traceBridge.activate(capturedTrace)) {
            McpCallResult result =
                    client.callTool(descriptor.name(), arguments, requestContext, cancellation);
            if (result == null) {
                if (flags.replayPolicy() == ReplayPolicy.NEVER) {
                    throw new ToolOutcomeUnknownException(
                            "MCP client returned a null tool result for " + descriptor.name());
                }
                throw JaException.internalError("MCP client returned a null tool result", null);
            }
            JsonObject details = McpCallResult.safeDetails(
                    config.id(), descriptor.name(), result.isError(), result.content());
            return ToolResult.of(result.content(), details, result.isError());
        } catch (ToolOutcomeUnknownException error) {
            throw error;
        } catch (McpTransportException error) {
            boolean ambiguous = error.dispatchState() != DispatchState.NOT_SENT
                    && !error.definitiveRejection();
            if (flags.replayPolicy() == ReplayPolicy.NEVER && ambiguous) {
                throw new ToolOutcomeUnknownException(
                        "MCP tool call '" + descriptor.name() + "' outcome is unknown: "
                                + error.getMessage(),
                        error);
            }
            throw error;
        } catch (JaException error) {
            if (flags.replayPolicy() == ReplayPolicy.NEVER && isAmbiguousTransportError(error)) {
                throw new ToolOutcomeUnknownException(
                        "MCP tool call '" + descriptor.name() + "' outcome is unknown: "
                                + error.getMessage(),
                        error);
            }
            throw error;
        }
    }

    /** Detects ambiguous transport failures from custom clients that do not throw {@link McpTransportException}. */
    private static boolean isAmbiguousTransportError(JaException error) {
        JaErrorCode code = error.errorCode();
        if (code == JaErrorCode.NETWORK_TIMEOUT || code == JaErrorCode.TOOL_TIMEOUT) {
            return true;
        }
        if (code == JaErrorCode.PROVIDER_ERROR) {
            Integer status = error.httpStatus();
            return status == null || status == 408 || status == 502 || status == 504;
        }
        return false;
    }

    /**
     * Computes a collision-free SHA-256 digest excluding secrets and headers.
     *
     * <p>The original canonical form remains byte-for-byte unchanged for clients without a
     * transport fingerprint; stdio clients append one length-prefixed non-secret identity.
     */
    private static String computeEnvironmentFingerprint(
            McpServerConfig config, String remoteToolName, McpClient client) {
        String id = config.id();
        String endpoint = config.endpoint().toString();
        String requiresApproval = Boolean.toString(config.requiresApproval());
        String canonical = id.length() + ":" + id + "\n"
                + endpoint.length() + ":" + endpoint + "\n"
                + remoteToolName.length() + ":" + remoteToolName + "\n"
                + requiresApproval.length() + ":" + requiresApproval;
        String clientFingerprint = client.environmentFingerprint();
        if (clientFingerprint != null) {
            canonical += "\n" + clientFingerprint.length() + ":" + clientFingerprint;
        }
        return sha256(canonical);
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
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException error) {
            throw JaException.internalError("SHA-256 is unavailable for MCP tool naming", error);
        }
    }
}
