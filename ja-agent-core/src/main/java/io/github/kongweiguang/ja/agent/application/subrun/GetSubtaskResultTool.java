/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application.subrun;

import io.github.kongweiguang.ja.agent.application.AgentRuntime;
import io.github.kongweiguang.ja.agent.domain.subrun.ChildRunResult;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.domain.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.domain.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionStage;

/**
 * Built-in polling tool which reads bounded subtask state and final summary strictly from the
 * current parent session and run scope.
 *
 * @author kongweiguang
 */
public final class GetSubtaskResultTool implements AgentTool {
    /** Model-facing tool name. */
    public static final String TOOL_NAME = "get_subtask_result";
    private static final int MAX_SUMMARY_CHARS = 8_000;
    private static final Set<String> ALLOWED_FIELDS = Set.of("childSessionId", "childRunId");
    private static final ToolDefinition DEFINITION = new ToolDefinition(
            TOOL_NAME,
            "Read the current state, bounded final summary, turn count, and error of a subtask "
                    + "spawned by the current parent run.",
            getSubtaskSchema());
    private static final ToolFlags FLAGS = ToolFlags.builder()
            .readOnly(true)
            .concurrencySafe(true)
            .evictable(false)
            .prunable(false)
            .build();

    private final AgentRuntime runtime;

    /** Creates the tool bound to one runtime; access scope comes from the parent tool call context. */
    public GetSubtaskResultTool(AgentRuntime runtime) {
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
        String unknown = SubRunToolSupport.firstUnknownField(arguments, ALLOWED_FIELDS);
        if (unknown != null) {
            return SubRunToolSupport.error(
                    "Invalid get_subtask_result arguments: unsupported field '" + unknown + "'");
        }
        String childSessionId =
                SubRunToolSupport.requiredNonBlankString(arguments, "childSessionId");
        if (childSessionId == null) {
            return SubRunToolSupport.error(
                    "Invalid get_subtask_result arguments: 'childSessionId' must be a non-blank string");
        }
        String childRunId = SubRunToolSupport.requiredNonBlankString(arguments, "childRunId");
        if (childRunId == null) {
            return SubRunToolSupport.error(
                    "Invalid get_subtask_result arguments: 'childRunId' must be a non-blank string");
        }
        try {
            Optional<ChildRunResult> found = runtime.subRunExecutor().findChildResult(
                    context.sessionKey(),
                    context.runId(),
                    childSessionId,
                    childRunId);
            if (found.isEmpty()) {
                return SubRunToolSupport.error(
                        "Subtask result not found for the current parent run");
            }
            ChildRunResult result = found.get();
            JsonObject.Builder payload = JsonObject.builder()
                    .put("childSessionId", result.childSessionKey().sessionId())
                    .put("childRunId", result.childRunId())
                    .put("state", result.state().name())
                    .put("summary", boundedSummary(result))
                    .put("turns", result.turns());
            if (result.errorMessage() == null) {
                payload.putNull("errorMessage");
            } else {
                payload.put("errorMessage", result.errorMessage());
            }
            return SubRunToolSupport.text(SubRunToolSupport.json(payload.build()));
        } catch (RuntimeException error) {
            return SubRunToolSupport.error(
                    "Failed to read subtask result: " + SubRunToolSupport.safeMessage(error));
        }
    }

    /** Extracts only visible assistant text and enforces the 8000-character public summary bound. */
    private static String boundedSummary(ChildRunResult result) {
        AssistantMessage finalMessage = result.finalMessage();
        String summary = finalMessage == null ? "" : finalMessage.text();
        if (summary.length() <= MAX_SUMMARY_CHARS) {
            return summary;
        }
        return summary.substring(0, MAX_SUMMARY_CHARS - 3) + "...";
    }

    /** Builds the minimal lookup schema containing only server-validated child identities. */
    private static JsonObject getSubtaskSchema() {
        JsonObject properties = JsonObject.builder()
                .put("childSessionId", JsonObject.builder().put("type", "string").build())
                .put("childRunId", JsonObject.builder().put("type", "string").build())
                .build();
        return JsonObject.builder()
                .put("type", "object")
                .put("properties", properties)
                .put("required", JsonArray.of(
                        new JsonString("childSessionId"), new JsonString("childRunId")))
                .put("additionalProperties", false)
                .build();
    }
}
