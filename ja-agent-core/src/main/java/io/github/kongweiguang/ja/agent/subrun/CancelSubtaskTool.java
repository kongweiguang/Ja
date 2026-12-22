/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.subrun;

import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.store.CancelRequest;
import io.github.kongweiguang.ja.agent.store.CancelResult;
import io.github.kongweiguang.ja.agent.store.RunExecutionStore;
import io.github.kongweiguang.ja.agent.tool.AgentTool;
import io.github.kongweiguang.ja.agent.tool.ReplayPolicy;
import io.github.kongweiguang.ja.agent.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.tool.ToolResult;
import io.github.kongweiguang.ja.agent.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.ai.json.JsonArray;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.json.JsonString;
import io.github.kongweiguang.ja.ai.json.JsonValue;
import io.github.kongweiguang.ja.ai.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionStage;

/**
 * Built-in idempotent cancellation tool targeting one child run strictly scoped to the caller's
 * parent {@link RunKey}.
 *
 * <p>Marked {@link ReplayPolicy#SAFE} because repeated cancellation requests on an already
 * cancelled or terminal child run are no-ops.
 *
 * @author kongweiguang
 */
public final class CancelSubtaskTool implements AgentTool {
    /** Model-facing tool name. */
    public static final String TOOL_NAME = "cancel_subtask";

    private static final int MAX_REASON_LENGTH = 512;
    private static final Set<String> ALLOWED_FIELDS = Set.of("childRunId", "reason");
    private static final ToolDefinition DEFINITION = new ToolDefinition(
            TOOL_NAME,
            "Request cancellation of one subtask spawned by the current parent run. "
                    + "Safe to retry if the subtask is already cancelled or finished.",
            cancelSchema());
    private static final ToolFlags FLAGS = ToolFlags.builder()
            .readOnly(false)
            .concurrencySafe(true)
            .evictable(false)
            .prunable(false)
            .replayPolicy(ReplayPolicy.SAFE)
            .build();

    private final SubRunExecutor executor;
    private final RunExecutionStore runStore;

    /**
     * Creates the cancel tool bound to the sub-run executor and durable run store.
     *
     * @param executor sub-run application service
     * @param runStore durable run store used to resolve {@code childRunId} within the parent scope
     */
    public CancelSubtaskTool(SubRunExecutor executor, RunExecutionStore runStore) {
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
                    "Invalid cancel_subtask arguments: unsupported field '" + unknown + "'");
        }
        String childRunId = SubRunToolSupport.requiredNonBlankString(arguments, "childRunId");
        if (childRunId == null) {
            return SubRunToolSupport.error(
                    "Invalid cancel_subtask arguments: 'childRunId' must be a non-blank string");
        }
        String reason = "Cancelled by parent run";
        if (arguments.containsKey("reason")) {
            JsonValue reasonValue = arguments.get("reason");
            if (!(reasonValue instanceof JsonString reasonString)) {
                return SubRunToolSupport.error(
                        "Invalid cancel_subtask arguments: 'reason' must be a string");
            }
            if (reasonString.value().length() > MAX_REASON_LENGTH) {
                return SubRunToolSupport.error(
                        "Invalid cancel_subtask arguments: 'reason' must not exceed 512 characters");
            }
            if (!reasonString.value().isBlank()) {
                reason = reasonString.value();
            }
        }
        try {
            RunKey parentRun = context.runKey();
            Optional<RunKey> resolved =
                    SubRunToolSupport.resolveOwnedChild(runStore, parentRun, childRunId);
            if (resolved.isEmpty()) {
                return SubRunToolSupport.error(
                        "Subtask not found for the current parent run: " + childRunId);
            }
            RunKey childRunKey = resolved.get();
            CancelRequest cancelRequest = new CancelRequest(
                    childRunKey,
                    "subrun-cancel:" + context.executionKey(),
                    "subrun:" + parentRun.runId(),
                    reason);
            CancelResult result = executor.cancelChild(parentRun, cancelRequest);
            JsonObject payload = JsonObject.builder()
                    .put("childSessionId", childRunKey.sessionId())
                    .put("childRunId", childRunKey.runId())
                    .put("state", result.state().name())
                    .put("newlyRequested", result.newlyRequested())
                    .put("terminal", result.terminal())
                    .put("cancelled", result.state() == RunState.CANCELLED)
                    .put("reason", SubRunToolSupport.sanitize(reason))
                    .build();
            return SubRunToolSupport.text(SubRunToolSupport.json(payload));
        } catch (RuntimeException error) {
            return SubRunToolSupport.error(
                    "Failed to cancel subtask: " + SubRunToolSupport.safeMessage(error));
        }
    }

    /** Builds the minimal cancellation schema targeting only a parent-owned child run id. */
    private static JsonObject cancelSchema() {
        JsonObject properties = JsonObject.builder()
                .put("childRunId", JsonObject.builder()
                        .put("type", "string")
                        .put("minLength", 1)
                        .build())
                .put("reason", JsonObject.builder()
                        .put("type", "string")
                        .put("maxLength", MAX_REASON_LENGTH)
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
