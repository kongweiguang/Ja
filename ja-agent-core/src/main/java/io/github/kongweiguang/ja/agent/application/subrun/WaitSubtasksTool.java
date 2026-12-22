/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application.subrun;

import io.github.kongweiguang.ja.agent.application.SubRunExecutor;
import io.github.kongweiguang.ja.agent.domain.run.RunKey;
import io.github.kongweiguang.ja.agent.domain.session.RunExecutionStore;
import io.github.kongweiguang.ja.agent.domain.suspension.ChildOutcomeSummary;
import io.github.kongweiguang.ja.agent.domain.suspension.ChildWaitResult;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ReplayPolicy;
import io.github.kongweiguang.ja.agent.domain.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.domain.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.domain.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonBoolean;
import io.github.kongweiguang.ja.ai.domain.json.JsonNumber;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import io.github.kongweiguang.ja.ai.domain.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionStage;

/**
 * Built-in read-only tool performing bounded waiting across one or more subtasks owned by the
 * calling parent run.
 *
 * <p>Marked {@link ReplayPolicy#SAFE} because re-waiting against durable child states produces no
 * external side effects and safely returns current terminal snapshots after recovery.
 *
 * @author kongweiguang
 */
public final class WaitSubtasksTool implements AgentTool {
    /** Model-facing tool name. */
    public static final String TOOL_NAME = "wait_subtasks";

