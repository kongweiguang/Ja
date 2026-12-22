/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.subrun;

import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.tool.AgentTool;
import io.github.kongweiguang.ja.agent.tool.ReplayPolicy;
import io.github.kongweiguang.ja.agent.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.tool.ToolOutcomeUnknownException;
import io.github.kongweiguang.ja.agent.tool.ToolResult;
import io.github.kongweiguang.ja.agent.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JsonArray;
import io.github.kongweiguang.ja.ai.json.JsonBoolean;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.json.JsonString;
import io.github.kongweiguang.ja.ai.json.JsonValue;
import io.github.kongweiguang.ja.ai.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.model.UserMessage;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.function.Function;

/**
 * Built-in asynchronous subtask delegation tool which starts an isolated child run and returns its
 * identity immediately so parent execution never blocks on child model calls or human approvals.
 *
 * @author kongweiguang
 */
public final class DelegateSubtaskTool implements AgentTool {
    /** Model-facing tool name. */
    public static final String TOOL_NAME = "delegate_subtask";

    private static final int MAX_PROFILE_ID_LENGTH = 128;
    private static final int MAX_TASK_LENGTH = 20_000;
    private static final int MAX_BACKGROUND_LENGTH = 8_000;
    private static final Set<String> ALLOWED_FIELDS =
            Set.of("profileId", "task", "backgroundSummary", "inheritContext");
    private static final ToolDefinition DEFINITION = new ToolDefinition(
            TOOL_NAME,
            "Start an isolated child agent run for a task asynchronously. "
                    + "Returns childSessionId and childRunId; use get_subtask_result or "
                    + "wait_subtasks to observe completion.",
            delegateSchema());
    private static final ToolFlags FLAGS = ToolFlags.builder()
            .readOnly(false)
            .concurrencySafe(true)
            .evictable(false)
            .prunable(false)
            .replayPolicy(ReplayPolicy.NEVER)
            .build();

    private final SubRunExecutor executor;
    private final Function<RunKey, Optional<SubRunParentScope>> parentScopeResolver;

    /**
     * Creates the delegation tool bound to a {@link SubRunExecutor} and parent scope resolver.
     *
     * @param executor sub-run application service
     * @param parentScopeResolver resolves the calling parent run's frozen profile and depth
     */
    public DelegateSubtaskTool(
            SubRunExecutor executor,
            Function<RunKey, Optional<SubRunParentScope>> parentScopeResolver) {
        this.executor = Objects.requireNonNull(executor, "executor");
        this.parentScopeResolver =
                Objects.requireNonNull(parentScopeResolver, "parentScopeResolver");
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
        CancellationToken effectiveCancel =
                cancellation == null ? context.cancellation() : cancellation;
        if (effectiveCancel.isCancelled()) {
            return SubRunToolSupport.error("Delegation was cancelled");
        }
        String unknown = SubRunToolSupport.firstUnknownField(arguments, ALLOWED_FIELDS);
        if (unknown != null) {
            return SubRunToolSupport.error(
                    "Invalid delegate_subtask arguments: unsupported field '" + unknown + "'");
        }
        String profileId = null;
        if (arguments.containsKey("profileId")) {
            JsonValue profileValue = arguments.get("profileId");
            if (!(profileValue instanceof JsonString profileString)
                    || profileString.value().isBlank()
                    || profileString.value().length() > MAX_PROFILE_ID_LENGTH) {
                return SubRunToolSupport.error(
                        "Invalid delegate_subtask arguments: 'profileId' must be a non-blank string up to 128 characters");
            }
            profileId = profileString.value().strip();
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
        String backgroundSummary = null;
        if (arguments.containsKey("backgroundSummary")) {
            JsonValue backgroundValue = arguments.get("backgroundSummary");
            if (!(backgroundValue instanceof JsonString backgroundString)) {
                return SubRunToolSupport.error(
                        "Invalid delegate_subtask arguments: 'backgroundSummary' must be a string");
            }
            if (backgroundString.value().length() > MAX_BACKGROUND_LENGTH) {
                return SubRunToolSupport.error(
                        "Invalid delegate_subtask arguments: 'backgroundSummary' must not exceed 8000 characters");
            }
            backgroundSummary = backgroundString.value();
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
            RunKey parentRun = context.runKey();
            SubRunParentScope scope = parentScopeResolver.apply(parentRun)
                    .orElseThrow(() -> new IllegalStateException(
                            "Parent run scope not available: " + parentRun.runId()));
            ChildRunRequest<String> request = new ChildRunRequest<>(
                    profileId, UserMessage.text(task), backgroundSummary, inheritContext, null);
            // Pass CancellationToken.none() because effectiveCancel is an ephemeral per-tool-call
            // token closed immediately when execute() returns; DefaultSubRunExecutor links async
            // child lifetime to the parent run's live cancellation token instead.
            ChildRunHandle<String> handle = executor.spawn(
                    parentRun, scope.profile(), scope.depth(), request, CancellationToken.none());
            JsonObject.Builder payload = JsonObject.builder()
                    .put("childSessionId", handle.childRunKey().sessionId())
                    .put("childRunId", handle.childRunKey().runId());
            if (profileId == null) {
                payload.put("profileId", scope.profile().profileId());
            } else {
                payload.put("profileId", profileId);
            }
            return SubRunToolSupport.text(SubRunToolSupport.json(payload.build()));
        } catch (JaException error) {
            if (error.errorCode() == JaErrorCode.RUN_ADMISSION_OUTCOME_UNKNOWN) {
                throw new ToolOutcomeUnknownException(
                        "Subtask delegation outcome is unknown: "
                                + SubRunToolSupport.safeMessage(error),
                        error);
            }
            return SubRunToolSupport.error(
                    "Failed to delegate subtask: " + SubRunToolSupport.safeMessage(error));
        } catch (RuntimeException error) {
            return SubRunToolSupport.error(
                    "Failed to delegate subtask: " + SubRunToolSupport.safeMessage(error));
        }
    }

    /** Builds the frozen model-facing schema excluding tenant, user, and policy overrides. */
    private static JsonObject delegateSchema() {
        JsonObject properties = JsonObject.builder()
                .put("profileId", JsonObject.builder()
                        .put("type", "string")
                        .put("minLength", 1)
                        .put("maxLength", MAX_PROFILE_ID_LENGTH)
                        .build())
                .put("task", JsonObject.builder()
                        .put("type", "string")
                        .put("minLength", 1)
                        .put("maxLength", MAX_TASK_LENGTH)
                        .build())
                .put("backgroundSummary", JsonObject.builder()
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
