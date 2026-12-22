/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.workspace.tool;

import io.github.kongweiguang.ja.agent.tool.AgentTool;
import io.github.kongweiguang.ja.agent.tool.ReplayPolicy;
import io.github.kongweiguang.ja.agent.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.tool.ToolOrigin;
import io.github.kongweiguang.ja.agent.tool.ToolOutcomeUnknownException;
import io.github.kongweiguang.ja.agent.tool.ToolResult;
import io.github.kongweiguang.ja.agent.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.agent.workspace.Workspace;
import io.github.kongweiguang.ja.agent.workspace.WorkspaceException;
import io.github.kongweiguang.ja.agent.workspace.WorkspaceProvider;
import io.github.kongweiguang.ja.agent.workspace.command.CommandExecutor;
import io.github.kongweiguang.ja.agent.workspace.command.CommandRequest;
import io.github.kongweiguang.ja.agent.workspace.command.CommandResult;
import io.github.kongweiguang.ja.ai.json.JsonArray;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.json.JsonValue;
import io.github.kongweiguang.ja.ai.model.TextContent;
import io.github.kongweiguang.ja.ai.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;

/**
 * Approval-gated, non-replayable tool executing structured {@code argv} commands in a workspace.
 *
 * <p>When a dispatched command times out before returning cleanly, this tool throws
 * {@link ToolOutcomeUnknownException} so the runtime records {@code OUTCOME_UNKNOWN} instead of
 * treating partially applied side effects as a safely failed call.
 *
 * @author kongweiguang
 */
public final class ExecuteCommandTool implements AgentTool {
    public static final String TOOL_NAME = "execute_command";
    private static final Set<String> ALLOWED_KEYS = Set.of("argv", "workingDirectory", "timeoutSeconds");

    private final WorkspaceProvider provider;
    private final ToolDefinition definition;
    private final ToolFlags flags;

    /** Creates an {@code execute_command} tool backed by {@code provider}. */
    public ExecuteCommandTool(WorkspaceProvider provider) {
        this.provider = Objects.requireNonNull(provider, "provider");
        this.definition = new ToolDefinition(
                TOOL_NAME,
                "Execute a structured command (argv array, no implicit shell) inside the workspace.",
                schema());
        this.flags = ToolFlags.builder()
                .readOnly(false)
                .concurrencySafe(false)
                .prunable(true)
                .requiresApproval(true)
                .replayPolicy(ReplayPolicy.NEVER)
                .build();
    }

    @Override
    public ToolDefinition definition() {
        return definition;
    }

    @Override
    public ToolFlags flags() {
        return flags;
    }

    /** Identifies this tool as contributed by {@code ja.workspace} for policy and drift checks. */
    @Override
    public ToolOrigin origin() {
        return WorkspaceToolSupport.WORKSPACE_ORIGIN;
    }

    /** Binds static tool preflight fingerprints to the provider's mode and policy digest. */
    @Override
    public String environmentFingerprint() {
        return provider.policyFingerprint();
    }

