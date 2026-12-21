/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application.subrun;

import io.github.kongweiguang.ja.agent.application.AgentRuntime;
import io.github.kongweiguang.ja.agent.application.AgentSession;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.subrun.ChildRunHandle;
import io.github.kongweiguang.ja.agent.domain.subrun.ChildRunRequest;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.domain.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.domain.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonBoolean;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import io.github.kongweiguang.ja.ai.domain.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletionStage;

/**
 * Built-in asynchronous subtask delegation tool which starts a child run and returns its identity
 * immediately so parent execution never blocks on child model calls or human approvals.
 *
 * @author kongweiguang
 */
public final class DelegateSubtaskTool implements AgentTool {
    /** Model-facing tool name. */
    public static final String TOOL_NAME = "delegate_subtask";

    private static final int MAX_TASK_LENGTH = 20_000;
    private static final int MAX_BACKGROUND_LENGTH = 8_000;
    private static final Set<String> ALLOWED_FIELDS = Set.of("task", "background", "inheritContext");
    private static final ToolDefinition DEFINITION = new ToolDefinition(
            TOOL_NAME,
            "Start an isolated child agent run for a task asynchronously. "
                    + "Returns childSessionId, childRunId, and immediate state; "
                    + "use get_subtask_result to read the completed summary.",
            delegateSchema());
    private static final ToolFlags FLAGS = ToolFlags.builder()
            .readOnly(false)
            .concurrencySafe(true)
            .evictable(false)
            .prunable(false)
            .build();

    private final AgentRuntime runtime;

    /** Creates the tool bound to one runtime; parent identity always comes from the call context. */
    public DelegateSubtaskTool(AgentRuntime runtime) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
    }

    @Override
    public ToolDefinition definition() {
        return DEFINITION;
    }

    @Override
    public ToolFlags flags() {
        return FLAGS;
    }

    @Override
    public CompletionStage<ToolResult> execute(
            ToolCallContext context,
            JsonObject arguments,
            CancellationToken cancellation,
            ToolUpdateSink updates) {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(arguments, "arguments");
        if (cancellation != null && cancellation.isCancelled()) {
            return SubRunToolSupport.error("Delegation was cancelled");
        }
        String unknown = SubRunToolSupport.firstUnknownField(arguments, ALLOWED_FIELDS);
        if (unknown != null) {
            return SubRunToolSupport.error(
                    "Invalid delegate_subtask arguments: unsupported field '" + unknown + "'");
        }
        JsonValue taskValue = arguments.get("task");
        if (!(taskValue instanceof JsonString taskString)) {
            return SubRunToolSupport.error(
                    "Invalid delegate_subtask arguments: 'task' must be a string");
        }
        String task = taskString.value();
        if (task.isBlank() || task.length() > MAX_TASK_LENGTH) {
            return SubRunToolSupport.error(
                    "Invalid delegate_subtask arguments: 'task' must contain 1 to 20000 characters");
        }
        String background = null;
        if (arguments.containsKey("background")) {
            JsonValue backgroundValue = arguments.get("background");
            if (!(backgroundValue instanceof JsonString backgroundString)) {
                return SubRunToolSupport.error(
                        "Invalid delegate_subtask arguments: 'background' must be a string");
            }
            if (backgroundString.value().length() > MAX_BACKGROUND_LENGTH) {
                return SubRunToolSupport.error(
                        "Invalid delegate_subtask arguments: 'background' must not exceed 8000 characters");
            }
            background = backgroundString.value();
        }
        boolean inheritContext = true;
        if (arguments.containsKey("inheritContext")) {
            JsonValue inheritValue = arguments.get("inheritContext");
            if (!(inheritValue instanceof JsonBoolean inheritFlag)) {
                return SubRunToolSupport.error(
                        "Invalid delegate_subtask arguments: 'inheritContext' must be a boolean");
            }
            inheritContext = inheritFlag.value();
        }
        try {
            SessionKey sessionKey = context.sessionKey();
            AgentSession parentSession = runtime.getSession(sessionKey);
            ChildRunRequest request = new ChildRunRequest(
                    UserMessage.text(task), background, inheritContext);
            ChildRunHandle handle = runtime.subRunExecutor()
                    .spawn(parentSession, context.runId(), request);
            JsonObject payload = JsonObject.builder()
                    .put("childSessionId", handle.sessionKey().sessionId())
                    .put("childRunId", handle.run().runId())
                    .put("state", handle.run().state().name())
                    .build();
            return SubRunToolSupport.text(SubRunToolSupport.json(payload));
        } catch (RuntimeException error) {
            return SubRunToolSupport.error(
                    "Failed to delegate subtask: " + SubRunToolSupport.safeMessage(error));
        }
    }

    /** Builds the frozen model-facing schema which intentionally excludes tenant, user, and policy control. */
    private static JsonObject delegateSchema() {
        JsonObject properties = JsonObject.builder()
                .put("task", JsonObject.builder()
                        .put("type", "string")
                        .put("minLength", 1)
                        .put("maxLength", MAX_TASK_LENGTH)
                        .build())
                .put("background", JsonObject.builder()
                        .put("type", "string")
                        .put("maxLength", MAX_BACKGROUND_LENGTH)
                        .build())
                .put("inheritContext", JsonObject.builder()
                        .put("type", "boolean")
                        .build())
                .build();
        return JsonObject.builder()
                .put("type", "object")
                .put("properties", properties)
                .put("required", JsonArray.of(new JsonString("task")))
                .put("additionalProperties", false)
                .build();
    }
}
