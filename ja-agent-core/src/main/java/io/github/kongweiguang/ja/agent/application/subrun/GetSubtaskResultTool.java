/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application.subrun;

import io.github.kongweiguang.ja.agent.application.SubRunExecutor;
import io.github.kongweiguang.ja.agent.domain.run.RunKey;
import io.github.kongweiguang.ja.agent.domain.session.RunExecutionStore;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.subrun.ChildRunResult;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ReplayPolicy;
import io.github.kongweiguang.ja.agent.domain.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.domain.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.domain.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionStage;

/**
 * Built-in read-only polling tool returning a child run's durable state, bounded summary,
 * structured value, usage, and error strictly within the caller's parent {@link RunKey} scope.
 *
 * @author kongweiguang
 */
public final class GetSubtaskResultTool implements AgentTool {
    /** Model-facing tool name. */
    public static final String TOOL_NAME = "get_subtask_result";
    private static final Set<String> ALLOWED_FIELDS = Set.of("childSessionId", "childRunId");
    private static final ToolDefinition DEFINITION = new ToolDefinition(
            TOOL_NAME,
            "Read the current state, bounded final summary, structured output, token usage, and "
                    + "error of a subtask spawned by the current parent run.",
            getSubtaskSchema());
    private static final ToolFlags FLAGS = ToolFlags.builder()
            .readOnly(true)
            .concurrencySafe(true)
            .evictable(false)
            .prunable(false)
            .replayPolicy(ReplayPolicy.SAFE)
            .build();

    private final SubRunExecutor executor;
    private final RunExecutionStore runStore;

    /**
     * Creates the lookup tool bound to the sub-run executor and durable run store.
     *
     * @param executor sub-run application service
     * @param runStore durable run store used to resolve {@code childRunId} within the parent scope
     */
    public GetSubtaskResultTool(SubRunExecutor executor, RunExecutionStore runStore) {
        this.executor = Objects.requireNonNull(executor, "executor");
        this.runStore = Objects.requireNonNull(runStore, "runStore");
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
        String unknown = SubRunToolSupport.firstUnknownField(arguments, ALLOWED_FIELDS);
        if (unknown != null) {
            return SubRunToolSupport.error(
                    "Invalid get_subtask_result arguments: unsupported field '" + unknown + "'");
        }
        String childRunId = SubRunToolSupport.requiredNonBlankString(arguments, "childRunId");
        if (childRunId == null) {
            return SubRunToolSupport.error(
                    "Invalid get_subtask_result arguments: 'childRunId' must be a non-blank string");
        }
        String childSessionId = null;
        if (arguments.containsKey("childSessionId")) {
            childSessionId = SubRunToolSupport.requiredNonBlankString(arguments, "childSessionId");
            if (childSessionId == null) {
                return SubRunToolSupport.error(
                        "Invalid get_subtask_result arguments: 'childSessionId' must be a non-blank string");
            }
        }
        try {
            RunKey parentRun = context.runKey();
            RunKey childRunKey;
            if (childSessionId != null) {
                SessionKey childSessionKey = new SessionKey(
                        parentRun.tenantId(), parentRun.userId(), childSessionId);
                childRunKey = RunKey.of(childSessionKey, childRunId);
            } else {
                Optional<RunKey> resolved =
                        SubRunToolSupport.resolveOwnedChild(runStore, parentRun, childRunId);
                if (resolved.isEmpty()) {
                    return SubRunToolSupport.error(
                            "Subtask result not found for the current parent run");
                }
                childRunKey = resolved.get();
            }
            Optional<ChildRunResult<?>> found = executor.getChildResult(parentRun, childRunKey);
            if (found.isEmpty()) {
                return SubRunToolSupport.error(
                        "Subtask result not found for the current parent run");
            }
            ChildRunResult<?> result = found.get();
            JsonObject.Builder payload = JsonObject.builder()
                    .put("childSessionId", result.childRunKey().sessionId())
                    .put("childRunId", result.childRunKey().runId())
                    .put("state", result.terminalState().name())
                    .put("summary", SubRunToolSupport.boundSummary(result.summaryText()))
                    .put("totalTokens", result.usage().totalTokens());
            if (result.value() instanceof JsonObject structured) {
                payload.put("structuredValue", structured);
            } else {
                payload.putNull("structuredValue");
            }
            if (result.failure() == null) {
                payload.putNull("errorMessage");
            } else {
                payload.put("errorMessage", SubRunToolSupport.safeMessage(result.failure()));
            }
            return SubRunToolSupport.text(SubRunToolSupport.json(payload.build()));
        } catch (RuntimeException error) {
            return SubRunToolSupport.error(
                    "Failed to read subtask result: " + SubRunToolSupport.safeMessage(error));
        }
    }

    /** Builds the minimal lookup schema with required {@code childRunId} and optional {@code childSessionId}. */
    private static JsonObject getSubtaskSchema() {
        JsonObject properties = JsonObject.builder()
                .put("childSessionId", JsonObject.builder()
                        .put("type", "string")
                        .put("minLength", 1)
                        .build())
                .put("childRunId", JsonObject.builder()
                        .put("type", "string")
                        .put("minLength", 1)
                        .build())
                .build();
        return JsonObject.builder()
                .put("type", "object")
                .put("properties", properties)
                .put("required", JsonArray.of(new JsonString("childRunId")))
                .put("additionalProperties", false)
                .build();
    }
}