    @Override
    public CompletionStage<ToolResult> execute(
            ToolCallContext context,
            JsonObject arguments,
            CancellationToken cancellation,
            ToolUpdateSink updates) {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(arguments, "arguments");
        CancellationToken paramToken = cancellation == null ? CancellationToken.none() : cancellation;
        CancellationToken combined = WorkspaceToolSupport.effectiveToken(context.cancellation(), paramToken);
        Workspace workspace = null;
        try {
            WorkspaceToolSupport.throwIfCancelled(context.cancellation(), paramToken);
            WorkspaceToolSupport.requireOnlyKeys(arguments, ALLOWED_KEYS);
            List<String> argv = WorkspaceToolSupport.requireStringList(arguments, "argv");
            String workingDirectory = arguments.getString("workingDirectory");
            Integer timeoutSeconds = arguments.getInt("timeoutSeconds");
            if (timeoutSeconds != null && timeoutSeconds <= 0) {
                throw WorkspaceException.invalidPath("Argument 'timeoutSeconds' must be positive");
            }
            Duration timeout = timeoutSeconds == null ? null : Duration.ofSeconds(timeoutSeconds);
            CommandRequest request = new CommandRequest(
                    argv,
                    workingDirectory,
                    timeout,
                    context.executionKey());

            workspace = provider.acquire(context, combined);
            Optional<CommandExecutor> executorOpt = workspace.commands();
            if (executorOpt.isEmpty()) {
                workspace.close();
                return CompletableFuture.completedFuture(
                        ToolResult.error(TOOL_NAME + " failed: command execution is disabled by workspace policy"));
            }

            Workspace acquired = workspace;
            return executorOpt.get().execute(request, combined)
                    .handle((result, error) -> {
                        acquired.close();
                        if (error != null) {
                            Throwable cause = unwrap(error);
                            if (WorkspaceToolSupport.isCancellation(
                                    cause, context.cancellation(), paramToken)
                                    || cause instanceof ToolOutcomeUnknownException) {
                                if (cause instanceof RuntimeException runtime) {
                                    throw runtime;
                                }
                                throw new CompletionException(cause);
                            }
                            return ToolResult.error(
                                    TOOL_NAME + " failed: " + WorkspaceToolSupport.safeMessage(cause));
                        }
                        if (result.timedOut()) {
                            throw new ToolOutcomeUnknownException(
                                    "Command timed out after " + result.duration().toMillis()
                                            + " ms; side effects may be incomplete");
                        }
                        return formatResult(result);
                    });
        } catch (RuntimeException error) {
            if (workspace != null) {
                workspace.close();
            }
            if (WorkspaceToolSupport.isCancellation(error, context.cancellation(), paramToken)
                    || error instanceof ToolOutcomeUnknownException) {
                return CompletableFuture.failedFuture(error);
            }
            return CompletableFuture.completedFuture(
                    ToolResult.error(TOOL_NAME + " failed: " + WorkspaceToolSupport.safeMessage(error)));
        }
    }

    private static ToolResult formatResult(CommandResult result) {
        StringBuilder text = new StringBuilder()
                .append("exitCode=").append(result.exitCode());
        if (result.truncated()) {
            text.append(" (output truncated)");
        }
        if (!result.stdout().isEmpty()) {
            text.append("\nstdout:\n").append(result.stdout());
        }
        if (!result.stderr().isEmpty()) {
            text.append("\nstderr:\n").append(result.stderr());
        }
        JsonObject details = JsonObject.builder()
                .put("exitCode", result.exitCode())
                .put("stdout", result.stdout())
                .put("stderr", result.stderr())
                .put("timedOut", result.timedOut())
                .put("truncated", result.truncated())
                .put("durationMs", result.duration().toMillis())
                .build();
        return ToolResult.of(
                List.of(TextContent.of(text.toString())),
                details,
                result.exitCode() != 0);
    }

    private static Throwable unwrap(Throwable error) {
        Throwable cursor = error;
        while (cursor instanceof CompletionException && cursor.getCause() != null) {
            cursor = cursor.getCause();
        }
        return cursor;
    }

    private static JsonObject schema() {
        return JsonObject.builder()
                .put("type", "object")
                .put("properties", JsonObject.builder()
                        .put("argv", JsonObject.builder()
                                .put("type", "array")
                                .put("minItems", 1)
                                .put("items", JsonObject.builder().put("type", "string").build())
                                .put("description", "Executable and argument vector; no shell interpolation")
                                .build())
                        .put("workingDirectory", JsonObject.builder()
                                .put("type", "string")
                                .put("description", "Optional logical workspace directory; defaults to root")
                                .build())
                        .put("timeoutSeconds", JsonObject.builder()
                                .put("type", "integer")
                                .put("minimum", 1)
                                .put("description", "Optional timeout override in seconds")
                                .build())
                        .build())
                .put("required", JsonArray.of(JsonValue.of("argv")))
                .put("additionalProperties", false)
                .build();
    }
}