    private static final int MAX_CHILD_IDS = 32;
    private static final int DEFAULT_TIMEOUT_SECONDS = 30;
    private static final int MAX_TIMEOUT_SECONDS = 3_600;
    private static final Set<String> ALLOWED_FIELDS =
            Set.of("childRunIds", "requireAll", "timeoutSeconds");
    private static final ToolDefinition DEFINITION = new ToolDefinition(
            TOOL_NAME,
            "Wait up to a bounded timeout for one or more subtasks spawned by the current parent "
                    + "run to complete. Returns observed states, bounded summaries, and timedOut.",
            waitSchema());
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
     * Creates the wait tool bound to the sub-run executor and durable run store.
     *
     * @param executor sub-run application service
     * @param runStore durable run store used to resolve {@code childRunIds} within the parent scope
     */
    public WaitSubtasksTool(SubRunExecutor executor, RunExecutionStore runStore) {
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
        CancellationToken effectiveCancel =
                cancellation == null ? context.cancellation() : cancellation;
        if (effectiveCancel.isCancelled()) {
            return SubRunToolSupport.error("Wait was cancelled");
        }
        String unknown = SubRunToolSupport.firstUnknownField(arguments, ALLOWED_FIELDS);
        if (unknown != null) {
            return SubRunToolSupport.error(
                    "Invalid wait_subtasks arguments: unsupported field '" + unknown + "'");
        }
        JsonValue idsValue = arguments.get("childRunIds");
        if (!(idsValue instanceof JsonArray idsArray) || idsArray.size() == 0) {
            return SubRunToolSupport.error(
                    "Invalid wait_subtasks arguments: 'childRunIds' must be a non-empty array of strings");
        }
        if (idsArray.size() > MAX_CHILD_IDS) {
            return SubRunToolSupport.error(
                    "Invalid wait_subtasks arguments: 'childRunIds' cannot exceed " + MAX_CHILD_IDS);
        }
        LinkedHashSet<String> childRunIds = new LinkedHashSet<>();
        for (JsonValue element : idsArray.values()) {
            if (!(element instanceof JsonString idString) || idString.value().isBlank()) {
                return SubRunToolSupport.error(
                        "Invalid wait_subtasks arguments: every entry in 'childRunIds' must be a non-blank string");
            }
            childRunIds.add(idString.value());
        }
        boolean requireAll = true;
        if (arguments.containsKey("requireAll")) {
            JsonValue requireAllValue = arguments.get("requireAll");
            if (!(requireAllValue instanceof JsonBoolean flag)) {
                return SubRunToolSupport.error(
                        "Invalid wait_subtasks arguments: 'requireAll' must be a boolean");
            }
            requireAll = flag.value();
        }
        int timeoutSeconds = DEFAULT_TIMEOUT_SECONDS;
        if (arguments.containsKey("timeoutSeconds")) {
            JsonValue timeoutValue = arguments.get("timeoutSeconds");
            if (!(timeoutValue instanceof JsonNumber number)) {
                return SubRunToolSupport.error(
                        "Invalid wait_subtasks arguments: 'timeoutSeconds' must be an integer");
            }
            try {
                timeoutSeconds = number.intValueExact();
            } catch (ArithmeticException overflow) {
                return SubRunToolSupport.error(
                        "Invalid wait_subtasks arguments: 'timeoutSeconds' must be an exact integer");
            }
            if (timeoutSeconds < 0 || timeoutSeconds > MAX_TIMEOUT_SECONDS) {
                return SubRunToolSupport.error(
                        "Invalid wait_subtasks arguments: 'timeoutSeconds' must be between 0 and "
                                + MAX_TIMEOUT_SECONDS);
            }
        }
        try {
            RunKey parentRun = context.runKey();
            List<RunKey> childKeys = new ArrayList<>(childRunIds.size());
            for (String childRunId : childRunIds) {
                Optional<RunKey> resolved =
                        SubRunToolSupport.resolveOwnedChild(runStore, parentRun, childRunId);
                if (resolved.isEmpty()) {
                    return SubRunToolSupport.error(
                            "Subtask not found for the current parent run: " + childRunId);
                }
                childKeys.add(resolved.get());
            }
            ChildWaitResult result = executor.waitForChildren(
                    parentRun, childKeys, requireAll, Duration.ofSeconds(timeoutSeconds), effectiveCancel);
            List<JsonValue> outcomeJson = new ArrayList<>(result.outcomes().size());
            for (ChildOutcomeSummary summary : result.outcomes()) {
                JsonObject.Builder item = JsonObject.builder()
                        .put("childSessionId", summary.childKey().sessionId())
                        .put("childRunId", summary.childKey().runId())
                        .put("state", summary.state().name())
                        .put("summary", SubRunToolSupport.boundSummary(summary.summaryText()));
                if (summary.structuredValue() == null) {
                    item.putNull("structuredValue");
                } else {
                    item.put("structuredValue", summary.structuredValue());
                }
                if (summary.errorMessage() == null) {
                    item.putNull("errorMessage");
                } else {
                    item.put("errorMessage", SubRunToolSupport.sanitize(summary.errorMessage()));
                }
                outcomeJson.add(item.build());
            }
            JsonObject payload = JsonObject.builder()
                    .put("timedOut", result.timedOut())
                    .put("outcomes", JsonArray.of(outcomeJson))
                    .build();
            return SubRunToolSupport.text(SubRunToolSupport.json(payload));
        } catch (RuntimeException error) {
            return SubRunToolSupport.error(
                    "Failed to wait for subtasks: " + SubRunToolSupport.safeMessage(error));
        }
    }

    /** Builds the bounded wait schema matching the frozen tool contract. */
    private static JsonObject waitSchema() {
        JsonObject properties = JsonObject.builder()
                .put("childRunIds", JsonObject.builder()
                        .put("type", "array")
                        .put("items", JsonObject.builder()
                                .put("type", "string")
                                .put("minLength", 1)
                                .build())
                        .put("minItems", 1)
                        .put("maxItems", MAX_CHILD_IDS)
                        .build())
                .put("requireAll", JsonObject.builder()
                        .put("type", "boolean")
                        .build())
                .put("timeoutSeconds", JsonObject.builder()
                        .put("type", "integer")
                        .put("minimum", 0)
                        .put("maximum", MAX_TIMEOUT_SECONDS)
                        .build())
                .build();
        return JsonObject.builder()
                .put("type", "object")
                .put("properties", properties)
                .put("required", JsonArray.of(new JsonString("childRunIds")))
                .put("additionalProperties", false)
                .build();
    }
}
